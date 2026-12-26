/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/forwarding.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/forwarding/preview": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 초안 미리 보기 — 나갈 메시지 ≤ 3건, 최근 일치 건수, 예상 전송량 (FW-R5)
         * @description server가 권한·입력을 검사하고(만들기와 같은 거절) forwarder `POST /internal/forwarding/preview`를 부른다(FW-D12 — 형식 코드는 forwarder에 한 벌).
         *     forwarder가 꺼져 있거나 답하지 않으면 `503 data.forwarding.forwarder-unavailable` — 그때는 전송 자체가 안 되므로 그 사실을 보인다(forwarding.md §7 FW-Q12).
         *     저장된 규칙의 미리 보기도 같은 경로다(규칙 본문을 보낸다). 대상에 연결하지 않는다.
         *
         */
        post: operations["previewForwardRule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/forwarding/rules": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 전송 규칙 목록
         * @description 상태·지표는 `GET /api/v1/forwarding/status`에 있다(목록 화면은 둘을 `rule_id`로 잇는다).
         */
        get: operations["listForwardRules"];
        put?: never;
        /**
         * 전송 규칙 만들기 (대상·범위·형식 — FW-R1)
         * @description | 거절 | 응답 |
         *     |---|---|
         *     | 켜진 규칙이 이미 8개(FW-D4)이고 `enabled: true` | `422 data.forwarding.rule-limit` |
         *     | 범위 조건이 FW-D8 밖(정규식·와일드카드 등), 노드·값 상한 초과 | `422 data.forwarding.unsupported-filter`, `errors[].pointer` |
         *     | TLS 자료를 읽을 수 없다(PEM 모양, 키와 인증서 불일치), `udp`에 `tls`·`octet`, `stream: event`(MVP 화면 밖이지만 받는다 — FW-R17) 외 모르는 값 | `422 data.forwarding.rule-rejected` |
         *     | IR 모양이 틀렸다, 모르는 필드 | `400`(data-query.yaml과 같은 `data.query.*` 유형) |
         *     | 같은 이름 | `409 common.conflict` |
         *
         *     만든 규칙은 **지금부터** 보낸다(FW-D6). 본문 상한 1 MiB(CA·인증서 PEM 포함, `413`).
         *
         */
        post: operations["createForwardRule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/forwarding/rules/{ruleId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        /** 전송 규칙 하나 */
        get: operations["getForwardRule"];
        /**
         * 전송 규칙 고치기 (전체 바꾸기, 위치 유지 — FW-R14)
         * @description 범위·형식·대상을 바꿔도 **Journal 위치를 지킨다** — forwarder가 다음 배치 경계에서 바꾼다(끊김 없이 새 대상으로 이어 감).
         *     `tls.client_key_pem`을 생략하면 지금 키를 그대로 둔다(화면이 키를 다시 받지 않아도 되게). 거절은 만들기와 같다.
         *
         */
        put: operations["updateForwardRule"];
        post?: never;
        /**
         * 전송 규칙 지우기
         * @description forwarder가 다음 스냅샷에서 그 규칙을 멈추고 **offset 파일을 지운다** — 보류가 바로 풀린다(forwarding.md §4.5). `rule_id`는 다시 쓰지 않는다.
         *
         */
        delete: operations["deleteForwardRule"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/forwarding/rules/{ruleId}/disable": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 끄기 (일시 정지 — 위치를 지키고 보류도 한다, FW-R13)
         * @description 이미 꺼져 있으면 `200` 그대로.
         */
        post: operations["disableForwardRule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/forwarding/rules/{ruleId}/enable": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 켜기 (꺼 둔 동안의 위치부터 이어 보낸다 — FW-R13)
         * @description 이미 켜져 있으면 `200` 그대로. 켜진 규칙이 8개면 `422 data.forwarding.rule-limit`.
         */
        post: operations["enableForwardRule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/forwarding/status": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 규칙별 상태·지표·잃은 구간, 적용 리비전 (FW-R11)
         * @description server가 forwarder `GET /internal/metrics`(`forwarding`)와 적용 보고를 합친다. 화면: System › Forwarding 목록 칸, Monitor › System "전송" 카드(가장 나쁜 규칙).
         *     forwarder 지표를 받지 못하면 규칙 행의 `metrics`가 `null`이고 `collect_status`가 그 이유다 — 0으로 채우지 않는다(common.yaml §6).
         *
         */
        get: operations["getForwardingStatus"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/forwarding/test": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 초안 테스트 전송 — 대상에 지금 연결해 미리 보기 메시지를 보낸다 (FW-R6)
         * @description server → forwarder `POST /internal/forwarding/test`. 맨 앞에 테스트 표시 한 줄(`forward test rule=<이름>`)을 보내고 미리 보기 메시지를 이어 보낸다.
         *     결과는 성공·실패 모두 `200`이고 **분류**(`category`)로 다음 행동을 알려 준다(forwarding.md §2.3). 상한: 사용자 × 대상마다 5초에 1번, 최대 10건(`429`).
         *     감사 이벤트를 **보내기 전에** 남긴다(어디로 보내나, 키 제외) — 남기지 못하면 보내지 않고 `503`이다. 시간 초과·연결 끊김으로 끝난 시험도 기록에 남게.
         *     결과(분류·보낸 건수)는 끝난 뒤 같은 동작의 감사 이벤트로 하나 더 남긴다(이것은 남기지 못해도 결과를 돌려준다).
         *
         */
        post: operations["testForwardRule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/forwarding/applied": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * forwarder가 스냅샷 적용 결과를 보고한다 (server가 연다)
         * @description ingest-config.yaml `POST /internal/config/applied`와 같은 모양·규칙(적용을 시도할 때마다, 멱등, server는 마지막 하나만 메모리에)에 **규칙별 결과**와
         *     **남은 offset 파일**(`orphan_consumers` — 스냅샷에 없는 `forward-*` 소비자, forwarding.md §4.5 "지운 규칙")을 더한다.
         *     실패한 규칙만 앞 판을 유지하고 나머지는 적용한다(forwarding.md §4.9 "적용").
         *     본문 상한 **256 KiB**(info "상한", H33) — 넘으면 `413`.
         *
         */
        post: operations["reportForwardingApplied"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/forwarding/preview": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * server가 forwarder에 미리 보기를 시킨다 (forwarder가 연다)
         * @description forwarder가 Journal 꼬리(최근 최대 60초 또는 10만 건)를 **위치를 확정하지 않는 읽기**로 훑어(offset 파일을 만들거나 고치지 않는다) 범위에 맞는 것을 세고,
         *     최대 3건을 형식대로 만든다(forwarding.md §4.10 3단계). 예상 EPS = 일치 건수 ÷ 훑은 시간. 대상에 연결하지 않는다. 응답 시간 상한 5초.
         *     "확정 없는 꼬리 읽기"는 journal 작업(T2)이 만든다.
         *
         */
        post: operations["runForwardPreview"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/forwarding/snapshot": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * forwarder가 전송 설정 스냅샷을 가져간다 (long-poll, server가 연다)
         * @description ingest-config.yaml `GET /internal/config/snapshot`과 **같은 규칙**이다(IC-D6 재사용 — forwarding.md §4.9): `since` 생략은 최신, 리비전 > `since`면 바로,
         *     아니면 `wait`초 기다렸다 `304`, `since` > 리비전이면 `X-Config-Revision-Reset: true`와 최신, PostgreSQL을 못 읽으면 `503`.
         *
         *     **기동 복원(forwarding.md §4.9):** server → 실패하면 로컬에 남긴 마지막 스냅샷(`digest`가 맞을 때만) → 둘 다 없으면 **아무것도 보내지 않는다**
         *     (설정을 모르면 보내지 않는 쪽이 안전하다 — 데이터 외부 유출).
         *
         */
        get: operations["getForwardingSnapshot"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/forwarding/test": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * server가 forwarder에 테스트 전송을 시킨다 (forwarder가 연다)
         * @description 초안 대상에 **새로** 연결해(실행 중인 규칙의 연결을 쓰지 않는다) 테스트 표시 한 줄 + 미리 보기 메시지(≤ 10건)를 보낸다. 연결·이름 풀이·TLS 검증·쓰기 각각
         *     시간 상한은 규칙과 같고 전체 응답 상한 15초. 상한(5초에 1번)은 server가 건다 — forwarder는 동시에 하나만 돌리고 겹치면 `409`.
         *
         */
        post: operations["runForwardTest"];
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
         * 지표 수집 상태
         * @description | 값 | 뜻 | 그 프로세스의 지표 값 |
         *     |---|---|---|
         *     | `ok` | 방금 받았다 | 유효하다 |
         *     | `stale` | 받았지만 오래되었다 (`age_ms` 참고) | `null`이다 |
         *     | `unreachable` | 연결하지 못했다 | `null`이다 |
         *     | `error` | 응답이 왔지만 해석할 수 없었다 | `null`이다 |
         *     | `not_configured` | 그 프로세스를 쓰지 않는 구성이다 (예: lucene을 안 띄웠다) | `null`이다 |
         *
         *     **`null`과 0을 섞지 않는다.** 0은 "값이 0이다", `null`은 "값을 모른다"다.
         *
         * @enum {string}
         */
        CollectStatus: "ok" | "stale" | "unreachable" | "error" | "not_configured";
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
        /** @description 누적 또는 현재 개수. 모르면 `null` (0이 아니다). */
        Count: number | null;
        /**
         * Format: int64
         * @description 장비 번호. server가 발급하고 다시 쓰지 않는다. 레코드의 `device_id`(uint64, spec/journal/record.proto)와 같은 값이다.
         *     0은 "미등록"이라 쓰지 않는다. JSON 숫자의 정밀도(브라우저)를 위해 2^53 − 1을 넘지 않는다.
         *
         */
        DeviceId: number;
        /** @description 장비 유형 코드(레코드 `device_type` uint32). 내장 1~999, 사용자 정의 1000 이상. 0은 미지정이라 쓰지 않는다. */
        DeviceTypeCode: number;
        /**
         * 필드 이름
         * @description 공통 모델 필드 이름 (A 흐름, schema/model). 유효한 이름 집합은 스키마 레지스트리가
         *     소유한다. 여기서는 문자 규칙만 정한다 (spec/ir/common.schema.json과 같은 규칙).
         *
         */
        FieldName: string;
        /** 고급 (FW-R1 — 화면에서 접어 둔다) */
        ForwardAdvanced: {
            /**
             * @description 따라잡기 속도 상한(FW-R9). 0 = 자동(평소 전송률의 3배, 최소 1만 EPS — 추정값).
             * @default 0
             */
            catchup_max_eps?: number;
            /**
             * @description TCP·TLS 메시지 구분. `lf` 줄바꿈(RFC 6587, TCP 기본 — 원본 안의 CR·LF는 공백으로 바꾼다) / `octet` 길이 접두(RFC 5425, TLS 기본). UDP에는 없다.
             * @enum {string}
             */
            framing?: "lf" | "octet";
            /** @description 넘으면 잘라 보내고 센다(FW-N8). 기본 UDP 8,192 · TCP/TLS 65,536. */
            max_message_bytes?: number;
        };
        /** 대상 (FW-R2) */
        ForwardDestination: {
            /** @description IP 또는 이름. 연결할 때마다 다시 푼다(forwarding.md §4.4). 고객 내부망 주소가 주 대상이다. 링크 로컬(`169.254.0.0/16`, `fe80::/10`)·미지정
             *     (`0.0.0.0`, `::`) 주소는 거절한다(`422 data.forwarding.rule-rejected`, 이름이면 저장 때 푼 결과로 본다 — 풀 수 없으면 받는다). 루프백은 같은 장비의
             *     수집기로 보내는 쓰임이 있어 받는다.
             *      */
            host: string;
            /** @description 생략하면 `udp`·`tcp` 514, `tls` 6514. */
            port?: number;
            /**
             * @description RFC 5426(UDP) · RFC 6587(TCP) · RFC 5425(TLS 1.2 이상). 기본 `tcp`(UDP는 도착을 보장하지 않는다 — FW-D3).
             * @default tcp
             * @enum {string}
             */
            protocol?: "udp" | "tcp" | "tls";
            tls?: components["schemas"]["ForwardTls"];
        };
        /**
         * 미리 보기·테스트 명령 (server → forwarder)
         * @description server가 검증을 마치고 기본값·저장된 키를 채운 초안. 이름 표는 forwarder가 적용한 스냅샷의 것을 쓴다.
         */
        ForwardDraftCommand: {
            /**
             * @description 테스트 전송에서 보낼 미리 보기 메시지 수(테스트 표시 줄 제외).
             * @default 3
             */
            max_messages?: number;
            /** @description 저장된 규칙을 고치는 중이면 `rule_id`가 그 번호다. **저장 전 초안이면 `rule_id`를 싣지 않는다**(H33). 미리 보기·테스트는 Journal 소비자를
             *     만들지 않아 번호를 쓰지 않는다 — forwarder는 번호 없는 초안을 그대로 실행하고, 결과에 번호를 싣지 않는다.
             *      */
            rule: components["schemas"]["SnapshotForwardRule"];
            tenant_id: number;
        };
        /** 미리 보기·테스트 요청 (콘솔 → server) */
        ForwardDraftRequest: {
            rule: components["schemas"]["ForwardRuleSpec"];
            /** @description 저장된 규칙을 고치는 중이면 그 번호. `client_key_pem`을 생략했을 때 server가 저장된 키를 쓴다. */
            rule_id?: components["schemas"]["ForwardRuleId"];
        };
        ForwarderApplyState: {
            /** Format: int64 */
            applied_revision: number | null;
            instance?: string;
            last_error?: string | null;
            last_poll_at?: components["schemas"]["Timestamp"] | null;
            last_report_at?: components["schemas"]["Timestamp"] | null;
            process: components["schemas"]["ProcessName"];
            state: components["schemas"]["ConfigSyncState"];
        };
        /**
         * 형식 (FW-R4, forwarding.md §4.7)
         * @description `raw` 원본 그대로(기본 — FW-D5. 대상에는 출발지가 이 장비로 보인다 → 미리 보기 `notices`에 `source_is_appliance`) /
         *     `json` 정규화 JSON(키 = OCSF 경로, `metadata.uid` 포함) / `syslog` 원본 앞에 RFC 5424(기본)·3164 머리.
         *     syslog 머리의 PRI = `facility` × 8 + 심각도이고, 심각도는 레코드의 OCSF `severity_id`를 **FW-D14 대응표**(forwarding.md §4.7)로 바꾼 값이다:
         *     1→6, 2→5, 3→4, 4→3, 5→2, 6→1, 그 밖·없음→6 (S28, lead 결정).
         *
         */
        ForwardFormat: {
            json?: {
                /**
                 * @description `raw_data`에 원본을 함께 싣는다.
                 * @default false
                 */
                include_raw?: boolean;
            };
            /**
             * @default raw
             * @enum {string}
             */
            kind: "raw" | "json" | "syslog";
            syslog?: {
                /**
                 * @description 0~23. 기본 16(local0).
                 * @default 16
                 */
                facility?: number;
                /**
                 * @default 5424
                 * @enum {string}
                 */
                rfc?: "5424" | "3164";
            };
        };
        /** 적용 보고 (forwarder → server) */
        ForwardingApplyReport: {
            applied_revision: components["schemas"]["Revision"];
            attempted_revision: components["schemas"]["Revision"];
            instance?: string;
            orphan_consumers?: string[];
            process: components["schemas"]["ProcessName"];
            /** @description 스냅샷 실패 분류(열린 값): `digest_mismatch` · `snapshot_too_large` · `invalid_snapshot` · `internal` */
            reason?: string | null;
            reported_at: components["schemas"]["Timestamp"];
            /**
             * @description `applied` 스냅샷을 적용했다(규칙 일부가 실패했어도 — `rules[]`) / `failed` 스냅샷 전체를 적용하지 못해 앞 판을 유지한다
             * @enum {string}
             */
            result: "applied" | "failed";
            rules: {
                /** @description 사람이 읽는 이유(지원 밖 IR 연산, TLS 자료 등). 키·원본을 담지 않는다. */
                reason?: string | null;
                /**
                 * @description `applied` / `failed`(이 규칙만 앞 판 유지 또는 멈춤 — `reason`)
                 * @enum {string}
                 */
                result: "applied" | "failed";
                rule_id: components["schemas"]["ForwardRuleId"];
            }[];
            /**
             * @description `server` / `local`(로컬 스냅샷으로 기동) / `none`(설정 없음 — 아무것도 보내지 않는다)
             * @enum {string}
             */
            source: "server" | "local" | "none";
        };
        /**
         * 전송 설정 스냅샷 (server → forwarder)
         * @description forwarding.md §4.9 "스냅샷 내용": 규칙 전부 + forwarder가 형식을 만드는 데 필요한 **이름 표만**(수신 스냅샷을 따로 읽지 않게).
         *     syslog HOSTNAME = 장비 이름(없으면 출발지 IP), APP-NAME = 장비 유형 이름, JSON 키 = OCSF 경로.
         *
         */
        ForwardingSnapshot: {
            created_at: components["schemas"]["Timestamp"];
            /** @description 장비 유형 코드 → 이름(내장 + 사용자 정의, 폐기 포함). */
            device_types: {
                code: components["schemas"]["DeviceTypeCode"];
                name: string;
            }[];
            /** @description 삭제되지 않은 장비의 이름·출발지(모든 테넌트, ingest 스냅샷과 같은 상한). */
            devices: {
                id: components["schemas"]["DeviceId"];
                name: string;
                /** @description 대표 출발지 IP(식별 키 중 첫 IP). 없으면 `null`. */
                source_ip?: string | null;
                tenant_id: number;
            }[];
            digest: string;
            /** @description **사용자 등록 로그 유형**의 필드 번호 → 이름·OCSF 경로(정규화 JSON 키). 내장 필드는 forwarder 빌드의 생성 표(`schemagen.ModelFields`)에 있어 담지 않는다.
             *     칸은 A(forwarding.md §5 T4)가 더할 수 있다(추가만).
             *      */
            log_type_fields: {
                field_id: number;
                name: components["schemas"]["FieldName"];
                /** @description OCSF 경로. 대응이 없으면 `null`(그 필드는 이름 그대로 `unmapped.` 아래로 — 생성 표와 같은 규칙). */
                ocsf_path?: string | null;
            }[];
            /** @description forwarder가 검증 때 다시 보는 켜진 규칙 상한(FW-D4). 넘으면 적용하지 않고 `invalid_snapshot` 보고. */
            max_enabled_rules: number;
            revision: components["schemas"]["Revision"];
            rules: components["schemas"]["SnapshotForwardRule"][];
        };
        /** 전송 상태 (화면) */
        ForwardingStatus: {
            /** @description forwarder 프로세스마다 적용 리비전(보통 하나). */
            forwarders: components["schemas"]["ForwarderApplyState"][];
            /** @description 규칙 표에 없는데 offset 파일이 남은 `forward-*` 소비자(forwarder 보고). 보류를 잡고 있을 수 있어 화면이 정리를 알린다. */
            orphan_consumers?: string[];
            rules: components["schemas"]["ForwardRuleStatus"][];
            server_revision: components["schemas"]["Revision"];
        };
        /** 미리 보기 결과 (FW-R5) */
        ForwardPreviewResult: {
            estimated_bytes_per_sec?: number | null;
            /** @description 일치 건수 ÷ 훑은 시간. 훑은 시간이 0이면 `null`. */
            estimated_eps?: number | null;
            /**
             * Format: int64
             * @description 훑은 구간에서 범위에 맞은 건수.
             */
            matched_records: number;
            /** @description 화면이 미리 보기 아래에 한 줄씩 보일 안내(열린 값): `source_is_appliance`(원본 그대로 — 대상에는 출발지가 이 장비로 보인다, FW-D5) ·
             *     `udp_best_effort`(FW-D3) · `lf_sanitizes`(줄바꿈 구분은 원본 안 CR·LF를 공백으로 바꾼다 — 원문 그대로면 `octet`).
             *      */
            notices: string[];
            samples: components["schemas"]["ForwardSample"][];
            /** Format: int64 */
            scanned_records: number;
            /** @description 훑은 시간 폭(최대 60초). */
            scanned_seconds: number;
        };
        /**
         * 전송 규칙 (응답)
         * @description `ForwardRuleSpec`의 칸(기본값을 채운 값) + 번호·감사 칸. 비밀 값은 없다.
         */
        ForwardRule: components["schemas"]["ForwardRuleFields"] & {
            /** @description 이 규칙의 Journal 소비자 이름(`forward-<rule_id>`). */
            consumer?: string;
            created_at?: components["schemas"]["Timestamp"];
            created_by?: string;
            rule_id: components["schemas"]["ForwardRuleId"];
            tenant_id: number;
            updated_at?: components["schemas"]["Timestamp"];
            updated_by?: string;
        };
        /**
         * 전송 규칙의 칸 (조합용 — 닫지 않는다)
         * @description `ForwardRuleSpec`·`ForwardRule`이 함께 쓰는 칸. 닫는 일은 잎 스키마가 `unevaluatedProperties: false`로 한다.
         */
        ForwardRuleFields: {
            advanced?: components["schemas"]["ForwardAdvanced"];
            dest: components["schemas"]["ForwardDestination"];
            /** @default true */
            enabled?: boolean;
            format?: components["schemas"]["ForwardFormat"];
            /** @description 화면 이름. 생략하면 `"<대상 호스트> 전송"`. */
            name?: string;
            /** @description 범위(FW-R3) — IR 필터 노드 하나(spec/ir/filter.schema.json), `null`이면 **전체**(미등록 장비·파싱 실패 포함 — FW-D10).
             *     화면의 장비·장비 유형·로그 유형·검색 조건 고르기는 `device_id in […]`·`device_type in […]`·`module_id in […]`·검색 필터 AST를 `and`로 묶은 것이다(§4.6).
             *     연산은 FW-D8 범위만(info "상한").
             *      */
            scope?: Record<string, unknown> | null;
            /**
             * @description 원본 스트림(FW-R17). MVP 화면은 `received`만 보인다.
             * @default received
             * @enum {string}
             */
            stream?: "received" | "event";
        };
        /**
         * Format: int64
         * @description 전송 규칙 번호. server가 매기는 **다시 쓰지 않는 정수**다 — Journal 소비자 이름이 `forward-<ruleId>`라서, 번호를 다시 쓰면 지운 규칙의 옛 offset이
         *     새 규칙에 붙는다(forwarding.md §4.1).
         *
         */
        ForwardRuleId: number;
        ForwardRuleListResponse: {
            /** @description 켜진 규칙 상한(FW-D4). 화면이 "8개 중 3개"를 보인다. */
            max_enabled_rules: number;
            rules: components["schemas"]["ForwardRule"][];
        };
        /** 전송 규칙 하나의 지표 */
        ForwardRuleMetrics: {
            bytes_per_sec?: components["schemas"]["Rate"];
            /** @description 지금 끊긴 상태라면 끊긴 시각(기본 알람 "전송 대상 끊김 60초" — FW-D11의 입력). 연결돼 있으면 `null`. UDP는 늘 `null`. */
            disconnected_since?: components["schemas"]["Timestamp"] | null;
            /** @description 수신 → 송신 지연 p95(FW-N6, 목표 5초). */
            e2e_latency_p95_ms?: components["schemas"]["Millis"];
            eps?: components["schemas"]["Rate"];
            /** @description 범위 밖이라 보내지 않은 수(`FLAG_SKIP_FORWARD` 포함 — FW-R16). */
            filtered_records_total?: components["schemas"]["Count"];
            /** @description 잃은 구간, 최근 20개(최근 순). */
            gaps?: components["schemas"]["JournalGap"][];
            /** @description 잃은 구간 수(누적). 기본 알람 "전송 구간 유실"(FW-D11)의 입력이다. */
            gaps_total?: components["schemas"]["Count"];
            /** @description 보류 한도 사용률(시간·크기 중 큰 쪽, 0~1 — FW-D1). 1이면 한도에 닿아 가장 오래된 보류분부터 지워진다(잃은 구간). 기본 알람 "전송 적체 경고"는 0.8 이상(FW-D11). */
            hold_ratio?: components["schemas"]["Ratio"];
            /** @description 적체(건). `consumers[]`의 `forward-<rule_id>` 행과 같은 정의(`data.journal.consumer.lag_*`). */
            lag_records?: components["schemas"]["Count"];
            lag_seconds?: number | null;
            /** @description 마지막 실패의 분류와 한 줄(forwarding.yaml `ForwardTestResult.category`와 같은 값 공간). 비밀 값·대상 응답을 담지 않는다. */
            last_error?: string | null;
            last_error_at?: components["schemas"]["Timestamp"] | null;
            /**
             * Format: int64
             * @description 전송 규칙 번호(forwarding.yaml `ForwardRuleId`). Journal 소비자 이름은 `forward-<rule_id>`다.
             */
            rule_id: number;
            /** @description LF 구분에서 원본 안의 CR·LF를 공백으로 바꾼 수(forwarding.md §4.8). */
            sanitized_records_total?: components["schemas"]["Count"];
            send_errors_total?: components["schemas"]["Count"];
            sent_bytes_total?: components["schemas"]["Count"];
            sent_records_total?: components["schemas"]["Count"];
            state: components["schemas"]["ForwardRuleState"];
            /** @description `max_message_bytes`에서 잘라 보낸 수(FW-N8). */
            truncated_records_total?: components["schemas"]["Count"];
        };
        /**
         * 전송 규칙 (만들기·고치기 본문)
         * @description 사용자가 고르는 세 칸(대상·범위·형식)과 접힌 고급(forwarding.md §4.2).
         */
        ForwardRuleSpec: components["schemas"]["ForwardRuleFields"];
        /**
         * 전송 규칙 상태
         * @description forwarding.md §4.12: `sending` 전송 중 / `catching_up` 따라잡는 중(적체를 상한 속도로 줄이는 중) / `reconnecting` 다시 연결 중(대상 끊김) /
         *     `paused` 꺼 둠(위치는 지킨다 — FW-R13) / `error` 설정 오류(그 규칙만 앞 판 유지 또는 멈춤). 값 추가는 같은 메이저 버전에서 허용한다.
         *
         * @enum {string}
         */
        ForwardRuleState: "sending" | "catching_up" | "reconnecting" | "paused" | "error";
        ForwardRuleStatus: {
            /** @description forwarder가 이 규칙을 적용하지 못한 이유(적용 보고의 규칙별 결과). 없으면 `null`. */
            apply_error?: string | null;
            collect_status: components["schemas"]["CollectStatus"];
            enabled: boolean;
            /** @description forwarder 지표(ops-metrics.yaml `ForwardRuleMetrics`). 받지 못했으면 `null`. */
            metrics: components["schemas"]["ForwardRuleMetrics"] | null;
            rule_id: components["schemas"]["ForwardRuleId"];
        };
        ForwardSample: {
            /** @description 실제로 나갈 메시지(형식을 입힌 것). 화면 표시용으로 잘못된 UTF-8은 U+FFFD로 바꾸고 8,192자에서 자른다. **적대적 입력** — 화면은 글자로만 보인다.
             *      */
            message: string;
            received_at?: components["schemas"]["Timestamp"];
            /** @description LF 구분 때문에 CR·LF를 공백으로 바꿨다. */
            sanitized?: boolean;
            /** @description 실제로 나갈 바이트 수(framing 제외). */
            size_bytes: number;
            /** @description `max_message_bytes`에서 잘려 나간다. */
            truncated: boolean;
        };
        /**
         * 테스트 전송 결과 (FW-R6)
         * @description `category`(열린 값, 성공이면 `null`): `dns`(이름 풀이) · `connect_refused`(거부) · `timeout`(시간 초과) · `tls`(인증서 검증) · `write_failed`(쓰기 실패).
         *     대상의 응답 본문을 담지 않는다(§4.11).
         *
         */
        ForwardTestResult: {
            attempted_at: components["schemas"]["Timestamp"];
            category?: string | null;
            /** @description 연결부터 마지막 메시지를 쓴 때까지. */
            latency_ms: number;
            /** @description 사람이 읽는 한 줄(예 "인증서의 이름이 대상과 다릅니다"). 비밀 값을 담지 않는다. */
            message?: string | null;
            /** @description 쓴 메시지 수(테스트 표시 줄 포함). UDP는 "썼다"일 뿐 도착은 모른다. */
            messages_sent: number;
            /** @enum {string} */
            result: "ok" | "failed";
        };
        /**
         * TLS 자료 (FW-D9)
         * @description 서버 인증서 검증은 **늘 켠다** — 끄는 칸이 없다. `ca_pem`이 없으면 시스템 CA로 검증한다. `client_cert_pem` + `client_key_pem`이면 mTLS.
         *     `client_key_pem`은 **쓰기 전용**(응답은 `client_key_set`만). PEM 하나 64 KiB.
         *
         */
        ForwardTls: {
            ca_pem?: string | null;
            client_cert_pem?: string | null;
            client_key_pem?: string;
            /** @description 응답에만. 클라이언트 키가 저장돼 있나. */
            readonly client_key_set?: boolean;
            /** @description 확인할 서버 이름(SNI·인증서 이름). 생략하면 `host`. */
            server_name?: string | null;
        };
        /**
         * 잃은 구간 (FW-D2, spec/journal/streams.md §3.5)
         * @description 소비자가 따라잡기 전에 지워진 구간. `forward-*`·`realtime`만 남은 가장 오래된 위치로 건너뛰며 받는다(streams.md §3.5 "잃은 구간 알림"을 그대로 옮긴다).
         *     건수는 offset 차이라 "못 보낸·평가 못 한 건수"로는 **상한**이다(범위 밖 레코드도 섞여 있다 — 화면은 "약 N건"). 같은 구간을 다시 받으면
         *     `(generation, from_offset)`으로 합친다(큰 `to_offset`).
         *
         */
        JournalGap: {
            detected_at: components["schemas"]["Timestamp"];
            /**
             * Format: int64
             * @description 잃은 첫 offset(포함).
             */
            from_offset: number;
            /** @description 잃은 구간의 시작 시각 — **장비 발생 시각(`event_time`) 기준 근사**(streams.md §3.5 `from_time_us`). 모르면 `null`. */
            from_time?: components["schemas"]["Timestamp"] | null;
            /** @description 세대 ID(spec/journal/segment-format.md §8.1) — 16바이트 무작위 값을 소문자 16진수 32자로 쓴다. 모르면 `null`. */
            generation?: string | null;
            /** Format: int64 */
            records: number;
            /**
             * Format: int64
             * @description 잃은 끝 offset(제외) — 건너뛰어 다시 읽기 시작한 곳.
             */
            to_offset: number;
            to_time?: components["schemas"]["Timestamp"] | null;
        };
        /** @description 밀리초. 모르면 `null`. */
        Millis: number | null;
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
        /** @description 초당 값. 모르면 `null`. */
        Rate: number | null;
        /** @description 0~1 비율. 모르면 `null`. */
        Ratio: number | null;
        /**
         * Format: int64
         * @description 전송 설정 리비전(info "전송 리비전"). 0은 "아직 없음".
         */
        Revision: number;
        /**
         * 스냅샷의 전송 규칙
         * @description server가 기본값을 모두 채운 규칙. 꺼진 규칙도 담는다(`enabled: false`) — forwarder가 offset 파일을 지키고 보류하도록(FW-R13). 스냅샷에 없는
         *     규칙은 지운 것이다(offset 파일 삭제).
         *
         *     `rule_id`는 **스냅샷(`ForwardingSnapshot.rules[]`)에서는 늘 있고**(거기서 필수로 묶는다), 미리 보기·테스트 초안(`ForwardDraftCommand.rule`)에서는
         *     저장 전이면 없다(H33 — 번호는 저장할 때 매긴다).
         *
         */
        SnapshotForwardRule: {
            catchup_max_eps: number;
            dest: {
                host: string;
                port: number;
                /** @enum {string} */
                protocol: "udp" | "tcp" | "tls";
                /** @description `tls`일 때만. 클라이언트 키는 평문 PEM이다(info "보안" — 내부 채널로만). */
                tls?: {
                    ca_pem?: string | null;
                    client_cert_pem?: string | null;
                    client_key_pem?: string | null;
                    server_name?: string;
                } | null;
            };
            enabled: boolean;
            format: components["schemas"]["ForwardFormat"];
            /**
             * @description UDP면 `null`.
             * @enum {string|null}
             */
            framing: "lf" | "octet" | null;
            max_message_bytes: number;
            name: string;
            rule_id?: components["schemas"]["ForwardRuleId"];
            scope: Record<string, unknown> | null;
            /** @enum {string} */
            stream: "received" | "event";
            tenant_id: number;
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
        ForwardRuleIdParam: components["schemas"]["ForwardRuleId"];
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
    previewForwardRule: {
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
                "application/json": components["schemas"]["ForwardDraftRequest"];
            };
        };
        responses: {
            /** @description 미리 보기 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardPreviewResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listForwardRules: {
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
            /** @description 규칙 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardRuleListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    createForwardRule: {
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
                "application/json": components["schemas"]["ForwardRuleSpec"];
            };
        };
        responses: {
            /** @description 만든 규칙 */
            201: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardRule"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    getForwardRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 규칙 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardRule"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    updateForwardRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["ForwardRuleSpec"];
            };
        };
        responses: {
            /** @description 고친 규칙 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardRule"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    deleteForwardRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지웠다 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    disableForwardRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 끈 규칙 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardRule"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    enableForwardRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["ForwardRuleIdParam"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 켠 규칙 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardRule"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    getForwardingStatus: {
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
            /** @description 전송 상태 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardingStatus"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    testForwardRule: {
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
                "application/json": components["schemas"]["ForwardDraftRequest"];
            };
        };
        responses: {
            /** @description 테스트 결과 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardTestResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            429: components["responses"]["TooManyRequests"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    reportForwardingApplied: {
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
                "application/json": components["schemas"]["ForwardingApplyReport"];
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
        };
    };
    runForwardPreview: {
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
                "application/json": components["schemas"]["ForwardDraftCommand"];
            };
        };
        responses: {
            /** @description 미리 보기 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardPreviewResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            422: components["responses"]["UnprocessableEntity"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getForwardingSnapshot: {
        parameters: {
            query?: {
                instance?: string;
                since?: number;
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
            /** @description 전송 설정 스냅샷 */
            200: {
                headers: {
                    /** @description `"<revision>"` */
                    ETag?: string;
                    "X-Config-Revision-Reset"?: boolean;
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardingSnapshot"];
                };
            };
            /** @description `wait`초 안에 새 리비전이 없었다 */
            304: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    runForwardTest: {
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
                "application/json": components["schemas"]["ForwardDraftCommand"];
            };
        };
        responses: {
            /** @description 테스트 결과 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ForwardTestResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            409: components["responses"]["Conflict"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
}
