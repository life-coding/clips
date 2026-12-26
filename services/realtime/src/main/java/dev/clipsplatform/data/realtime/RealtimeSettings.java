package dev.clipsplatform.data.realtime;

// realtime 설정. 키 이름은 data.realtime.*(ADR-0008 — 제품명을 쓰지 않는다)이고 Journal 경로는 Journal 설정 키(data.journal.*)를
// 그대로 쓴다 — 같은 장비에서 ingest와 같은 값을 읽게.

import java.net.URI;
import dev.clipsplatform.platform.internalauth.InternalToken;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/**
 * 설정. 불변이다.
 *
 * @param journalRoot Journal primary 루트({@code data.journal.root})
 * @param journalSpillRoot spill 루트({@code data.journal.spill_root}), 없으면 빈 값
 * @param serverBase server 내부 포트 주소({@code data.realtime.server_url}, 기본 http://127.0.0.1:8081)
 * @param internalPort 이 프로세스 내부 포트({@code data.realtime.internal_port}, 기본 9301)
 * @param stateDir 로컬 룰 스냅샷 디렉터리({@code data.realtime.state_dir})
 * @param instance 같은 역할이 여럿일 때 이름({@code data.realtime.instance})
 * @param stateMemoryBytes 룰 상태 메모리 예산({@code data.realtime.state_memory_bytes})
 * @param queueLimit 발동 큐 상한({@code data.realtime.firing_queue_limit})
 * @param internalToken 내부 API 공유 토큰(FX10, 환경 변수 {@code PLATFORM_INTERNAL_TOKEN}만 — 설정 파일에 두지 않는다)
 */
record RealtimeSettings(Path journalRoot, Optional<Path> journalSpillRoot, URI serverBase, int internalPort,
        Path stateDir, Optional<String> instance, long stateMemoryBytes, int queueLimit, InternalToken internalToken) {

    /** 개발 기본 토큰으로(시험). */
    RealtimeSettings(Path journalRoot, Optional<Path> journalSpillRoot, URI serverBase, int internalPort, Path stateDir,
            Optional<String> instance, long stateMemoryBytes, int queueLimit) {
        this(journalRoot, journalSpillRoot, serverBase, internalPort, stateDir, instance, stateMemoryBytes, queueLimit,
                InternalToken.fromEnvironment(Map.of()));
    }

    static final String KEY_JOURNAL_ROOT = "data.journal.root";
    static final String KEY_JOURNAL_SPILL_ROOT = "data.journal.spill_root";
    static final String KEY_SERVER_URL = "data.realtime.server_url";
    static final String KEY_INTERNAL_PORT = "data.realtime.internal_port";
    static final String KEY_STATE_DIR = "data.realtime.state_dir";
    static final String KEY_INSTANCE = "data.realtime.instance";
    static final String KEY_STATE_MEMORY = "data.realtime.state_memory_bytes";
    static final String KEY_QUEUE_LIMIT = "data.realtime.firing_queue_limit";

    /** server 내부 포트 기본값(alerting.yaml postRealtimeFirings servers 8081). */
    static final String DEFAULT_SERVER_URL = "http://127.0.0.1:8081";

    /** 기본 instance 글자 규칙(alerting.yaml FiringBatch.instance 64자). 공백·제어 문자 없는 ASCII. */
    private static final int MAX_INSTANCE = 64;

    RealtimeSettings {
        if (internalPort < 0 || internalPort > 65_535) {
            throw new IllegalArgumentException(KEY_INTERNAL_PORT + "는 0~65535다");
        }
        if (queueLimit < 1) {
            throw new IllegalArgumentException(KEY_QUEUE_LIMIT + "는 1 이상이다");
        }
        if (instance.isPresent() && !validInstance(instance.get())) {
            throw new IllegalArgumentException(KEY_INSTANCE + "는 1~64자 ASCII(공백 없음)다");
        }
        String scheme = serverBase.getScheme();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException(KEY_SERVER_URL + "는 http(s) 주소다");
        }
    }

    private static boolean validInstance(String name) {
        if (name.isEmpty() || name.length() > MAX_INSTANCE) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < '!' || c > '~') {
                return false;
            }
        }
        return true;
    }

    /**
     * 키·값에서 읽는다(내부 토큰은 개발 기본값). 시험용.
     */
    static RealtimeSettings from(Map<String, String> values) {
        return from(values, Map.of());
    }

    /**
     * 키·값에서 읽는다. 없는 키는 기본값. {@code data.journal.root}는 반드시 있어야 한다. 내부 토큰은 {@code environment}에서만 읽는다.
     *
     * @param environment 보통 {@code System.getenv()}
     * @throws IllegalArgumentException 값이 틀렸다. 메시지에 키 이름이 들어간다(값은 넣지 않는다)
     */
    static RealtimeSettings from(Map<String, String> values, Map<String, String> environment) {
        String root = values.get(KEY_JOURNAL_ROOT);
        if (root == null || root.isBlank()) {
            throw new IllegalArgumentException(KEY_JOURNAL_ROOT + "가 필요하다");
        }
        try {
            return new RealtimeSettings(Path.of(root),
                    Optional.ofNullable(values.get(KEY_JOURNAL_SPILL_ROOT)).filter(v -> !v.isBlank()).map(Path::of),
                    URI.create(values.getOrDefault(KEY_SERVER_URL, DEFAULT_SERVER_URL)),
                    Integer.parseInt(values.getOrDefault(KEY_INTERNAL_PORT, Integer.toString(InternalServer.DEFAULT_PORT))),
                    Path.of(values.getOrDefault(KEY_STATE_DIR, "realtime-state")),
                    Optional.ofNullable(values.get(KEY_INSTANCE)).filter(v -> !v.isBlank()),
                    Long.parseLong(values.getOrDefault(KEY_STATE_MEMORY, Long.toString(MemoryBudget.DEFAULT_BYTES))),
                    Integer.parseInt(values.getOrDefault(KEY_QUEUE_LIMIT,
                            Integer.toString(FiringSender.DEFAULT_QUEUE_LIMIT))),
                    InternalToken.fromEnvironment(environment));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("data.realtime.* 숫자 설정이 정수가 아니다", e);
        }
    }
}
