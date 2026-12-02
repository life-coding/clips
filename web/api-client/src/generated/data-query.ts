/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/data-query.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/dictionaries": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 코드값 사전 목록
         * @description 화면이 코드값을 라벨로 바꿀 때 쓰는 사전의 목록이다. `FieldDescriptor.label_dictionary`가
         *     여기의 `name`을 가리킨다.
         *
         *     사전 수는 콘텐츠가 정하는 작은 수라서 **페이징하지 않는다.**
         *
         *     # 이 API가 내주는 사전
         *
         *     **저장된 코드값 → 라벨** 방향의 표시용 사전이다 (`device_type`, `module_id`,
         *     `severity`, `proto` 등). 파서가 장비 원래 값을 공통 모델 값으로 바꿀 때 쓰는 변환표
         *     (`schema/dictionaries/*.json`의 `tables`)는 수집 쪽 콘텐츠이고 **여기에 나오지 않는다.**
         *     화면은 저장된 값만 보기 때문이다.
         *
         *     `ETag`는 목록에 든 사전 버전 전체에서 나온다. 어느 사전 하나가 바뀌어도 달라진다.
         *
         */
        get: operations["listDictionaries"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/dictionaries/{name}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 코드값 사전 하나 (항목 전체)
         * @description 사전 하나의 항목 **전체**를 돌려준다. 페이징하지 않는다 — 가장 큰 사전(`module_id`)도
         *     수백 항목이고, 화면은 한 번 받아 두고 라벨을 바꾼다.
         *
         *     # 캐시
         *
         *     사전은 드물게 바뀐다. 서버는 `ETag`(사전 버전에서 만든 불투명 값)를 주고,
         *     클라이언트가 `If-None-Match`로 돌려보내면 같을 때 `304`를 준다. 클라이언트는 ETag를
         *     해석하지 않는다 — 버전 비교는 본문의 `version`으로 한다.
         *
         *     # 사전에 없는 코드
         *
         *     저장된 값이 사전에 없을 수 있다(콘텐츠보다 새 장비, 미지정 0). 화면은 **원래 코드를
         *     그대로** 보여준다. 라벨을 지어내지 않는다.
         *
         *     # 다국어
         *
         *     `display_name`은 v0에서 언어 하나(콘텐츠에 적힌 그대로)다. 언어별 표시 문자열은 정하지
         *     않았다 (spec/openapi/README.md §5 O5). 나중에 선택 필드로 더한다.
         *
         */
        get: operations["getDictionary"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/fields": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 검색에 쓸 수 있는 필드 목록
         * @description IR의 좌변에 쓸 수 있는 필드와 그 타입을 돌려준다. 화면의 컬럼 선택, 조건 입력,
         *     결과 렌더링이 이 목록을 쓴다.
         *
         *     내용의 원천은 **스키마 레지스트리(A 흐름)** 다. server는 그대로 노출한다.
         *     자동완성과 필드 설명 툴팁은 A 연결 후 후속 작업이다.
         *
         */
        get: operations["listLogFields"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/presets": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 범위별 검색 프리셋 (기본 컬럼, 자주 쓰는 필드, 히스토그램 기본 분할)
         * @description 검색 화면이 범위(카테고리·장비 유형·모듈)를 고를 때 한 번 받아 두는 **작은 객체**다
         *     (docs/ui/search.md §3.3·§3.6·§3.7). 필드 목록(`/api/v1/logs/fields`)과 따로 둔다 —
         *     필드 목록은 페이징되고 `tier`·`q`로 좁히는 목록인데, 프리셋은 그 조건과 무관하게 범위
         *     하나에 하나만 있다.
         *
         *     내용의 원천은 **스키마 콘텐츠(A 흐름)** 다. 이 명세는 모양과 고르는 규칙만 정한다.
         *     엔진은 장비 종류로 분기하지 않는다 — 범위별 차이는 콘텐츠가 표현한다 (ADR-0009).
         *
         *     # 고르는 규칙 (가장 좁은 범위 → 넓은 범위 → 공통)
         *
         *     범위 축 세 개는 모두 선택이다. 서버는 아래 순서로 후보 프리셋을 찾고, **항목마다**
         *     (`default_columns`, `popular_fields`, `histogram_split`) 처음으로 값을 정의한 후보를 쓴다.
         *
         *     1. `module_id` — 모듈 하나의 프리셋
         *     2. `category` — 카테고리의 프리셋. `module_id`만 주고 `category`를 생략하면 서버가
         *        모듈의 카테고리(`module_id` 사전의 `category`)로 채운다
         *     3. `device_type` — 장비 유형의 프리셋
         *     4. 공통 프리셋 — 항상 있다
         *
         *     카테고리를 장비 유형보다 좁게 보는 이유: 한 장비 유형(XTG)이 트래픽·위협·시스템 로그를
         *     모두 내므로, 결과 표의 컬럼은 장비 유형보다 카테고리에 더 크게 좌우된다.
         *
         *     콘텐츠에서 항목을 **생략**하면 "넓은 범위를 따른다"는 뜻이고, `histogram_split`을
         *     **`null`로 적으면** "분할하지 않는다"는 뜻이다. 응답의 `sources`가 항목마다 어느
         *     단계에서 왔는지 알려준다.
         *
         *     화면이 한 축에서 **여러 값**(장비 유형 칩 두 개)을 골랐으면 그 축을 생략해서 보낸다.
         *     프리셋은 한 범위에 하나라서 여러 값을 합치는 규칙을 두지 않는다.
         *
         *     # 값 검증
         *
         *     - 사전(`/api/v1/dictionaries/{name}`)에 없는 `category`·`device_type`·`module_id`는
         *       `400`(`common.bad-request`)이다. 오타가 조용히 공통 프리셋으로 바뀌지 않게 한다.
         *     - 사전에 있지만 프리셋이 없는 값은 오류가 아니다. 다음 단계로 넘어간다.
         *     - 프리셋이 가리키는 필드가 현재 스키마 레지스트리에 없으면(콘텐츠 불일치) 서버는 그 필드를
         *       **빼고** 돌려준다. 화면이 모르는 컬럼을 그리지 않게 한다.
         *
         *     # 캐시
         *
         *     `ETag`는 프리셋을 만든 콘텐츠 버전과 범위에서 나온다. 클라이언트는 값을 해석하지 않고
         *     `If-None-Match`로 돌려보낸다. 같으면 `304`다.
         *
         */
        get: operations["getSearchPreset"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/search": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 로그 검색
         * @description DSL 문자열 또는 IR을 받아 로그를 검색한다. 시간 범위는 **필수**다.
         *     결과는 커서로 이어 읽는다.
         *
         *     스트리밍: 대량 결과(Q6)는 힙에 모두 올리지 않고 흘려보내는 구조여야 한다.
         *     v0의 본문 형식은 JSON 하나이고, 내보내기 포맷(CSV·Excel)은 범위 밖이다.
         *
         *     **스트리밍 중 오류 (H4, S3에서 명확화).** 본문을 흘려보내므로 상태 코드는 첫 바이트와 함께
         *     나간다. 그래서 실패가 언제 났느냐에 따라 알리는 방법이 다르다.
         *
         *     | 실패 시점 | 서버 | 클라이언트가 보는 것 |
         *     |---|---|---|
         *     | 응답 첫 바이트를 쓰기 **전** (검증, 미지원, 사전 상한, 엔진 실행 초기 실패) | 해당 4xx/5xx + `application/problem+json`. 아래 응답 목록 그대로 | 보통의 오류 응답 |
         *     | 첫 바이트를 쓴 **뒤** (`200`이 이미 나감) | 본문을 끝맺지 않고 **연결을 끊는다.** HTTP/1.1은 chunked 종료 청크(`0\r\n\r\n`)를 보내지 않고 닫고, HTTP/2는 `RST_STREAM`. 오류 정보를 본문에 덧붙이지 않는다 | 끝나지 않은 chunked 본문, 연결 끊김 |
         *
         *     - 클라이언트는 끝나지 않은 본문(종료 청크 없이 끊김, JSON이 닫히지 않음)을 **실패로 다룬다.**
         *       그때까지 받은 행을 완전한 결과나 `truncated`인 결과로 보이지 않는다. 다시 요청하거나 오류를 표시한다.
         *     - 본문 뒤에 오류를 덧붙이지 않는 이유: v0 본문은 JSON 하나라 중간에 problem을 넣으면 JSON이 깨지고,
         *       정상으로 닫힌 JSON에 오류를 숨기면 잘린 결과를 성공으로 오인한다. 끊으면 HTTP 계층이 실패를 확실히 드러낸다.
         *     - 서버는 끊은 요청을 로그와 지표에 `request_id`와 함께 남긴다(클라이언트는 problem을 받지 못했으므로).
         *       지표 자리는 ops-metrics.yaml `QueryMetrics.stream_aborted_total`(`data.query.stream.aborted_total`)이고
         *       엔진별로는 `by_engine[].stream_aborted_total`이다(S4). 첫 바이트 전에 거절한 요청은 여기에 세지 않는다
         *       (`rejected_total`의 몫이다).
         *     - `200` 뒤의 실패에서도 상태 코드를 바꿀 수 없다는 점은 remote-query.yaml S.3과 같은 이유다. 다만 원격 프로토콜은
         *       NDJSON이라 `error` 줄로 알리고, 이 API는 JSON 하나라 연결을 끊는다.
         *
         */
        post: operations["searchLogs"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/query/compare": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 같은 질의를 두 엔진에 실행해 비교한다 (PoC 전용)
         * @description **저장소 비교 PoC 전용이다. 단계 2에서 제거한다.**
         *
         *     같은 질의를 지정한 엔진들에 각각 실행하고, 엔진별 응답 시간·스캔 행 수와
         *     **결과 일치 여부**를 돌려준다. J(콘솔)의 "양쪽 비교" 토글과 I(bench)가 쓴다.
         *
         *     규칙:
         *
         *     - 한쪽 엔진이 없거나 실패해도 **200을 돌려준다.** 그 엔진의 `status`와 `problem`에
         *       사실을 담는다. 비교 자체가 실패한 것이 아니다.
         *     - 실행된 엔진이 2개 미만이면 `results_match`는 `null`이다 (비교할 수 없다).
         *     - 결과 비교는 `compare_mode`가 정한다. 기본은 `rows`(행 집합 비교)다.
         *     - 콘솔에서 잰 숫자는 판정 근거로 쓰지 않는다. 판정의 주 근거는 bench(I)다.
         *
         */
        post: operations["compareEngines"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/stats/query": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 통계 집계
         * @description Top-N, 시계열, 다차원 집계, 건수, 고유값 개수를 실행한다. 시간 범위는 **필수**다.
         *
         *     결과는 집계 종류와 무관하게 `{ columns, rows }` 표 하나다. 컬럼 이름 규칙은
         *     `spec/ir/README.md` §5가 정한다.
         *
         *     롤업을 썼는지는 `meta.from_rollup`으로 알려준다. 롤업·원본 선택은 엔진이 한다
         *     (docs/architecture.md §5.1: 통계와 대시보드는 롤업만 사용).
         *
         */
        post: operations["queryStats"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
}
export type webhooks = Record<string, never>;
export interface components {
    schemas: {
        /**
         * 집계 질의 IR
         * @description `spec/ir/aggregation.schema.json`으로 검증한다. `QueryIr`과 같은 규칙이다.
         *
         */
        AggregationIr: Record<string, unknown>;
        /**
         * 집계 정의 (IR의 aggregation 노드)
         * @description `spec/ir/aggregation.schema.json#/$defs/Aggregation`으로 검증한다.
         *     DSL 형식 요청에서 집계만 따로 보낼 때 쓴다.
         *
         */
        AggregationSpec: Record<string, unknown>;
        /** 엔진 하나의 실행 결과 */
        CompareEngineResult: {
            engine: components["schemas"]["EngineName"];
            from_rollup?: boolean | null;
            /** @description `status`가 `ok`가 아닐 때의 이유. */
            problem?: components["schemas"]["Problem"] | null;
            returned_rows?: number | null;
            scanned_rows?: number | null;
            /**
             * @description | 값 | 뜻 |
             *     |---|---|
             *     | `ok` | 실행했다 |
             *     | `unavailable` | 그 이름의 엔진이 등록되지 않았다 |
             *     | `error` | 실행 중 실패했다. `problem`에 이유가 있다 |
             *     | `timeout` | `timeout_ms`를 넘겼다 |
             *
             * @enum {string}
             */
            status: "ok" | "unavailable" | "error" | "timeout";
            /** @description `ExecutionMetaBase.store_took_ms`와 같다. 모르면 `null`이거나 생략한다. */
            store_took_ms?: number | null;
            took_ms?: number | null;
            truncated?: boolean | null;
        };
        /** 비교 요청 (PoC 전용) */
        CompareRequest: {
            /**
             * @description 결과 일치를 어떻게 볼지.
             *
             *     | 값 | 뜻 |
             *     |---|---|
             *     | `rows` | 행 집합을 비교한다 (기본). 정렬 순서는 보지 않는다 |
             *     | `row_count` | 행 수만 비교한다 |
             *     | `none` | 비교하지 않는다. 응답 시간만 잰다 |
             *
             * @default rows
             * @enum {string}
             */
            compare_mode?: "rows" | "row_count" | "none";
            /** @description 실행할 엔진 이름. 2개 이상이어야 비교가 된다. */
            engines: components["schemas"]["EngineName"][];
            /**
             * @description 비교할 질의의 종류.
             * @enum {string}
             */
            kind: "search" | "stats";
            /** @description `kind`가 `search`면 `SearchRequest`, `stats`면 `StatsRequest`의 본문이다.
             *     **본문의 `engine`은 무시한다.** 엔진은 `engines`가 정한다.
             *      */
            request: Record<string, unknown>;
            /**
             * @description 엔진 하나당 상한. 넘으면 그 엔진의 `status`가 `timeout`이다.
             * @default 60000
             */
            timeout_ms?: number;
        };
        /** 비교 응답 (PoC 전용) */
        CompareResponse: {
            /** @enum {string} */
            compare_mode?: "rows" | "row_count" | "none";
            engines: components["schemas"]["CompareEngineResult"][];
            /**
             * @description 다를 때 사람이 읽는 이유. 같거나 비교 불가면 `null`.
             * @example 행 수가 다르다: clickhouse 1024, lucene 1019
             */
            mismatch_reason?: string | null;
            request_id?: string;
            /** @description `compare_mode` 기준으로 결과가 같으면 `true`.
             *     **실행에 성공한 엔진이 2개 미만이거나 `compare_mode`가 `none`이면 `null`이다**
             *     (비교할 수 없다는 뜻. `false`와 다르다).
             *      */
            results_match: boolean | null;
        };
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /** 코드값 사전 */
        Dictionary: {
            description?: string | null;
            /** @description 항목 전체. 순서는 `sort_order`가 있으면 그것, 없으면 `code` 오름차순이다.
             *     `code`는 사전 안에서 유일하다.
             *      */
            entries: components["schemas"]["DictionaryEntry"][];
            key_type: components["schemas"]["DictionaryKeyType"];
            name: components["schemas"]["DictionaryName"];
            /** @description 사전 버전. `ETag`와 같은 원천이다. */
            version: number;
        };
        /**
         * 사전 항목 하나
         * @description `code`·`label`만 필수다. 나머지는 사전 종류에 따라 있을 수 있는 **선택 필드**다.
         *     `category`·`device_types`·`source_key`는 `module_id` 사전이 범위 트리
         *     (docs/ui/search.md §3.2)를 그리라고 채운다. 다른 사전에서는 생략한다.
         *
         */
        DictionaryEntry: {
            /** @description `module_id` 사전: 이 모듈의 카테고리. 카테고리가 정해지지 않은 모듈은 `null`이다. */
            category?: string | null;
            /** @description 저장된 코드값. 사전의 `key_type`에 따라 정수 또는 문자열이다. */
            code: number | string;
            /** @description `module_id` 사전: 이 모듈을 내는 장비 유형 코드들 (`device_type` 사전). */
            device_types?: number[];
            /** @description 화면용 이름. 없으면 화면은 `label`을 쓴다. v0는 언어 하나다 (README §5 O5). */
            display_name?: string | null;
            /** @description 기계용 이름. 화면에 쓸 수 있지만 사람용 문장은 아니다 (`XTG`, `traffic_allow`, `high`). */
            label: string;
            /** @description 화면 정렬 순서(작을수록 앞). 없으면 `code` 순서다 (docs/ui/search.md §4.2 G6). */
            sort_order?: number | null;
            /** @description `module_id` 사전: 원천(log-schema.json)의 원래 모듈 키(logId). 숫자가 아닌 키도 있다. */
            source_key?: string | null;
        };
        /**
         * 사전 코드의 타입
         * @description `int64`면 `code`가 정수, `string`이면 문자열이다. 한 사전 안에서 섞지 않는다.
         *     `schema/dictionaries/*.json`의 `key_type`과 같은 값 공간이다.
         *
         * @enum {string}
         */
        DictionaryKeyType: "int64" | "string";
        /** 사전 목록 응답 */
        DictionaryListResponse: {
            dictionaries: components["schemas"]["DictionarySummary"][];
        };
        /**
         * 사전 이름
         * @description 사전 이름. 대개 그 사전을 쓰는 공통 모델 필드 이름과 같다(`device_type`, `module_id`,
         *     `severity`, `proto`). 유효한 이름 집합은 스키마 콘텐츠(A 흐름)가 소유한다.
         *
         */
        DictionaryName: string;
        /** 사전 요약 */
        DictionarySummary: {
            description?: string | null;
            entry_count: number;
            key_type: components["schemas"]["DictionaryKeyType"];
            name: components["schemas"]["DictionaryName"];
            /** @description 사전 버전. 콘텐츠가 바뀔 때마다 커진다. `schema/dictionaries/*.json`의 `version`이다. */
            version: number;
        };
        /**
         * 저장·조회 엔진 이름
         * @description 등록된 `QueryEngine` 구현의 이름 (spec/interfaces/query-engine.md).
         *     PoC의 두 엔진은 `clickhouse`와 `lucene`이다. 열거로 닫지 않은 이유: 엔진 추가가
         *     같은 메이저 버전의 **추가**여야 하기 때문이다 (ADR-0008).
         *
         *     v0에는 엔진 목록 조회 엔드포인트가 없다. 콘솔(J)은 두 이름을 안다고 가정한다.
         *     (미결정 — spec/openapi/README.md §미결정 O1)
         *
         * @example clickhouse
         * @example lucene
         */
        EngineName: string;
        /**
         * 실행 정보 공통 축
         * @description 저장소 비교의 근거가 되는 값이다. 숫자가 `null`이면 **엔진이 그 값을 모른다**는
         *     뜻이고 0이 아니다.
         *
         *     **이 스키마는 일부러 열려 있다(`additionalProperties`를 막지 않는다).**
         *     `allOf`로 조합하는 쪽(`StatsMeta`)에서 닫으면, 이 가지가 자기 `properties`만
         *     알기 때문에 바깥에서 더한 속성을 "모르는 속성"으로 거절한다. 닫는 일은
         *     조합이 끝난 잎 스키마(`SearchMeta`, `StatsMeta`)가 맡는다.
         *
         */
        ExecutionMetaBase: {
            /** @description 실제로 실행한 엔진. */
            engine: components["schemas"]["EngineName"];
            /**
             * @description 요청에 `engine`이 없어서 서버가 골랐으면 `true`.
             * @default false
             */
            engine_default_used?: boolean;
            /** @description 실제로 적용된 행 수 상한. 요청값보다 작을 수 있다. */
            limit_applied?: number | null;
            request_id?: string;
            /** @description 이 응답에 담긴 행 수. */
            returned_rows: number;
            /** @description 엔진이 훑은 행 수. 알 수 없으면 `null`. */
            scanned_rows?: number | null;
            /** @description 저장소 프로세스 **안에서** 잰 실행 시간(ms). server ↔ 저장소 사이의 네트워크·직렬화를 뺀 값이다.
             *     `took_ms`는 server에서 본 엔진 호출 시간이라 그 왕복이 들어 있다. 비교 리포트(I1)가
             *     "네트워크 포함"(`took_ms`)과 "네트워크 제외"(이 값)를 고를 수 있게 둘을 나눈다
             *     (remote-query.yaml "측정값"). 엔진이 알 수 없으면 `null`이거나 생략한다. 0이 아니다.
             *      */
            store_took_ms?: number | null;
            /** @description 서버가 측정한 실행 시간(ms). 네트워크·렌더링 시간은 들어가지 않는다. */
            took_ms: number;
            /** @description 실행 계층의 상한에 걸려 결과가 잘렸으면 `true`. */
            truncated: boolean;
            /** @description 거절은 아니지만 알려야 하는 사항 (예: 근사 집계를 썼다). */
            warnings?: string[];
        };
        /** 필드 하나의 설명 */
        FieldDescriptor: {
            /**
             * @description 집계의 차원·지표로 쓸 수 있는가.
             * @default true
             */
            aggregatable?: boolean;
            /** @description 같은 필드를 가리키는 장비 고유 이름들 (A1 별칭 표). 검색 조건에 그대로 쓸 수 있다. */
            aliases?: string[];
            /** @description `tier`가 `category`일 때의 카테고리 이름. */
            category?: string | null;
            description?: string | null;
            /** @description Journal 레코드의 `field_id`. 장비 고유 필드에는 없을 수 있다. */
            field_id?: number | null;
            /** @description 코드값 → 라벨 사전의 이름. 없으면 `null` (docs/architecture.md §5.1 Dictionary). */
            label_dictionary?: string | null;
            name: components["schemas"]["FieldName"];
            /**
             * @description 조건으로 쓸 수 있는가. `false`면 결과 표시 전용이다.
             * @default true
             */
            searchable?: boolean;
            /**
             * @description 공통 모델 3계층 (docs/architecture.md §4.2).
             * @enum {string}
             */
            tier: "common" | "category" | "device";
            type: components["schemas"]["FieldType"];
        };
        /** 필드 목록 응답 */
        FieldListResponse: {
            fields: components["schemas"]["FieldDescriptor"][];
            page: components["schemas"]["PageInfo"];
            /** @description 이 목록을 만든 콘텐츠(스키마 레지스트리) 버전. Journal 레코드의 `schema_version`과 같은 값 공간이다. */
            schema_version?: number | null;
        };
        /**
         * 필드 이름
         * @description 공통 모델 필드 이름 (A 흐름, schema/model). 유효한 이름 집합은 스키마 레지스트리가
         *     소유한다. 여기서는 문자 규칙만 정한다 (spec/ir/common.schema.json과 같은 규칙).
         *
         */
        FieldName: string;
        /**
         * 표준 필드 타입
         * @description A1이 확정하는 표준 타입 집합. 열거값 추가는 같은 메이저 버전에서 허용한다.
         *     Journal의 값 타입과의 대응은 spec/journal/README.md §2에 있다.
         *
         * @enum {string}
         */
        FieldType: "string" | "int32" | "int64" | "double" | "bool" | "ip" | "country" | "timestamp" | "string[]" | "int64[]";
        /**
         * 로그 한 건
         * @description 필드는 이름 → 값 맵이다. 카테고리마다 필드가 다르므로 고정 속성으로 두지 않는다
         *     (docs/architecture.md §4.2 3계층). 값은 스칼라, 배열, 또는 `null`이다.
         *
         *     `fields`에는 질의의 `time_range.field`가 **항상** 포함된다(투영에서 빠뜨려도
         *     엔진이 넣는다). 화면의 시간순 표시와 커서 페이징이 이 값을 쓴다.
         *
         */
        LogRow: {
            fields: {
                [key: string]: unknown;
            };
            /** @description 원본 바이트를 문자열로 옮긴 값. 저장소가 원본을 보관하지 않으면 `null`이다.
             *     원본의 보관 위치는 Journal과 아카이브다 (docs/architecture.md §4.2).
             *      */
            raw?: string | null;
        };
        /** 페이지 정보 */
        PageInfo: {
            has_more: boolean;
            /** @description 다음 페이지 커서. 더 없으면 `null`이다. */
            next_cursor?: components["schemas"]["Cursor"] | null;
        };
        /**
         * 프리셋을 고른 단계
         * @description `/api/v1/logs/presets`의 고르는 규칙에서 항목이 어느 단계의 프리셋에서 왔는지.
         *     좁은 순서로 `module_id` → `category` → `device_type` → `common`이다.
         *
         * @enum {string}
         */
        PresetLevel: "module_id" | "category" | "device_type" | "common";
        /**
         * 프리셋을 고를 때 쓴 범위
         * @description 서버가 **실제로 쓴** 범위다. 요청에 `module_id`만 있었으면 `category`는 서버가 채운 값이다.
         *     쓰지 않은 축은 `null`이다.
         *
         */
        PresetScope: {
            category: string | null;
            device_type: number | null;
            module_id: number | null;
        };
        /**
         * 오류 (RFC 9457)
         * @description `application/problem+json` 본문. RFC 9457은 확장 멤버를 허용하므로
         *     `additionalProperties`를 막지 않는다. 다만 `request_id`와 `errors`는 여기서 이름을 고정한다.
         *
         * @example {
         *       "type": "urn:problem:data.query.dsl-parse-error",
         *       "title": "검색 DSL을 해석할 수 없다",
         *       "status": 400,
         *       "detail": "AND 뒤에 조건이 없다",
         *       "request_id": "01JD8X2Q3V4W5Y6Z7A8B9C0D1E",
         *       "errors": [
         *         {
         *           "column": 23,
         *           "reason": "조건이 와야 한다",
         *           "snippet": "action = deny AND"
         *         }
         *       ]
         *     }
         */
        Problem: {
            /** @description 이 요청에 한정된 설명. 내부 구조나 스택트레이스를 담지 않는다. */
            detail?: string;
            /** @description 위치가 있는 세부 오류. DSL 파싱 오류가 여기에 열 번호를 담는다. */
            errors?: components["schemas"]["ProblemItem"][];
            /** Format: uri-reference */
            instance?: string;
            /** @description 응답 헤더 `X-Request-Id`와 같은 값. */
            request_id?: string;
            status: number;
            /** @description 사람이 읽는 짧은 요약. 같은 `type`이면 같은 문장을 쓴다. */
            title: string;
            /**
             * Format: uri
             * @description 문제 유형 URN. 등록부는 info.description §1에 있다.
             * @default about:blank
             * @example urn:problem:data.query.time-range-required
             */
            type: string;
        };
        /** 세부 오류 한 건 */
        ProblemItem: {
            /** @description DSL 문자열의 열 번호. 1부터 센다. H1의 파싱 오류가 이 값을 채운다. */
            column?: number;
            /** @description 문제가 된 필드 이름. */
            field?: string;
            /** @description DSL 문자열의 줄 번호. 1부터 센다. */
            line?: number;
            /**
             * @description 요청 본문 안의 위치 (RFC 6901 JSON Pointer).
             * @example /ir/filter/nodes/1/value
             */
            pointer?: string;
            /** @description 사람이 읽는 이유. */
            reason: string;
            /** @description 문제가 된 부분의 짧은 발췌. */
            snippet?: string;
        };
        /**
         * 검색 질의 IR
         * @description `spec/ir/query.schema.json` (JSON Schema 2020-12)으로 검증한다.
         *     **이 OpenAPI 스키마는 모양을 정하지 않는다.** 서버가 그 JSON Schema로 검증하고,
         *     어기면 `urn:problem:common.bad-request`로 거절한다.
         *
         */
        QueryIr: Record<string, unknown>;
        /**
         * 검색 실행 정보
         * @description `ExecutionMetaBase`를 그대로 쓴다. 더하는 속성은 없고, 여기서 닫는다.
         *
         */
        SearchMeta: components["schemas"]["ExecutionMetaBase"];
        /**
         * 범위별 검색 프리셋
         * @description 범위 하나에 대해 **이미 골라진** 프리셋이다. 화면은 단계를 다시 합치지 않고 그대로 쓴다.
         *     필드 이름은 모두 `/api/v1/logs/fields`의 `name`이다.
         *
         */
        SearchPreset: {
            /** @description 결과 표의 기본 컬럼. **순서가 곧 표시 순서**다. */
            default_columns: components["schemas"]["FieldName"][];
            /** @description 히스토그램 쌓기 분할의 기본 필드. `null`이면 분할하지 않는다. */
            histogram_split: components["schemas"]["FieldName"] | null;
            /** @description 필드 패널 "자주 쓰는" 그룹의 **스키마 기본값**. 사용자 사용 이력은 여기에 섞지 않는다
             *     (단계 2, docs/ui/search.md §4.2 G5). 순서가 곧 표시 순서다.
             *      */
            popular_fields: components["schemas"]["FieldName"][];
            /** @description 프리셋을 만든 콘텐츠(스키마 레지스트리) 버전. `FieldListResponse.schema_version`과 같은 값 공간이다. */
            schema_version?: number | null;
            scope: components["schemas"]["PresetScope"];
            /** @description 항목마다 어느 단계의 프리셋에서 왔는지. 화면 표시와 콘텐츠 디버깅용이다. */
            sources: {
                default_columns: components["schemas"]["PresetLevel"];
                histogram_split: components["schemas"]["PresetLevel"];
                popular_fields: components["schemas"]["PresetLevel"];
            };
        };
        /**
         * 검색 요청
         * @description 두 형식 중 **하나**다. 둘을 섞어 보내면 거절한다.
         *
         *     | 형식 | 언제 |
         *     |---|---|
         *     | `SearchRequestIr` | 콘솔의 예제 질의, bench, 저장된 질의처럼 IR이 이미 있을 때 |
         *     | `SearchRequestDsl` | 사용자가 검색창에 입력했을 때. 서버가 DSL을 IR로 바꾼다 |
         *
         */
        SearchRequest: components["schemas"]["SearchRequestIr"] | components["schemas"]["SearchRequestDsl"];
        /**
         * 검색 요청 — DSL 문자열
         * @description `dsl`은 **필터 조건만** 담는다. 시간 범위·정렬·페이징은 바깥 필드로 보낸다.
         *     DSL 문법은 H1이 정한다 (F4 범위 밖). 파싱 오류는
         *     `urn:problem:data.query.dsl-parse-error`로 돌려주고 `errors[].column`에 열 번호를 담는다.
         *
         */
        SearchRequestDsl: {
            cursor?: components["schemas"]["Cursor"];
            /** @description 필터 DSL. 빈 문자열은 "조건 없음"이다. */
            dsl: string;
            engine?: components["schemas"]["EngineName"];
            /** @description 돌려받을 필드 (투영). 생략하면 엔진의 기본 집합. */
            fields?: components["schemas"]["FieldName"][];
            /** @default 100 */
            limit?: number;
            /** @description 생략하면 `event_time` 내림차순 (최신순). */
            sort?: components["schemas"]["SortKey"][];
            time_range: components["schemas"]["TimeRange"];
        };
        /**
         * 검색 요청 — IR 직접 전달
         * @description 시간 범위·정렬·페이징·투영은 모두 IR 안에 있다.
         */
        SearchRequestIr: {
            /** @description 생략하면 서버가 기본 엔진을 고른다. */
            engine?: components["schemas"]["EngineName"];
            ir: components["schemas"]["QueryIr"];
        };
        /** 검색 응답 */
        SearchResponse: {
            meta: components["schemas"]["SearchMeta"];
            page: components["schemas"]["PageInfo"];
            rows: components["schemas"]["LogRow"][];
        };
        /** 정렬 키 */
        SortKey: {
            field: components["schemas"]["FieldName"];
            /**
             * @default desc
             * @enum {string}
             */
            order?: "asc" | "desc";
        };
        /** 집계 결과 컬럼 */
        StatsColumn: {
            /**
             * @description 이 지표가 근사값이면 `true` (예: `distinct_count`).
             * @default false
             */
            approximate?: boolean;
            name: string;
            /** @enum {string} */
            role: "bucket" | "dimension" | "metric";
            /** @description 값의 타입. 알 수 없으면 생략한다. */
            type?: components["schemas"]["FieldType"];
        };
        /**
         * 통계 실행 정보
         * @description `ExecutionMetaBase`에 롤업 사용 여부를 더한 것이다.
         *
         *     `SearchMeta`가 아니라 `ExecutionMetaBase`를 참조한다. `SearchMeta`는 닫힌
         *     스키마라 `allOf`로 참조하면 `from_rollup`을 거절한다 — JSON Schema에서
         *     `allOf`의 각 가지는 독립적으로 평가되고, 하위 스키마 안의 닫힘은 부모의
         *     형제 가지가 더한 속성을 보지 못한다.
         *
         */
        StatsMeta: components["schemas"]["ExecutionMetaBase"] & {
            /** @description 롤업(Materialized View)에서 답했으면 `true`, 원본 테이블을 훑었으면 `false`.
             *     알 수 없으면 `null` (Lucene처럼 롤업 개념이 없는 엔진).
             *      */
            from_rollup?: boolean | null;
            /**
             * @description 쓴 롤업의 단위 (`1m`, `1h`, `1d`). 롤업을 안 썼으면 `null`.
             * @example 1h
             */
            rollup_interval?: string | null;
        };
        /**
         * 통계 요청
         * @description 두 형식 중 **하나**다. 검색 요청과 같은 규칙이다.
         */
        StatsRequest: components["schemas"]["StatsRequestIr"] | components["schemas"]["StatsRequestDsl"];
        /**
         * 통계 요청 — 필터는 DSL, 집계는 IR
         * @description 화면의 통계 설정(기간·조건·기준 필드·집계 종류)이 그대로 들어간다.
         *     조건은 검색과 같은 DSL이고, 집계는 선택 위젯이므로 IR 노드로 보낸다.
         *
         */
        StatsRequestDsl: {
            aggregation: components["schemas"]["AggregationSpec"];
            /** @description 필터 DSL. 생략하면 조건 없음. */
            dsl?: string;
            engine?: components["schemas"]["EngineName"];
            time_range: components["schemas"]["TimeRange"];
        };
        /** 통계 요청 — IR 직접 전달 */
        StatsRequestIr: {
            engine?: components["schemas"]["EngineName"];
            ir: components["schemas"]["AggregationIr"];
        };
        /** 통계 응답 */
        StatsResponse: {
            meta: components["schemas"]["StatsMeta"];
            result: components["schemas"]["StatsResult"];
        };
        /**
         * 집계 결과 표
         * @description 집계 종류와 무관하게 표 하나다. 컬럼 이름 규칙은 `spec/ir/README.md` §5가 정한다.
         *
         *     - 차원 컬럼 이름 = 필드 이름
         *     - 시계열 버킷 컬럼 이름 = `bucket_start` (RFC 3339 UTC)
         *     - 지표 컬럼 이름 = `metric.alias` 또는 기본 이름(`count`, `sum_bytes`, `distinct_src_ip`)
         *
         *     **비어 있는 시계열 버킷은 행으로 오지 않는다.** 0으로 채우는 일은 화면이 한다.
         *
         */
        StatsResult: {
            columns: components["schemas"]["StatsColumn"][];
            /** @description 행마다 `columns`와 같은 길이의 값 배열. 값은 스칼라 또는 `null`. */
            rows: unknown[][];
        };
        /**
         * 시간 범위
         * @description 반열린 구간 `[from, to)`. **생략할 수 없다** (docs/architecture.md §5.2).
         *     spec/ir/common.schema.json의 `TimeRange`와 같은 모양이다.
         *     v0는 절대 시각만 받는다. 상대 시각은 클라이언트가 풀어서 보낸다.
         *
         */
        TimeRange: {
            /**
             * @default event_time
             * @enum {string}
             */
            field?: "event_time" | "recv_time";
            from: components["schemas"]["Timestamp"];
            to: components["schemas"]["Timestamp"];
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
    };
    responses: {
        /** @description 요청이 명세와 맞지 않다 */
        BadRequest: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 권한이 없다 */
        Forbidden: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 서버 오류 */
        InternalError: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 리소스가 없다 */
        NotFound: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description `If-None-Match`가 현재 `ETag`와 같다. 본문이 없다 */
        NotModified: {
            headers: {
                ETag: components["headers"]["ETag"];
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content?: never;
        };
        /** @description 요청 본문이 크기 상한을 넘었다 (§7). 같은 요청을 다시 보내지 않는다 */
        PayloadTooLarge: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 하위 구성요소를 쓸 수 없다 */
        ServiceUnavailable: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 클라이언트별 상한 초과 */
        TooManyRequests: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 인증이 없거나 유효하지 않다 */
        Unauthorized: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 모양은 맞지만 실행할 수 없다 (상한 초과, 미지원 기능) */
        UnprocessableEntity: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
    };
    parameters: {
        Cursor: components["schemas"]["Cursor"];
        /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
        IfNoneMatch: string;
        Limit: number;
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
    };
    requestBodies: never;
    headers: {
        /** @description 응답 본문의 버전을 나타내는 불투명 값 (RFC 9110 §8.8.3). 클라이언트는 해석하지 않고
         *     `If-None-Match`로 돌려보낸다.
         *      */
        ETag: string;
        /** @description 요청 추적 ID. 요청에 있으면 그대로, 없으면 서버가 만들어 돌려준다. */
        XRequestId: string;
    };
    pathItems: never;
}
export type $defs = Record<string, never>;
export interface operations {
    listDictionaries: {
        parameters: {
            query?: never;
            header?: {
                /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
                "If-None-Match"?: components["parameters"]["IfNoneMatch"];
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 사전 목록 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DictionaryListResponse"];
                };
            };
            304: components["responses"]["NotModified"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    getDictionary: {
        parameters: {
            query?: never;
            header?: {
                /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
                "If-None-Match"?: components["parameters"]["IfNoneMatch"];
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                /** @description 사전 이름. `FieldDescriptor.label_dictionary`의 값이다. */
                name: components["schemas"]["DictionaryName"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 사전 항목 전체 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Dictionary"];
                };
            };
            304: components["responses"]["NotModified"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    listLogFields: {
        parameters: {
            query?: {
                /** @description 카테고리로 좁힌다 (traffic, threat, ddos, auth_vpn, file_malware, system, metrics, event). */
                category?: string;
                cursor?: components["parameters"]["Cursor"];
                /** @description 장비 종류 코드로 좁힌다. 값 사전은 A 흐름이 소유한다. */
                device_type?: number;
                limit?: components["parameters"]["Limit"];
                /** @description 로그 종류(모듈) 코드로 좁힌다. */
                module_id?: number;
                /** @description 이름·별칭 접두어로 좁힌다. */
                q?: string;
                /** @description 공통 모델 3계층 중 하나로 좁힌다 (docs/architecture.md §4.2). */
                tier?: "common" | "category" | "device";
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 필드 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["FieldListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    getSearchPreset: {
        parameters: {
            query?: {
                /** @description 카테고리 이름 (`/api/v1/logs/fields`의 `category`와 같은 값 공간). */
                category?: string;
                /** @description 장비 유형 코드 (`device_type` 사전). */
                device_type?: number;
                /** @description 로그 종류(모듈) 코드 (`module_id` 사전). */
                module_id?: number;
            };
            header?: {
                /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
                "If-None-Match"?: components["parameters"]["IfNoneMatch"];
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 고른 프리셋 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SearchPreset"];
                };
            };
            304: components["responses"]["NotModified"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    searchLogs: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["SearchRequest"];
            };
        };
        responses: {
            /** @description 검색 결과 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SearchResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            429: components["responses"]["TooManyRequests"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    compareEngines: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CompareRequest"];
            };
        };
        responses: {
            /** @description 엔진별 실행 결과와 일치 여부 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CompareResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
        };
    };
    queryStats: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["StatsRequest"];
            };
        };
        responses: {
            /** @description 집계 결과 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["StatsResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            429: components["responses"]["TooManyRequests"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
