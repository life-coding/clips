package dev.clipsplatform.data.query;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 이름으로 엔진을 찾는 등록부. {@code clickhouse}, {@code lucene}, 테스트의 {@code memory}가 들어온다.
 *
 * <p><b>엔진 인스턴스를 외부로 내주지 않는다.</b> 공개 메서드는 이름·capability·가용 여부만 돌려준다.
 * 실행은 {@link QueryExecutor}를 거쳐야 하고, 거기서만 {@link ExecutionContext}가 만들어진다.
 * 테넌트 주입을 우회하는 경로를 구조적으로 없애기 위한 것이다 (ADR-0002, docs/coding-rules.md §3.3).
 * {@code QueryEngineRegistryTest}가 이 성질을 리플렉션으로 검사한다.
 *
 * <p>불변이므로 스레드 안전하다. 등록은 조립 시점(bootstrap)에 한 번만 한다.
 */
public final class QueryEngineRegistry {

    private final Map<String, QueryEngine> engines;
    private final String defaultEngine;

    /**
     * @param engines 등록할 엔진. 비어 있을 수 없고 이름이 겹칠 수 없다. 첫 번째가 기본 엔진이다
     * @throws IllegalArgumentException 비어 있거나 이름이 겹친다
     */
    public QueryEngineRegistry(List<? extends QueryEngine> engines) {
        if (engines.isEmpty()) {
            throw new IllegalArgumentException("엔진이 하나도 등록되지 않았다");
        }
        Map<String, QueryEngine> index = new LinkedHashMap<>();
        for (QueryEngine engine : engines) {
            if (index.put(engine.name(), engine) != null) {
                throw new IllegalArgumentException("엔진 이름이 겹친다: " + engine.name());
            }
        }
        this.engines = Map.copyOf(index);
        // 기본 엔진은 등록 순서의 첫 번째다. 조립하는 쪽(bootstrap)이 순서로 기본값을 정한다.
        this.defaultEngine = engines.get(0).name();
    }

    /** 등록된 엔진 이름. */
    public Set<String> names() {
        return engines.keySet();
    }

    /** 요청에 {@code engine}이 없을 때 쓸 엔진 이름. */
    public String defaultEngineName() {
        return defaultEngine;
    }

    public boolean contains(String name) {
        return engines.containsKey(name);
    }

    /** 그 엔진이 지금 질의를 받을 수 있는가. 등록되지 않은 이름이면 false. */
    public boolean available(String name) {
        QueryEngine engine = engines.get(name);
        return engine != null && engine.available();
    }

    /** 그 엔진의 capability. 등록되지 않은 이름이면 빈 값. */
    public Optional<Capabilities> capabilities(String name) {
        return Optional.ofNullable(engines.get(name)).map(QueryEngine::capabilities);
    }

    /**
     * 실행할 엔진을 집는다. 같은 패키지의 {@link QueryExecutor}만 쓴다.
     *
     * @throws QueryException 등록되지 않았거나 지금 쓸 수 없다
     */
    QueryEngine require(String name) throws QueryException {
        QueryEngine engine = engines.get(name);
        if (engine == null) {
            throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "등록되지 않은 엔진이다: " + name);
        }
        if (!engine.available()) {
            throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "엔진이 응답하지 않는다: " + name);
        }
        return engine;
    }
}
