package dev.clipsplatform.data.realtime;

// 룰 적재 (realtime-alerting.md §2, alerting.yaml getRealtimeRuleSnapshot). 가져가기 + 변경 알림 long-poll:
// since=지금 적용한 리비전, wait=30. 200이면 digest 확인 → 컴파일 → 소비 스레드에 넘김(묶음 경계에서 교체) → 로컬 파일에 저장.
// 기동: 로컬 파일(마지막 적용분, digest가 맞을 때만) → 없으면 server를 기다린다. 룰을 모르면 아무것도 평가하지 않는다.
// 503·연결 실패면 지금 룰로 계속 돌고 1초에서 두 배씩 30초까지 기다렸다 다시 묻는다.

import java.io.IOException;
import dev.clipsplatform.platform.internalauth.InternalToken;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** long-poll 스레드 하나. {@link #start()}로 시작, {@link #close()}로 멈춘다. 스레드 안전하다. */
final class RuleLoader implements AutoCloseable {

    /** server가 바뀔 때까지 붙잡는 시간(계약 권고 30초). */
    static final int WAIT_SECONDS = 30;

    /** 같은 리비전을 200으로 다시 받았을 때 쉬는 시간 — since를 모르는 server(질의 인자를 넘기지 않는 조립)에서 바쁜 반복을 막는다. */
    static final Duration SAME_REVISION_PAUSE = Duration.ofSeconds(1);

    private static final Duration MIN_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    /** 로컬 스냅샷 파일 이름(설정 디렉터리 안). 외부 입력으로 경로를 만들지 않는다. */
    static final String LOCAL_FILE = "alert-rules.snapshot.json";

    private static final System.Logger LOG = System.getLogger(RuleLoader.class.getName());

    private final HttpClient http;
    private final URI snapshotUri;
    private final Optional<String> instance;
    private final Path stateDir;
    private final AtomicReference<RuleSet> pending = new AtomicReference<>();
    private final AtomicReference<String> lastError = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    private volatile long appliedRevision = -1;

    private final InternalToken internalToken;

    /**
     * @param serverBase server 내부 포트 주소(예: {@code http://127.0.0.1:8081})
     * @param stateDir 로컬 스냅샷 파일을 둘 디렉터리(이 프로세스 사용자만 읽게 둔다)
     * @param internalToken server 내부 포트에 보낼 공유 토큰(FX10)
     */
    RuleLoader(HttpClient http, URI serverBase, Optional<String> instance, Path stateDir, InternalToken internalToken) {
        this.internalToken = java.util.Objects.requireNonNull(internalToken);
        this.http = http;
        this.snapshotUri = serverBase.resolve("/internal/alerting/rules/snapshot");
        this.instance = instance;
        this.stateDir = stateDir;
    }

    /** 로컬 파일이 있고 digest가 맞으면 싣는다(§2 "기동"). 없거나 틀리면 server를 기다린다. */
    void loadLocal() {
        Path file = stateDir.resolve(LOCAL_FILE);
        try {
            String body = Files.readString(file, StandardCharsets.UTF_8);
            accept(RuleSnapshotReader.read(body), body, false);
            LOG.log(System.Logger.Level.INFO, "로컬 룰 스냅샷을 실었다: revision={0}", appliedRevision);
        } catch (NoSuchFileException e) {
            LOG.log(System.Logger.Level.INFO, "로컬 룰 스냅샷이 없다. server를 기다린다");
        } catch (IOException | RuleSnapshotReader.SnapshotRejected e) {
            LOG.log(System.Logger.Level.WARNING, "로컬 룰 스냅샷을 쓰지 않는다: {0}", SafeText.clip(e.getMessage(), 200));
        }
    }

    /** long-poll 스레드를 띄운다. */
    void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread worker = Thread.ofPlatform().daemon().name("realtime-rule-loader").unstarted(this::loop);
        thread.set(worker);
        worker.start();
    }

    /** 새로 받은 룰 묶음을 가져간다(소비 스레드가 묶음 경계에서). 없으면 빈 값. */
    Optional<RuleSet> takePending() {
        return Optional.ofNullable(pending.getAndSet(null));
    }

    /** 마지막 적용 실패 이유(상태 API last_error). */
    Optional<String> lastError() {
        return Optional.ofNullable(lastError.get());
    }

    private void loop() {
        Duration backoff = MIN_BACKOFF;
        while (running.get()) {
            try {
                Duration pause = pollOnce();
                backoff = MIN_BACKOFF;
                if (!pause.isZero() && !sleep(pause)) {
                    return;
                }
            } catch (IOException | RuleSnapshotReader.SnapshotRejected | UnexpectedStatus e) {
                if (e instanceof RuleSnapshotReader.SnapshotRejected) {
                    lastError.set(SafeText.clip(e.getMessage(), 1000));
                }
                LOG.log(System.Logger.Level.WARNING, "룰 스냅샷을 받지 못했다. 지금 룰로 계속 돈다({0}초 뒤 다시): {1}",
                        backoff.toSeconds(), SafeText.clip(String.valueOf(e.getMessage()), 200));
                if (!sleep(backoff)) {
                    return;
                }
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 한 번 묻는다. 다음 묻기 전에 쉴 시간을 돌려준다. */
    Duration pollOnce() throws IOException, InterruptedException, RuleSnapshotReader.SnapshotRejected, UnexpectedStatus {
        long since = appliedRevision;
        StringBuilder query = new StringBuilder();
        if (since >= 0) {
            query.append("since=").append(since).append("&wait=").append(WAIT_SECONDS);
        }
        instance.ifPresent(name -> query.append(query.isEmpty() ? "" : "&").append("instance=")
                .append(java.net.URLEncoder.encode(name, StandardCharsets.UTF_8)));
        URI uri = query.isEmpty() ? snapshotUri : URI.create(snapshotUri + "?" + query);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(WAIT_SECONDS + 10))
                .header(InternalToken.HEADER, internalToken.value()).GET().build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        switch (response.statusCode()) {
            case 304 -> {
                return Duration.ZERO;
            }
            case 200 -> {
                RuleSet set = RuleSnapshotReader.read(response.body());
                boolean reset = response.headers().firstValue("X-Rule-Revision-Reset").map("true"::equals).orElse(false);
                if (set.revision() == since && !reset) {
                    return SAME_REVISION_PAUSE;
                }
                accept(set, response.body(), true);
                return Duration.ZERO;
            }
            default -> throw new UnexpectedStatus(response.statusCode());
        }
    }

    private void accept(RuleSet set, String body, boolean persist) {
        pending.set(set);
        appliedRevision = set.revision();
        lastError.set(null);
        if (!set.errors().isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "룰 스냅샷 {0}: {1}개 룰을 싣지 못했다(상태 error)", set.revision(),
                    set.errors().size());
        }
        if (persist) {
            persist(body);
        }
    }

    /** 받은 본문을 그대로 로컬에 쓴다(임시 파일 + rename — 반쯤 쓴 파일을 기동이 읽지 않게). 실패해도 평가는 계속한다. */
    private void persist(String body) {
        try {
            Files.createDirectories(stateDir);
            Path temp = Files.createTempFile(stateDir, LOCAL_FILE, ".tmp");
            Files.writeString(temp, body, StandardCharsets.UTF_8);
            try {
                Files.move(temp, stateDir.resolve(LOCAL_FILE), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, stateDir.resolve(LOCAL_FILE), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // 다음 기동이 server를 기다려야 할 뿐 지금 평가에는 영향이 없다.
            LOG.log(System.Logger.Level.WARNING, "로컬 룰 스냅샷을 쓰지 못했다: {0}", e.getClass().getName());
        }
    }

    private boolean sleep(Duration duration) {
        try {
            Thread.sleep(duration);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** server가 계약 밖 상태로 답했다(503 포함). */
    static final class UnexpectedStatus extends Exception {

        private static final long serialVersionUID = 1L;

        UnexpectedStatus(int status) {
            super("룰 스냅샷 응답 상태 " + status);
        }
    }

    @Override
    public void close() {
        running.set(false);
        Thread worker = thread.getAndSet(null);
        if (worker == null) {
            return;
        }
        worker.interrupt();
        try {
            worker.join(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
