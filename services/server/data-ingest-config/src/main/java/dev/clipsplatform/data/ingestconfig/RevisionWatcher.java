package dev.clipsplatform.data.ingestconfig;

// PostgreSQL LISTEN으로 설정 리비전 변경을 듣는다 (ADR-0010 결정 2 "LISTEN/NOTIFY로 즉시 전파", ingest-config.md IC-D6).
//
// 커밋한 server 프로세스는 ConfigChangeLog.committed로 바로 깨우지만, 다른 server 프로세스(단계 2 이중화)·DB를 손으로
// 고친 경우는 알림으로만 안다. 알림은 연결이 끊기면 잃으므로 다시 붙을 때와 주기마다 머리 행을 직접 읽어 메운다.

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/**
 * LISTEN 스레드 하나. {@link #start()}로 시작하고 {@link #close()}로 멈춘다. 연결 하나를 계속 쥔다(데이터 소스 상한에서
 * 하나를 쓴다).
 */
public final class RevisionWatcher implements AutoCloseable {

    /** 알림을 기다리는 한 번의 길이. 멈춤 요청을 이 간격 안에 알아챈다. */
    static final Duration RECEIVE_TIMEOUT = Duration.ofMillis(500);

    /** 알림을 놓쳤을 때를 메우는 직접 읽기 간격. 설정 반영 목표 5초(IC-N8)보다 짧다. */
    static final Duration POLL_INTERVAL = Duration.ofSeconds(3);

    /** 다시 붙기 대기(1초에서 두 배씩, 30초까지). ingest의 백오프(ingest-config.yaml 503)와 같은 범위다. */
    private static final Duration MIN_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    private static final System.Logger LOG = System.getLogger(RevisionWatcher.class.getName());

    /** 수신 설정 리비전 머리 행. */
    private static final String CONFIG_HEAD = "SELECT revision FROM data.config_revision_head WHERE singleton";

    private final DataSource dataSource;
    private final RevisionSignal signal;
    /** LISTEN 채널. 코드 상수만 받는다(외부 입력이 아니다 — LISTEN은 식별자라 바인딩할 수 없다). */
    private final String channel;
    /** 지금 리비전 한 값을 돌려주는 질의(행이 없으면 0으로 본다). */
    private final String headQuery;
    private final String threadName;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicReference<Thread> thread = new AtomicReference<>();
    /** 마지막으로 LISTEN 연결이 살아 있었는가. DB 상태 화면(DatabaseStatus)이 읽는다. */
    private final AtomicBoolean connected = new AtomicBoolean();

    public RevisionWatcher(DataSource dataSource, RevisionSignal signal) {
        this(dataSource, signal, ConfigRevisions.CHANNEL, CONFIG_HEAD, "config-revision-listen");
    }

    /**
     * 다른 리비전(전송 설정 FW-D7 등)을 같은 방식으로 듣는다. 수신 설정과 같은 LISTEN·직접 읽기·다시 붙기 규칙을 세 번째로
     * 복사하지 않으려고 연 생성자다(docs/coding-rules.md §2.8).
     *
     * @param channel NOTIFY 채널 이름. 코드 상수여야 한다
     * @param headQuery 리비전 숫자 하나를 돌려주는 SELECT. 코드 상수여야 한다
     * @param threadName 듣기 스레드 이름
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "데이터 소스·서비스는 server 전체가 함께 쓰는 공유 객체다(스레드 안전). 복사할 수 있는 값이 아니다")
    public RevisionWatcher(DataSource dataSource, RevisionSignal signal, String channel, String headQuery,
            String threadName) {
        if (!channel.matches("^[a-z][a-z0-9_]{0,62}$")) {
            throw new IllegalArgumentException("채널 이름은 소문자 식별자다: " + channel);
        }
        this.dataSource = dataSource;
        this.signal = signal;
        this.channel = channel;
        this.headQuery = headQuery;
        this.threadName = threadName;
    }

    /** 듣기 스레드를 띄운다. 두 번 부르면 두 번째는 아무것도 하지 않는다. */
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread worker = Thread.ofPlatform().daemon().name(threadName).unstarted(this::loop);
        thread.set(worker);
        worker.start();
    }

    /** LISTEN 연결이 지금 붙어 있는가. */
    public boolean connected() {
        return connected.get();
    }

    private void loop() {
        Duration backoff = MIN_BACKOFF;
        while (running.get()) {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(true);
                try (Statement statement = connection.createStatement()) {
                    // 채널 이름은 코드 상수이고 생성자가 식별자 모양을 확인했다. LISTEN은 식별자라 바인딩할 수 없다.
                    statement.execute("LISTEN " + channel);
                }
                signal.observe(readHead(connection));
                connected.set(true);
                backoff = MIN_BACKOFF;
                listen(connection);
            } catch (SQLException | RuntimeException e) {
                connected.set(false);
                if (!running.get()) {
                    return;
                }
                // 원인 메시지에 접속 문자열이 섞일 수 있어 종류만 남긴다(docs/coding-rules.md §3.4).
                LOG.log(System.Logger.Level.WARNING, "설정 변경 알림(LISTEN) 연결이 끊겼다. {0}초 뒤 다시 붙는다: {1}",
                        backoff.toSeconds(), e.getClass().getName());
                if (!sleep(backoff)) {
                    return;
                }
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            }
        }
        connected.set(false);
    }

    private void listen(Connection connection) throws SQLException {
        PGConnection postgres = connection.unwrap(PGConnection.class);
        long nextPoll = System.nanoTime() + POLL_INTERVAL.toNanos();
        while (running.get()) {
            PGNotification[] notifications = postgres.getNotifications((int) RECEIVE_TIMEOUT.toMillis());
            if (notifications != null) {
                for (PGNotification notification : notifications) {
                    raise(notification.getParameter());
                }
            }
            if (System.nanoTime() - nextPoll >= 0) {
                signal.observe(readHead(connection));
                nextPoll = System.nanoTime() + POLL_INTERVAL.toNanos();
            }
        }
    }

    /** 알림 본문은 리비전 숫자다. 숫자가 아니면(다른 프로그램이 같은 채널에 보냈다) 무시하고 다음 직접 읽기에 맡긴다. */
    private void raise(String payload) {
        try {
            signal.raise(Long.parseLong(payload));
        } catch (NumberFormatException e) {
            LOG.log(System.Logger.Level.DEBUG, "숫자가 아닌 설정 변경 알림을 무시한다");
        }
    }

    private long readHead(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(headQuery);
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0;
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

    /** 멈추고 스레드가 끝나기를 기다린다(알림 대기 한 번 길이 안). 여러 번 불러도 된다. */
    @Override
    public void close() {
        running.set(false);
        Thread worker = thread.getAndSet(null);
        if (worker == null) {
            return;
        }
        worker.interrupt();
        try {
            worker.join(RECEIVE_TIMEOUT.multipliedBy(4).toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
