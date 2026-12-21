package dev.clipsplatform.data.ingestconfig;

// 장비 유형 이름 → 코드 캐시(알람 룰 applies_to 풀이 — 작업 H35, H36 lead 결정 ①·③).
// 내장은 콘텐츠(불변), 사용자 정의는 data.device_type을 한 번에 읽어 메모리에 둔다. 무효화는 수신 설정 리비전 신호(RevisionSignal)다 —
// 장비 유형 등록·수정·폐기는 언제나 리비전을 올린다(ConfigChangeLog). 그래서 알람의 발동 저장·스냅샷 트랜잭션 안에서 이름을 풀 때 DB 연결을
// 하나 더 쓰지 않는다(H35 남은 문제 3).
//
// 감시 스레드가 신호를 기다리다 표를 다시 읽고, 사용자 정의 이름·코드가 바뀌었으면 변경 통지(onChange)를 부른다(기동 때도 한 번 —
// 저장 직후 죽은 틈을 메운다, lead 2026-12-22). 통지는 표를 새로 읽은
// 뒤에만 간다 — 알람이 리비전을 올리고 스냅샷을 다시 만들 때 새 표를 보게 한다.

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * 장비 유형 코드표. 스레드 안전하다. {@link #start}로 감시 스레드를 띄우고 {@link #close()}로 멈춘다.
 *
 * <p>읽은 표의 신선도: 신호의 리비전이 표를 읽을 때와 다르면 낡은 것이다. 감시 스레드가 신호를 받자마자 다시 읽으므로 호출자는 보통
 * 메모리만 본다. 감시 스레드보다 호출자가 먼저 오면(방금 만든 유형으로 바로 룰을 저장한다) 호출자가 그 자리에서 다시 읽는다 — 리비전 하나에
 * 한 번이다.
 */
public final class DeviceTypeCodeIndex implements AutoCloseable {

    /** 신호가 조용할 때도 이 간격마다 깨어 낡았는지 본다(신호를 놓친 경우의 안전망 — 신호 자체는 LISTEN·직접 읽기로 메워진다). */
    static final Duration IDLE_WAIT = Duration.ofSeconds(30);

    /** 표 읽기나 변경 통지가 실패했을 때 다시 하기까지. 수신 설정 RevisionWatcher의 최소 대기와 같다. */
    static final Duration RETRY = Duration.ofSeconds(1);

    private static final System.Logger LOG = System.getLogger(DeviceTypeCodeIndex.class.getName());

    /** 표 한 벌. {@code revision}은 읽기 시작 전의 신호 값이다(읽는 도중 바뀌면 낡은 것으로 보여 다시 읽는다). */
    private record Loaded(long revision, Map<String, Long> custom) {
    }

    private final Map<String, Long> builtin;
    private final RevisionSignal signal;
    private final Supplier<Map<String, Long>> loadCustom;
    private final AtomicReference<Loaded> cache = new AtomicReference<>();
    /** 마지막으로 통지한(또는 처음 읽은) 사용자 정의 표. 감시 스레드가 이것과 비교해 바뀌었는지 안다. */
    private final AtomicReference<Map<String, Long>> announced = new AtomicReference<>();
    private final Object reloadLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean();
    /**
     * 기동 통지가 남았다(lead 2026-12-22): 장비 유형을 커밋하고 리비전을 올리기 전에 server가 죽었으면 그 변경을 알 길이 없다 — 기동 때
     * 새 표를 읽은 뒤 한 번 알려 메운다. 기동은 드물어 realtime이 스냅샷을 다시 받는 비용이 작다.
     */
    private final AtomicBoolean startupPending = new AtomicBoolean();
    private final AtomicReference<Thread> thread = new AtomicReference<>();

    DeviceTypeCodeIndex(ContentPack content, RevisionSignal signal, Supplier<Map<String, Long>> loadCustom) {
        Map<String, Long> live = new HashMap<>();
        for (DeviceType type : content.deviceTypes().values()) {
            // 폐기된 내장(옛 IPS 6)은 풀지 않는다 — 같은 이름을 다른 코드가 이어받았다.
            if (!type.retired()) {
                live.put(DeviceTypes.nameKey(type.name()), type.code());
            }
        }
        this.builtin = Map.copyOf(live);
        this.signal = signal;
        this.loadCustom = loadCustom;
    }

    /** 설정 저장소의 사용자 정의 유형(폐기 제외)으로 만든다. */
    static DeviceTypeCodeIndex of(DataSource dataSource, ContentPack content, RevisionSignal signal) {
        return new DeviceTypeCodeIndex(content, signal, () -> Tx.read(dataSource, "장비 유형 코드표", tx -> {
            Map<String, Long> custom = new HashMap<>();
            try (PreparedStatement statement = tx.prepareStatement(
                    "SELECT name_key, code FROM data.device_type WHERE NOT retired");
                    ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    custom.put(rows.getString(1), rows.getLong(2));
                }
            }
            return Map.copyOf(custom);
        }));
    }

    /**
     * 장비 유형 이름 → 코드. 이름 비교는 유일성 규칙과 같다(대소문자 무시, {@code -}와 {@code _}는 같은 글자 — DeviceTypes.nameKey).
     * 폐기된 유형은 풀지 않는다. 보통은 메모리만 본다.
     *
     * @param name 룰에 적힌 이름(사용자 입력이다 — 길이 규칙 밖이면 찾지 않는다)
     * @return 코드. 모르는 이름·폐기된 유형이면 빈 값
     * @throws ConfigStorageException 표가 낡아 다시 읽다 실패했다
     */
    public OptionalLong codeOf(String name) {
        if (name == null || name.length() < DeviceTypes.MIN_NAME || name.length() > DeviceTypes.MAX_NAME) {
            return OptionalLong.empty();
        }
        String key = DeviceTypes.nameKey(name);
        Long code = builtin.get(key);
        if (code != null) {
            return OptionalLong.of(code);
        }
        code = fresh().custom().get(key);
        return code == null ? OptionalLong.empty() : OptionalLong.of(code);
    }

    private Loaded fresh() {
        Loaded loaded = cache.get();
        return loaded == null || stale(loaded) ? reload() : loaded;
    }

    private boolean stale(Loaded loaded) {
        long current = signal.current();
        // 신호를 아직 모르면(LISTEN 연결 전) 늘 낡은 것으로 본다 — 바뀌었는지 알 길이 없다.
        return current == RevisionSignal.UNKNOWN || current != loaded.revision();
    }

    /** 표를 다시 읽는다. 동시에 여럿이 와도 한 번만 읽는다(먼저 읽은 것이 이미 신선하면 그대로 준다). */
    private Loaded reload() {
        synchronized (reloadLock) {
            Loaded known = cache.get();
            if (known != null && !stale(known)) {
                return known;
            }
            long revision = signal.current();
            Loaded fresh = new Loaded(revision, loadCustom.get());
            cache.set(fresh);
            // 처음 읽은 표가 비교 기준이다. 기동 때의 한 번은 표와 상관없이 감시 스레드가 알린다(startupPending).
            announced.compareAndSet(null, fresh.custom());
            return fresh;
        }
    }

    /**
     * 감시 스레드를 띄운다. 표를 읽은 뒤 {@code onChange}를 한 번 부르고(기동 — {@link #startupPending}), 그 뒤로는 사용자 정의
     * 이름·코드가 바뀌면(등록·이름 변경·폐기) 부른다 — 언제나 표를 새로 읽은 뒤다. {@code onChange}가 실패하면(예외) 잠시 뒤 다시 부른다.
     * 두 번째 호출은 아무것도 하지 않는다.
     *
     * @param onChange 감시 스레드에서만 불린다
     */
    public void start(Runnable onChange) {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        startupPending.set(true);
        Thread worker = Thread.ofPlatform().daemon().name("device-type-code-index").unstarted(() -> loop(onChange));
        thread.set(worker);
        worker.start();
    }

    private void loop(Runnable onChange) {
        while (running.get()) {
            long since = signal.current();
            boolean settled;
            try {
                refreshAndAnnounce(onChange);
                settled = true;
            } catch (RuntimeException e) {
                // 원인 메시지에 접속 문자열이 섞일 수 있어 종류만 남긴다(docs/coding-rules.md §3.4).
                LOG.log(System.Logger.Level.WARNING, "장비 유형 코드표 갱신·변경 통지 실패. {0}초 뒤 다시 한다: {1}",
                        RETRY.toSeconds(), e.getClass().getName());
                settled = false;
            }
            try {
                if (settled) {
                    signal.awaitChange(since, IDLE_WAIT);
                } else {
                    Thread.sleep(RETRY);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 낡았으면 다시 읽고, 기동 통지가 남았거나 통지한 표와 다르면 통지한다. 감시 스레드(와 시험)만 부른다. */
    void refreshAndAnnounce(Runnable onChange) {
        Loaded loaded = fresh();
        Map<String, Long> before = announced.get();
        if (startupPending.get() || (before != null && !before.equals(loaded.custom()))) {
            onChange.run();
            startupPending.set(false);
            announced.set(loaded.custom());
            LOG.log(System.Logger.Level.INFO, "장비 유형 코드표를 알린다(기동 또는 사용자 정의 유형 변경, 유형 {0}개)",
                    loaded.custom().size());
        }
    }

    /** 멈추고 스레드가 끝나기를 기다린다. 여러 번 불러도 된다. */
    @Override
    public void close() {
        running.set(false);
        Thread worker = thread.getAndSet(null);
        if (worker == null) {
            return;
        }
        worker.interrupt();
        try {
            worker.join(RETRY.multipliedBy(4).toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
