package dev.clipsplatform.bootstrap;

// 설정의 엔진 이름 → QueryEngine 인스턴스. 등록 지점이 data-query에 없는 이유: 엔진 모듈이 data-query를 구현하므로
// data-query가 엔진 모듈을 알면 순환한다(H4 목표). 조립은 맨 위(bootstrap)에서만 한다(ADR-0001).

import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.store.clickhouse.query.ClickHouseEngine;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 엔진을 만들고, 엔진마다 등록했는지·왜 못 했는지를 남긴다.
 *
 * <p><b>조용히 빠지는 엔진이 없게 한다</b> (H4 산출물). 만들 수 없는 엔진(설정이 틀렸다, 모르는 이름이다)은
 * 등록하지 않고 {@link EngineReport}에 이유를 담는다. 만들었지만 지금 응답하지 않는 엔진은 <b>등록한다</b> —
 * 요청 때 {@code engine-unavailable}(503)로 거절되고, 저장소가 나중에 뜨면 그대로 쓰인다. 시작 순서에 묶이지
 * 않게 하기 위해서다(services/store-lucene/README.md "server 쪽 조립").
 */
final class EngineAssembly {

    static final String CLICKHOUSE = ClickHouseEngine.NAME;
    static final String LUCENE = "lucene";
    static final String MEMORY = InMemoryQueryEngine.DEFAULT_NAME;

    private EngineAssembly() {
    }

    /**
     * 설정대로 엔진을 만든다.
     *
     * @param config 엔진 이름 목록과 엔진별 설정
     * @param memoryRecords {@code memory} 엔진이 담을 레코드. 운영 진입점은 빈 목록을 넘긴다
     * @return 만든 엔진(설정 순서 그대로, 첫 번째가 기본 엔진)과 엔진별 결과. 엔진이 하나도 없을 수 있다
     */
    static Assembled assemble(ServerConfig config, List<MemoryRecord> memoryRecords) {
        List<QueryEngine> engines = new ArrayList<>();
        List<AutoCloseable> closeables = new ArrayList<>();
        List<EngineReport> reports = new ArrayList<>();
        for (String name : config.engines()) {
            try {
                QueryEngine engine = create(name, config, memoryRecords, closeables);
                engines.add(engine);
                reports.add(EngineReport.registered(name, engine.available()));
            } catch (RuntimeException e) {
                // 엔진 하나의 설정 실패가 프로세스 전체를 막지 않는다. 이유는 시작 로그에 남는다.
                reports.add(EngineReport.skipped(name, reason(e, config)));
            }
        }
        return new Assembled(engines, closeables, reports);
    }

    private static QueryEngine create(String name, ServerConfig config, List<MemoryRecord> memoryRecords,
            List<AutoCloseable> closeables) {
        switch (name) {
            case CLICKHOUSE:
                return ClickHouseEngine.create(config.storeProperties());
            case LUCENE: {
                RemoteQueryEngine engine =
                        new RemoteQueryEngine(RemoteEngineConfig.of(LUCENE, URI.create(config.luceneUrl())));
                // HTTP 클라이언트와 마감 감시 스레드를 종료 때 닫는다(store-lucene README).
                closeables.add(engine);
                return engine;
            }
            case MEMORY:
                return new InMemoryQueryEngine(MEMORY, memoryRecords);
            default:
                throw new IllegalArgumentException("모르는 엔진 이름이다. 붙일 수 있는 엔진: "
                        + List.of(CLICKHOUSE, LUCENE, MEMORY));
        }
    }

    /**
     * 실패 이유를 로그에 쓸 수 있게 만든다. 엔진 모듈의 예외 메시지는 키 이름 위주지만, 혹시 비밀값이 섞여도
     * 나가지 않게 가리고(docs/coding-rules.md §3.4) 제어문자를 지운다(§3.2 로그 위조).
     */
    private static String reason(RuntimeException e, ServerConfig config) {
        String message = Optional.ofNullable(e.getMessage()).orElse(e.getClass().getSimpleName());
        Optional<String> secret = config.secretValue();
        if (secret.isPresent()) {
            message = message.replace(secret.get(), "****");
        }
        return SafeText.safe(message);
    }

    /**
     * 조립 결과.
     *
     * @param engines 등록할 엔진. 설정 순서다
     * @param closeables 종료 때 닫을 자원
     * @param reports 설정에 있던 엔진마다 하나
     */
    record Assembled(List<QueryEngine> engines, List<AutoCloseable> closeables, List<EngineReport> reports) {
        Assembled {
            engines = List.copyOf(engines);
            closeables = List.copyOf(closeables);
            reports = List.copyOf(reports);
        }
    }

    /**
     * 엔진 하나의 등록 결과.
     *
     * @param name 설정의 엔진 이름
     * @param registered 등록했는가
     * @param availableAtStart 등록했다면 시작 시점에 응답했는가
     * @param reason 등록하지 않았다면 그 이유. 비밀값을 가린 값이다
     */
    record EngineReport(String name, boolean registered, boolean availableAtStart, Optional<String> reason) {

        static EngineReport registered(String name, boolean available) {
            return new EngineReport(name, true, available, Optional.empty());
        }

        static EngineReport skipped(String name, String reason) {
            return new EngineReport(name, false, false, Optional.of(reason));
        }

        /** 시작 로그 한 줄. */
        String describe() {
            if (!registered) {
                return "엔진 " + name + ": 등록하지 않음 — " + reason.orElse("");
            }
            return "엔진 " + name + ": 등록함" + (availableAtStart ? ", 응답함"
                    : ", 지금 응답하지 않음(요청은 engine-unavailable로 거절된다. 저장소가 뜨면 그대로 쓰인다)");
        }
    }
}
