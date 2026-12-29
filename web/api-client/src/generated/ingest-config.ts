/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/ingest-config.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/ingest/config/revision": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * server 리비전과 ingest마다 적용한 리비전·실패 이유 (IC-R15)
         * @description 화면(System › Ingestion › Status)의 "설정 리비전" 칸이 쓴다. ingest마다의 값은 적용 보고(`POST /internal/config/applied`)와
         *     ingest 지표(`ProcessMetrics.config`) 중 **늦은 것**이다. 한 번도 보고·지표가 없는 ingest는 `state: unknown`이다.
         *
         */
        get: operations["getConfigRevision"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/config/applied": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * ingest가 스냅샷 적용 결과를 보고한다 (server가 연다)
         * @description 적용을 **시도할 때마다** 한 번 보낸다(성공·실패 모두). 기동 직후(로컬 스냅샷·씨앗으로 시작했을 때)에도 보낸다.
         *     server는 ingest마다 마지막 보고 하나만 메모리에 둔다(PostgreSQL에 쓰지 않는다). 보고가 유실돼도 ingest 지표
         *     (`ProcessMetrics.config`)로 메운다.
         *
         *     **멱등이다.** 같은 보고를 여러 번 보내도 결과가 같다. server에 닿지 못하면 ingest는 다음 long-poll 때 다시 보낸다.
         *
         */
        post: operations["reportConfigApplied"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/config/snapshot": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * ingest가 설정 스냅샷을 가져간다 (long-poll, server가 연다)
         * @description | 경우 | 응답 |
         *     |---|---|
         *     | `since`를 생략했다(기동 복원) | 최신 스냅샷 `200` |
         *     | server 리비전 > `since` | 바로 최신 스냅샷 `200`(중간 리비전은 건너뛴다 — 스냅샷은 늘 전체다) |
         *     | server 리비전 ≤ `since`, `wait` > 0 | 새 리비전이 생기면 그때 `200`, `wait`초 안에 없으면 `304`(본문 없음) |
         *     | server 리비전 ≤ `since`, `wait` = 0 | 바로 `304` |
         *     | `since`가 server 리비전보다 크다(server DB를 되돌렸다) | 최신 스냅샷 `200`과 `X-Config-Revision-Reset: true`. ingest는 이 응답만은 작은 리비전이어도 받는다 |
         *     | PostgreSQL을 읽을 수 없다 | `503`. ingest는 지금 판으로 계속 받고 1~30초 지수 백오프로 다시 묻는다 |
         *
         *     **스냅샷은 늘 전체다.** 차이(delta)를 주지 않는다 — 놓친 리비전을 메울 필요가 없고 로컬 저장·검증이 단순하다.
         *     server는 리비전마다 만든 본문을 캐시해 long-poll 여럿이 같은 바이트를 받게 한다.
         *
         *     **ingest 고르기:** `instance`를 보내면 그 ingest가 열 리스너(`target_instance`가 `null`이거나 같은 것)만 담는다.
         *     server는 `process`·`instance`와 마지막 요청 시각을 기억해 `GET /api/v1/ingest/config/revision`의 "보고 없는 ingest"를 가린다.
         *
         */
        get: operations["getConfigSnapshot"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/quarantine": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * server가 ingest의 격리 원본을 읽는다 (ingest가 연다)
         * @description 후보 하나의 격리 원본(§4.10)을 **수신 시각 내림차순**으로 돌려준다. 화면이 직접 부르지 않는다 —
         *     server가 권한(`view`, S28)을 검사한 뒤(`GET /api/v1/ingest/candidates/{candidateId}/quarantine`, 조회 감사는 MVP 다음 — AC-D4) ingest마다
         *     부르고 합친다.
         *
         *     | 규칙 | 내용 |
         *     |---|---|
         *     | 원본 | **적대적 입력**이다. UTF-8이 아닌 바이트는 U+FFFD로 바꾸고 8,192자에서 자른다(`raw_truncated`). 디스크의 원본은 바꾸지 않는다 |
         *     | 범위 | 이 ingest의 격리 디렉터리만. 후보 ID는 결정적이라(ops-metrics.yaml `CandidateCounter.candidate_id`) 디렉터리 이름으로 쓴다 — 경로에 넣기 전에 패턴을 다시 검사한다(경로 조작 방지) |
         *     | 없음 | 그 후보의 격리분이 없으면 `200`에 빈 `entries` |
         *     | 재처리 상태 | 응답의 `reprocess`가 그 후보의 재처리 진행이다 |
         *
         */
        get: operations["readQuarantine"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/quarantine/reprocess": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * server가 ingest에 격리분 재처리를 시킨다 (ingest가 연다, IC-R18)
         * @description ingest는 그 후보의 격리 원본을 **지금 활성 표**로 다시 파싱해 Journal에 쓴다. 수신 시각(`recv_time`)은 격리할 때 적은 값을
         *     그대로 쓰고, 장비는 격리할 때 식별한 `device_id`다. 다 쓰면 그 후보의 격리 파일을 지운다.
         *
         *     | 경우 | 응답 |
         *     |---|---|
         *     | 시작했다 | `202`와 `ReprocessState`(`state: running`) |
         *     | 이 ingest가 적용한 리비전 < `min_revision` | `409 data.ingest.reprocess-not-ready` — 새 로그 유형이 아직 이 ingest에 없다. server는 적용을 기다렸다가 다시 시킨다 |
         *     | 그 후보의 재처리가 이미 돌고 있다 | `409 data.ingest.reprocess-busy` |
         *     | 격리분이 없다 | `202`와 `state: done`, `lines_total: 0` |
         *
         *     재처리는 수신 경로와 같은 배치·역압 규칙을 따른다(Journal이 받을 수 없으면 기다린다). 쓰기 속도는 수신을 굶기지 않게
         *     설정 `data.ingest.quarantine.reprocess_eps`(기본 5,000)로 묶는다. 다시 읽어도 맞는 모듈이 없는 줄의 처리는
         *     S5 PR "결정 필요"에 있다 — 정해질 때까지 그런 줄은 **격리에 남긴다**(지우지 않는다).
         *
         */
        post: operations["startQuarantineReprocess"];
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
        /** 적용 보고 */
        ConfigApplyReport: {
            /** @description 보고 시점에 활성인 리비전. 성공이면 `attempted_revision`과 같다. */
            applied_revision: components["schemas"]["Revision"];
            attempted_revision: components["schemas"]["Revision"];
            /** @description ingest 빌드 내장 콘텐츠의 `schema_version`. */
            content_schema_version?: number;
            instance?: string;
            /** @description 적용은 됐지만 열지 못한 리스너(스냅샷 실패가 아니다). */
            listener_errors?: {
                error: string;
                listener_id: string;
            }[];
            /** @description 사람이 읽는 이유 목록(D3 `mapcompile.Error`의 위치·이유). 원본 로그·토큰 해시를 담지 않는다. */
            problems?: {
                reason: string;
                where?: string;
            }[];
            process: components["schemas"]["ProcessName"];
            /**
             * @description 실패 분류(값 추가는 같은 메이저 버전에서 허용, 모르는 값은 "실패"로만 다룬다):
             *     `digest_mismatch` / `snapshot_too_large` / `invalid_snapshot`(모양·상한) / `compile_failed`(로그 유형 컴파일) /
             *     `content_mismatch`(콘텐츠 판이 맞지 않아 컴파일 불가) / `internal`
             *
             * @example digest_mismatch
             * @example snapshot_too_large
             * @example invalid_snapshot
             * @example compile_failed
             * @example content_mismatch
             * @example internal
             */
            reason?: string | null;
            reported_at: components["schemas"]["Timestamp"];
            /**
             * @description `applied` 적용했다 / `failed` 적용하지 못해 앞 판을 유지한다
             * @enum {string}
             */
            result: "applied" | "failed";
            /**
             * @description ops-metrics.yaml `ConfigApplyState.source`와 같다.
             * @enum {string}
             */
            source: "server" | "local" | "seed" | "none";
        };
        /** 리비전 상태 (화면) */
        ConfigRevisionStatus: {
            content_schema_version: number;
            ingests: components["schemas"]["IngestConfigState"][];
            server_revision: components["schemas"]["Revision"];
            /** @description server 리비전을 만든 시각. */
            updated_at?: components["schemas"]["Timestamp"] | null;
        };
        /**
         * 수신 설정 스냅샷
         * @description 어떤 리비전의 수신 설정 **전체**(§4.5 "스냅샷 내용"). 콘텐츠 팩(빌드 내장 `schema/`)은 **담지 않는다** — ingest에 이미 있는
         *     바닥이고, `content_schema_version`으로 같은 판인지만 맞춘다.
         *
         *     ingest는 이 객체를 통째로 검증·컴파일한 뒤 배치 경계에서 한 번에 바꾼다(IC-R13). 하나라도 실패하면 아무것도 바꾸지 않고
         *     앞 판을 유지한다(IC-N9). 단, 리스너 하나가 열리지 않는 것(포트 사용 중·권한)은 스냅샷 실패가 아니다 — 그 리스너만
         *     `error`이고 나머지는 적용한다.
         *
         */
        ConfigSnapshot: {
            /** @description server가 아는 콘텐츠 팩의 `schema_version`(바닥). ingest의 빌드 내장 값과 다르면 ingest는 그대로 적용하되 지표·보고에
             *     경고를 남긴다(server와 ingest의 빌드가 다르다).
             *      */
            content_schema_version: number;
            /** @description 이 리비전을 만든 시각. */
            created_at: components["schemas"]["Timestamp"];
            /** @description **사용자 정의** 장비 유형(코드 1000+, 폐기된 것 포함 — 지난 코드를 아는 데 쓴다). 내장 유형은 콘텐츠 팩에 있다.
             *     D3 남은 문제 5(컴파일러가 사용자 장비 유형을 모른다)를 메운다.
             *      */
            device_types: components["schemas"]["SnapshotDeviceType"][];
            /** @description 삭제되지 않은 장비 전부(모든 테넌트). 삭제된 장비는 담지 않는다 — 그 키는 식별 표에서 빠진다. */
            devices: components["schemas"]["SnapshotDevice"][];
            /** @description 무결성 값(info.description "무결성"). RFC 8785 정규화 + SHA-256. */
            digest: components["schemas"]["Sha256Hex"];
            listeners: components["schemas"]["SnapshotListener"][];
            /** @description 사용자 등록 로그 유형의 **활성판**(log-onboarding.yaml activation). 콘텐츠 팩 로그 유형은 담지 않는다. */
            log_types: components["schemas"]["LogTypeBundle"][];
            revision: components["schemas"]["Revision"];
        };
        /**
         * ingest 하나의 설정 동기 상태
         * @description | 값 | 뜻 |
         *     |---|---|
         *     | `in_sync` | 적용 리비전 = server 리비전 |
         *     | `applying` | server 리비전이 더 크고 마지막 시도가 실패가 아니다(반영 중, 목표 5초 IC-N8) |
         *     | `failed` | 마지막 시도가 실패해 앞 리비전으로 돌고 있다(IC-N9). `applied.last_error`에 이유 |
         *     | `unknown` | 그 ingest의 보고·지표를 받지 못했다 |
         *
         * @enum {string}
         */
        ConfigSyncState: "in_sync" | "applying" | "failed" | "unknown";
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /**
         * Format: int64
         * @description 장비 번호. server가 발급하고 다시 쓰지 않는다. 레코드의 `device_id`(uint64, spec/journal/record.proto)와 같은 값이다.
         *     0은 "미등록"이라 쓰지 않는다. JSON 숫자의 정밀도(브라우저)를 위해 2^53 − 1을 넘지 않는다.
         *
         */
        DeviceId: number;
        /** @description 토큰 번호(불투명). 원문이 아니다. */
        DeviceTokenId: string;
        /** @description 장비 유형 코드(레코드 `device_type` uint32). 내장 1~999, 사용자 정의 1000 이상. 0은 미지정이라 쓰지 않는다. */
        DeviceTypeCode: number;
        /**
         * @description 장비 식별 방법(§4.2 규칙 1).
         *
         *     | 값 | 뜻 |
         *     |---|---|
         *     | `ip` | 출발지 IP(HTTP는 토큰)만. 기본값 |
         *     | `hostname_first` | syslog 호스트 이름이 `hostnames`에 있고 출발지가 `allowed_sources` 안이면 이 장비, 아니면 출발지 IP로 |
         *     | `header_id_first` | 로그 헤더의 장비 ID가 `header_ids`에 있고 출발지가 `allowed_sources` 안이면 이 장비, 아니면 출발지 IP로 |
         *
         * @enum {string}
         */
        IdentMode: "ip" | "hostname_first" | "header_id_first";
        /** ingest 하나의 설정 적용 상태 */
        IngestConfigState: {
            /**
             * Format: int64
             * @description 그 ingest가 지금 쓰는 리비전. 모르면 `null`.
             */
            applied_revision: number | null;
            instance?: string;
            /** Format: int64 */
            last_attempted_revision?: number | null;
            /** @description 마지막 실패의 `reason`과 첫 `problems[]` 몇 개를 합친 한 줄. 성공이면 `null`. */
            last_error?: string | null;
            /** @description 그 ingest가 마지막으로 스냅샷을 물은 시각. long-poll이 끊긴 ingest를 가린다. */
            last_poll_at?: components["schemas"]["Timestamp"] | null;
            /** @description 마지막 적용 보고 또는 지표를 받은 시각. 없으면 `null`. */
            last_report_at: components["schemas"]["Timestamp"] | null;
            process: components["schemas"]["ProcessName"];
            /** @enum {string|null} */
            source?: "server" | "local" | "seed" | "none" | null;
            state: components["schemas"]["ConfigSyncState"];
        };
        /** @description IP 주소 하나. IPv4 점 표기 또는 IPv6(RFC 4291 표기). server는 저장 전에 정규화한다(IPv4-mapped IPv6 → IPv4,
         *     IPv6는 RFC 5952 소문자 축약). 존 ID(`%eth0`)는 받지 않는다.
         *      */
        IpAddress: string;
        /** @description IP 주소 하나 또는 CIDR(`10.0.0.0/24`, `2001:db8::/32`). 호스트 비트가 서 있으면 server가 네트워크 주소로 맞춘다. */
        IpOrCidr: string;
        /**
         * 수신 프로토콜
         * @description docs/architecture.md §4.1의 수신 방식.
         *     `udp`·`tcp`·`tls`는 Syslog, `http`는 OCSF JSON/NDJSON 수집 API다.
         *
         * @enum {string}
         */
        ListenerProtocol: "udp" | "tcp" | "tls" | "http";
        ListenerRef: {
            port: number;
            /** @enum {string} */
            protocol: "udp" | "tcp" | "tls" | "http";
        };
        /**
         * 로그 유형 하나의 활성판 (D3 `Bundle`의 전송 모양)
         * @description D3 [`mapcompile.Bundle`](../../services/ingest/go/internal/mapcompile/bundle.go)을 그대로 싣는다(IC-D6, J5 D11 해소).
         *     칸은 1:1이고 이름만 snake_case다: `Name`→`name`, `Parser`→`parser`, `LogSchema`→`log_schema`, `Mappings`→`mappings`,
         *     `Dictionaries`→`dictionaries`, `FieldIDs`→`field_ids`, `ModuleIDs`→`module_ids`. 문서들은 `schema/`의 같은 파일과
         *     **같은 JSON 형식**이고(ADR-0011 §9-1), 형식의 원본은 그 파일들과 생성기(`schema/generator`)다. 여기서 다시 적지 않는다
         *     (두 곳에 적으면 어긋난다). 그래서 문서 칸은 `object`로만 둔다.
         *
         *     번호(`module_id`·`field_id`)는 server 대장이 발급해 담는다(ADR-0011 §9-5). ingest는 번호를 만들지 않고 범위·겹침만 본다.
         *     크기 상한은 D3 그대로: 문서 하나 1 MiB, 묶음 합계 4 MiB, 모듈 64개.
         *
         *     **고르기 키(S33, ingest-config.md §4.12)** — 사용자 묶음의 `parser`에만 있는 것:
         *
         *     | 칸 | 뜻 |
         *     |---|---|
         *     | `parser.format_of` | 같은 형식의 **주인** 로그 유형 ID(기본 제공이면 파서 id). 주면 이 정의는 `framing`·`body`·`limits`·`module_id_source`를 **적지 않고** 주인 것을 쓴다(적으면 컴파일 실패). 주인이 그 장비의 유효 목록에 없으면 그 장비가 든 스냅샷이 실패한다 |
         *     | `parser.select.shape.when` | 이 정의가 형식 주인일 때 줄 모양 조건(§4.3.1 규칙). `group`·`order`는 사용자 묶음에서 쓰지 않는다 — 순서는 장비 목록이 정한다 |
         *     | 종류 칸 값 | `log_schema`의 모듈 `logId`(콘텐츠와 같은 뜻). `module_id_source: const:<logId>`면 **받는 쪽**이다(지금 server가 만드는 모양) |
         *
         */
        LogTypeBundle: {
            /** @description 묶음이 더하는 코드값 사전(`schema/dictionaries/<이름>.json` 형식). 없으면 빈 배열. */
            dictionaries?: Record<string, unknown>[];
            /** @description field_id 대장(`schema/model/field-ids.json` 형식). */
            field_ids: Record<string, unknown>;
            /** @description 원천 칸 목록(`schema/log-schema.json` 형식: `{모듈 키: {logId, fields[...]}}`). 모듈 순서가 출력 순서다. */
            log_schema: Record<string, unknown>;
            log_type_id: components["schemas"]["LogTypeRef"];
            /** @description 모듈마다 하나인 매핑(`schema/model/mappings/<모듈>.json` 형식, `ocsf` 블록 포함). */
            mappings: Record<string, unknown>[];
            /** @description module_id 대장(`schema/dictionaries/module-id.json` 형식). */
            module_ids: Record<string, unknown>;
            /** @description 진단용 이름. 권고 `<log_type_id>@v<version>`. 컴파일 오류의 위치 앞에 붙는다. */
            name: string;
            /** @description 파서 정의 하나(`schema/parsers/<id>.json` 형식). */
            parser: Record<string, unknown>;
            /** @description 활성 매핑 버전 번호(log-onboarding.yaml `MappingVersion.version`). */
            version: number;
        };
        /** @description 로그 유형 ID(log-onboarding.yaml `LogTypeId`와 같은 규칙). */
        LogTypeRef: string;
        /**
         * 식별 키와 허용 출발지
         * @description 네 배열 합계가 **장비당 32개**를 넘지 않는다(IC-N3, 넘으면 `422 device.registry.too-many-keys`). 각 배열의 `maxItems`는
         *     합계 상한과 같은 32다 — 합계는 server가 본다.
         *
         */
        MatchKeys: {
            /** @description 호스트 이름·헤더 장비 ID로 맞출 때 **출발지가 이 안이어야** 한다(IC-N5). IP 또는 CIDR. 장비 사이에 겹쳐도 된다
             *     (중계 서버 하나 뒤에 여러 장비).
             *      */
            allowed_sources?: components["schemas"]["IpOrCidr"][];
            /** @description 로그 헤더의 장비 ID(로그 유형의 "장비 ID 칸" 값). 비교는 대소문자 무시. `ident_mode: header_id_first`일 때만 쓴다.
             *      */
            header_ids?: string[];
            /** @description syslog 봉투의 HOSTNAME(RFC 3164·5424). RFC 5424 `1*255PRINTUSASCII`와 같은 글자 규칙. 비교는 대소문자 무시.
             *     `ident_mode: hostname_first`일 때만 식별에 쓴다.
             *      */
            hostnames?: string[];
            /** @description 이 장비가 보내는 출발지 IP. 테넌트 안에서 장비 하나에만 속한다. CIDR은 받지 않는다(한 IP가 장비 하나를 가리켜야 한다). */
            source_ips?: components["schemas"]["IpAddress"][];
        };
        /** 페이지 정보 */
        PageInfo: {
            has_more: boolean;
            /** @description 다음 페이지 커서. 더 없으면 `null`이다. */
            next_cursor?: components["schemas"]["Cursor"] | null;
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
         * 프로세스 이름
         * @description 지표의 원천 프로세스. 배포물 이름이 아니라 **역할 이름**을 쓴다
         *     (`clips-` 접두어를 붙이지 않는다, ADR-0008).
         *     이름 추가는 같은 메이저 버전에서 허용한다.
         *
         * @example ingest
         * @example journal
         * @example store-clickhouse
         * @example store-lucene
         * @example server
         * @example realtime
         * @example forwarder
         */
        ProcessName: string;
        /** @description 후보 ID(ops-metrics.yaml `CandidateCounter.candidate_id`). 결정적 32자 16진수. */
        QuarantineCandidateId: string;
        /** 격리 원본 한 줄 */
        QuarantineEntry: {
            device_id: components["schemas"]["DeviceId"];
            instance?: string;
            /** @description (H13) `listener_id`의 프로토콜·포트. **server가 채운다**(지금 리스너 표에서 찾는다). 리스너가 지워졌거나 모르면 `null`.
             *     화면이 격리 줄을 샘플(log-onboarding.yaml `LogSample`)로 바꿀 때 쓴다: `sender_ip` = `source_ip`(없으면 빈 문자열),
             *     `listener` = 이 칸, `id`는 화면이 붙인다. ingest의 `GET /internal/quarantine`은 이 칸을 내지 않는다.
             *      */
            listener?: components["schemas"]["ListenerRef"] | null;
            listener_id?: string | null;
            /** @description 이 줄을 가진 ingest(server가 합칠 때 채운다). */
            process?: components["schemas"]["ProcessName"];
            /** @description 원본(UTF-8로 바꾼 것, 8,192자에서 자른다). **적대적 입력** — 화면은 글자로만 보인다. */
            raw: string;
            raw_truncated: boolean;
            /** @description ingest가 받은 시각(재처리해도 이 값이 `recv_time`이다). */
            received_at: components["schemas"]["Timestamp"];
            /** @description 자르기 전 원본 크기. */
            size_bytes: number;
            source_ip?: string | null;
        };
        /** 격리 원본 한 쪽 */
        QuarantinePage: {
            candidate_id: components["schemas"]["QuarantineCandidateId"];
            entries: components["schemas"]["QuarantineEntry"][];
            page: components["schemas"]["PageInfo"];
            /** @description server가 합친 응답에서, 닿지 못한 ingest가 있어 일부만 담았으면 `true`. ingest 응답에서는 생략한다. */
            partial?: boolean;
            reprocess: components["schemas"]["ReprocessState"];
            summary: components["schemas"]["QuarantineSummary"];
        };
        /** 후보 하나의 격리 요약 */
        QuarantineSummary: {
            /** Format: int64 */
            bytes: number;
            /**
             * Format: int64
             * @description 남아 있는 줄 수(ingest 합).
             */
            lines: number;
            newest_received_at?: components["schemas"]["Timestamp"] | null;
            oldest_received_at?: components["schemas"]["Timestamp"] | null;
            /** @description 보관 기간(기본 7일 = 604800). 이보다 오래된 줄은 지워졌다. */
            retention_seconds: number;
        };
        /** 재처리 명령 (server → ingest) */
        ReprocessCommand: {
            candidate_id: components["schemas"]["QuarantineCandidateId"];
            /** @description 새 로그 유형을 적용한 리비전. ingest가 이 리비전 이상을 적용했을 때만 시작한다. */
            min_revision: components["schemas"]["Revision"];
        };
        /**
         * 후보 하나의 재처리 상태
         * @description `none` 시작한 적 없다 / `running` 도는 중 / `done` 끝났다(후보당 한 번, IC-R18) / `failed` 중간에 멈췄다(`error`).
         *     `failed`면 다시 시킬 수 있다(남은 격리분부터). `done`이면 다시 시키지 못한다.
         *
         */
        ReprocessState: {
            error?: string | null;
            finished_at?: components["schemas"]["Timestamp"] | null;
            /**
             * Format: int64
             * @description Journal에 다시 쓴 줄 수.
             */
            lines_done?: number | null;
            /** Format: int64 */
            lines_total?: number | null;
            /**
             * Format: int64
             * @description 다시 읽어도 맞는 모듈이 없어 격리에 남긴 줄 수.
             */
            lines_unmatched?: number | null;
            /**
             * Format: int64
             * @description 재처리에 쓴 활성 리비전.
             */
            revision?: number | null;
            started_at?: components["schemas"]["Timestamp"] | null;
            /** @enum {string} */
            state: "none" | "running" | "done" | "failed";
        };
        /**
         * Format: int64
         * @description 설정 리비전(info.description "리비전"). 0은 "아직 없음"이다.
         */
        Revision: number;
        Sha256Hex: string;
        /** @description 사이트 번호(ADR-0002, 레코드 `site_id` uint32).
         *
         *     **온프레미스에서는 `0`만 받는다.** 조직 트리(ADR-0002 §3 `platform.org_node`)가 서기 전까지
         *     검증할 대상이 없으므로, 있지도 않은 사이트를 가리키는 값을 막기 위해 기본 사이트 하나로 제한한다.
         *     그 외 값은 `422 device.registry.unknown-reference`(`errors[].field = "site_id"`)다.
         *
         *     **왜 범위만 열어 두고 받지 않나:** 오타로 `site_id: 99999`가 통과하면 그 장비의 로그가
         *     ClickHouse에 그 값으로 쌓이고(레코드에 그대로 실린다), **아무도 보지 않는 사이트에 쌓여 조용히 사라진다.**
         *     거절하는 쪽이 낫다. 조직 트리가 서면 검증 대상만 테이블 조회로 바꾸고 이 오류 코드는 그대로 쓴다.
         *
         *     타입 범위(0~4294967295)는 레코드 형식이라 그대로 둔다 — **제약은 검증에 있다.**
         *      */
        SiteId: number;
        /**
         * 스냅샷의 장비
         * @description device-registry.yaml `Device`에서 ingest가 식별·파서 선택·시간대에 쓰는 칸만. 이름은 진단용이다(레코드에 쓰지 않는다).
         *     `match`의 값은 server가 정규화한 값이다(IP 축약·CIDR 네트워크 주소). 호스트 이름·헤더 ID는 ingest가 대소문자를 무시해 비교한다.
         *
         */
        SnapshotDevice: {
            device_type_code: components["schemas"]["DeviceTypeCode"];
            /** @description device-registry.yaml `DeviceSpec.enabled`. 수신 경로에서의 뜻은 미결정이다 — 그때까지 식별에 쓰지 않는다. */
            enabled: boolean;
            id: components["schemas"]["DeviceId"];
            ident_mode: components["schemas"]["IdentMode"];
            /** @description **이관 중(S33) — 옛 칸.** 장비에 직접 정한 로그 유형. `null`이면 장비 유형의 기본(ingest가 푼다).
             *     `log_type_ids`가 있으면 ingest는 이 칸과 장비 유형 기본을 **보지 않는다.**
             *      */
            log_type_id: components["schemas"]["LogTypeRef"] | null;
            /** @description (S33) 이 장비의 **유효 로그 유형 목록**(device-registry.yaml `Device.effective_log_types`의 ID, 같은 순서) — server가 푼다(IC-D31).
             *     ingest는 줄마다 이 안에서 고른다(ingest-config.md §4.12: 줄 모양 → 종류 칸). 기본 제공 묶음은 파서 id, 사용자 유형은 `log_types[]`의 `log_type_id`.
             *     모르는 ID, 겹침(§4.12 R5), 상한(32·형식 칸 8)이면 스냅샷 전체를 적용하지 않는다(IC-N9).
             *
             *     **배포 순서:** ingest는 스냅샷의 모르는 칸을 거절하므로, 이 칸을 읽는 ingest(D9)가 먼저 나간 뒤 server(H40)가 싣는다. 이 칸이 없으면
             *     옛 규칙(`log_type_id` → 장비 유형 기본)이다.
             *      */
            log_type_ids?: components["schemas"]["LogTypeRef"][];
            match: components["schemas"]["MatchKeys"];
            name: string;
            site_id: components["schemas"]["SiteId"];
            tenant_id: number;
            timezone: string | null;
            /** @description 활성 HTTP 토큰의 `SHA-256(원문)` 16진수. ingest는 받은 토큰을 해시해 이 값과 상수 시간으로 비교한다. */
            token_hashes: {
                id: components["schemas"]["DeviceTokenId"];
                sha256: components["schemas"]["Sha256Hex"];
            }[];
        };
        /** 스냅샷의 사용자 장비 유형 */
        SnapshotDeviceType: {
            code: components["schemas"]["DeviceTypeCode"];
            /** @description **이관 중(S33) — 옛 칸.** 장비의 `log_type_ids`가 있으면 ingest는 쓰지 않는다(server가 장비마다 유효 목록을 풀어 싣는다). */
            default_log_type_id: components["schemas"]["LogTypeRef"] | null;
            name: string;
            ocsf_device_type_id?: number | null;
            retired: boolean;
        };
        /**
         * 스냅샷의 리스너
         * @description ops-metrics.yaml `ListenerSpec`과 같은 칸에 `id`를 더한 것이다. `enabled: false`인 것도 담는다(열지 않는다).
         */
        SnapshotListener: {
            bind: string;
            enabled: boolean;
            id: string;
            name: string;
            port: number;
            protocol: components["schemas"]["ListenerProtocol"];
            recv_buffer_bytes?: number | null;
            target_instance?: string | null;
            tls_profile?: string | null;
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
        /** @description 현재 상태와 충돌한다 */
        Conflict: {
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
    };
    parameters: {
        Cursor: components["schemas"]["Cursor"];
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
    };
    requestBodies: never;
    headers: {
        /** @description 요청 추적 ID. 요청에 있으면 그대로, 없으면 서버가 만들어 돌려준다. */
        XRequestId: string;
    };
    pathItems: never;
}
export type $defs = Record<string, never>;
export interface operations {
    getConfigRevision: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 리비전 상태 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ConfigRevisionStatus"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    reportConfigApplied: {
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
                "application/json": components["schemas"]["ConfigApplyReport"];
            };
        };
        responses: {
            /** @description 받았다 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
        };
    };
    getConfigSnapshot: {
        parameters: {
            query?: {
                instance?: string;
                process?: components["schemas"]["ProcessName"];
                /** @description ingest가 지금 적용한 리비전. 생략하면 최신을 바로 받는다. */
                since?: number;
                /** @description 새 리비전을 기다릴 최대 초(long-poll). 권고 30. 0이면 기다리지 않는다. */
                wait?: number;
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
            /** @description 설정 스냅샷 */
            200: {
                headers: {
                    /** @description `"<revision>"`. 같은 리비전이면 같은 값이다. */
                    ETag?: string;
                    /** @description `true`면 server 리비전이 `since`보다 작다(DB 복원). ingest는 이 스냅샷을 적용한다. */
                    "X-Config-Revision-Reset"?: boolean;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ConfigSnapshot"];
                };
            };
            /** @description `wait`초 안에 새 리비전이 없었다. ingest는 바로 다시 묻는다 */
            304: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    readQuarantine: {
        parameters: {
            query: {
                candidate: components["schemas"]["QuarantineCandidateId"];
                cursor?: components["parameters"]["Cursor"];
                limit?: number;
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
            /** @description 격리 원본 한 쪽 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["QuarantinePage"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            500: components["responses"]["InternalError"];
        };
    };
    startQuarantineReprocess: {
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
                "application/json": components["schemas"]["ReprocessCommand"];
            };
        };
        responses: {
            /** @description 시작했다 (또는 할 것이 없다) */
            202: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReprocessState"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            409: components["responses"]["Conflict"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
