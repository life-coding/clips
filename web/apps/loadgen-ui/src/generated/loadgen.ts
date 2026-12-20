/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/loadgen.yaml
 * 다시 만들기: pnpm --filter loadgen-ui run generate
 */
export interface paths {
    "/api/v1/loadgen/info": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 도구 정보와 실행 환경
         * @description 화면이 처음 부르는 요청이다. 토큰이 맞는지도 이것으로 확인한다.
         *     허용 목록은 **읽기 전용**이다(시작 옵션으로만 바뀐다).
         *
         */
        get: operations["getLoadgenInfo"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/catalog": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 생성기 종류·형식·사전·장비 유형 목록
         * @description 편집 화면이 고를 수 있는 값의 목록이다. 사전은 `schema/dictionaries`(빌드에 포함된 것)에서 온다.
         *     장비 유형은 A8 이후의 한 단계 목록(NGFW·IPS·DDOS·ATP·EPP·SYSTEM)만 나온다.
         *
         */
        get: operations["getLoadgenCatalog"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/targets": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 저장한 대상 목록 */
        get: operations["listTargets"];
        put?: never;
        /**
         * 대상 저장
         * @description 허용 목록 밖의 대상도 **저장은** 된다(다른 기계에서 가져온 시나리오). 실행·점검만 거절한다.
         */
        post: operations["createTarget"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/targets/{targetId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                targetId: components["parameters"]["TargetId"];
            };
            cookie?: never;
        };
        /** 대상 하나 */
        get: operations["getTarget"];
        /** 대상 고치기 */
        put: operations["replaceTarget"];
        post?: never;
        /** 대상 지우기 */
        delete: operations["deleteTarget"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/targets/{targetId}/check": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                targetId: components["parameters"]["TargetId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 대상 연결 점검
         * @description 이름 풀기 → 허용 여부 → 연결을 한 번 해 본다. **로그는 보내지 않는다.**
         *     TCP·TLS는 연결(TLS는 핸드셰이크와 인증서 검증까지), HTTP는 연결만, UDP는 연결이 없어
         *     `unknown`이다(ICMP 응답을 기다리지 않는다). 5초 안에 끝난다.
         *
         */
        post: operations["checkTarget"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/templates": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 템플릿 목록 (내장 + 사용자)
         * @description 본문(필드 목록)은 빼고 요약만 준다. 내장은 `schema/log-schema.json`에서 시작 때 만든다.
         */
        get: operations["listTemplates"];
        put?: never;
        /**
         * 사용자 템플릿 만들기 (새 유형 또는 내장 복제)
         * @description 저장 전에 생성 계획으로 컴파일해 본다. 실패하면 `422 loadgen.template-invalid`.
         *     `id`가 `user:`로 시작해야 한다. 데이터 디렉터리의 `templates/<이름>.json`에 쓴다.
         *
         */
        post: operations["createTemplate"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/templates/{templateId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                templateId: components["parameters"]["TemplateId"];
            };
            cookie?: never;
        };
        /** 템플릿 하나 (필드·생성기 전부) */
        get: operations["getTemplate"];
        /**
         * 사용자 템플릿 고치기
         * @description 내장(`builtin:`)은 `409 loadgen.builtin-readonly`. 실행 중인 시나리오에는 영향이 없다(시작 때 컴파일한 계획을 쓴다).
         */
        put: operations["replaceTemplate"];
        post?: never;
        /** 사용자 템플릿 지우기 */
        delete: operations["deleteTemplate"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/templates/preview": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 저장하지 않은 템플릿으로 표본 줄 만들기
         * @description 편집 중인 템플릿을 그대로 보내 표본을 본다. 실제 생성 경로(같은 컴파일 계획)로 만든다.
         *     같은 `seed`면 같은 줄이 나온다(시각 생성기가 `now`면 시각만 다르다). `seed`를 빼면 도구가
         *     고르고 응답에 돌려준다 — 화면은 그 값을 보여 줘 재현할 수 있게 한다.
         *
         */
        post: operations["previewTemplate"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/templates/import": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 템플릿 묶음 가져오기
         * @description `TemplateBundle`의 사용자 템플릿을 저장한다. 하나라도 컴파일에 실패하면 **아무것도 저장하지 않는다**(422).
         *     같은 ID가 있으면 `on_conflict`대로 한다. 내장 템플릿은 묶음에 있어도 무시하고 `skipped`로 센다.
         *
         */
        post: operations["importTemplates"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/templates/export": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 템플릿 묶음 내보내기 */
        get: operations["exportTemplates"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/scenarios": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 저장한 시나리오 목록 */
        get: operations["listScenarios"];
        put?: never;
        /**
         * 시나리오 저장
         * @description 데이터 디렉터리의 `scenarios/<id>.json`에 쓴다. 이 파일을 그대로 `loggen run --scenario`에 줄 수 있다.
         */
        post: operations["createScenario"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/scenarios/{scenarioId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                scenarioId: components["parameters"]["ScenarioId"];
            };
            cookie?: never;
        };
        /** 시나리오 하나 */
        get: operations["getScenario"];
        /** 시나리오 고치기 */
        put: operations["replaceScenario"];
        post?: never;
        /** 시나리오 지우기 */
        delete: operations["deleteScenario"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/scenarios/validate": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 시나리오 점검 (실행하지 않음)
         * @description 저장·실행 전에 화면이 부른다. 템플릿 컴파일, 허용 목록, 단계 타임라인, 예상 건수·바이트,
         *     경고(UDP 40만 EPS 초과 등 B1 측정 한계)를 돌려준다. **CLI의 `loggen run --scenario x.json --dry-run`과
         *     같은 검사**다.
         *
         */
        post: operations["validateScenario"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/runs": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 실행 이력
         * @description 최근 것부터. 데이터 디렉터리의 `runs/`에 최대 500개를 두고 오래된 것부터 지운다.
         */
        get: operations["listRuns"];
        put?: never;
        /**
         * 실행 시작
         * @description 시나리오를 본문에 통째로 싣거나(`scenario`) 저장한 것의 ID(`scenario_id`)를 준다. 둘 중 하나다.
         *     점검(`scenarios/validate`)과 같은 검사를 통과해야 시작한다. 실행은 한 번에 하나다.
         *     **즉시 돌아온다.** 진행은 `GET /api/v1/loadgen/runs/current`로 본다.
         *
         */
        post: operations["startRun"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/runs/current": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 지금 실행의 실시간 상태
         * @description 화면이 **1초에 한 번** 부른다. SSE를 쓰지 않는 이유: 브라우저의 `EventSource`는 `Authorization`
         *     헤더를 실을 수 없어 토큰을 쿼리·쿠키로 옮겨야 하고(접근 기록·CSRF 문제), 1초 폴링은 데이터 경로에
         *     부담이 없다(표본은 이미 1초마다 모아 둔다).
         *
         *     `since_seq`를 주면 그 뒤의 표본만 `samples`에 담는다(처음에는 생략 → 최근 300초 전부).
         *     실행이 없으면 `state: idle`이고 마지막 실행의 `run_id`를 준다.
         *
         */
        get: operations["getCurrentRun"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/runs/current/stop": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 지금 실행 정지
         * @description 보내던 배치를 최대 5초 마저 보내고 멈춘다(B1과 같다). 멈춰 있으면 그대로 200(멱등).
         */
        post: operations["stopCurrentRun"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/runs/current/rate": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        /**
         * 지금 실행의 목표 EPS 바꾸기
         * @description `rate.mode`가 `constant`인 실행에서만 된다. 단계 부하(`steps`)는 계획대로 가야 결과가 비교되므로
         *     `409`다. 바꾼 시각과 값은 실행 이력의 `rate_changes`에 남는다.
         *
         */
        put: operations["setCurrentRunRate"];
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/runs/{runId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        /** 끝난 실행 하나 (전체 결과) */
        get: operations["getRun"];
        put?: never;
        post?: never;
        /** 실행 이력 하나 지우기 */
        delete: operations["deleteRun"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/runs/{runId}/report": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        /**
         * 실행 리포트 내보내기 (JSON·Markdown)
         * @description `tools/internal/report`의 형식(bench와 같은 `schema_version`)으로 만든다. 그래서 `bench compare`로
         *     두 실행을 비교할 수 있다. 저장 건수 대조를 했으면 그 결과가 들어간다.
         *
         */
        get: operations["getRunReport"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/loadgen/runs/{runId}/verify": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 저장 건수 대조
         * @description 끝난 실행에 대해 제품 server의 `POST /api/v1/stats/query`로 저장 건수를 세어 보낸 수와 맞춘다.
         *     조건은 실행의 `verify` 설정(시나리오에서 옴)이고, 본문으로 이번만 덮어쓸 수 있다.
         *     결과는 실행 이력에 붙는다(다시 부르면 새 결과로 바꾼다). 실행이 끝난 지 `grace_seconds`가 지나지
         *     않았으면 `409`(아직 저장 중일 수 있다).
         *
         *     질의 토큰은 시작 옵션(`--query-token-file`·`LOADGEN_QUERY_TOKEN`)이나 이 본문의 `query.token`으로 준다.
         *     본문 토큰은 **이번 요청에만 쓰고 저장·기록하지 않는다.**
         *
         */
        post: operations["verifyRunStored"];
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
        /** @description 저장 ID. 파일 이름이 되므로 이 패턴만 받는다(경로 조작 방지). */
        Id: string;
        /** @description 템플릿 ID. `builtin:<모듈 이름>`(log-schema.json의 모듈, 예: `builtin:traffic_allow`) 또는
         *     `user:<Id>`(예: `user:my-firewall`).
         *      */
        TemplateRef: string;
        /** @description 개수. 모르면 `null` (0이 아니다, common.yaml §6). */
        Count: number | null;
        /** @description 초당 값. 모르면 `null`. */
        Rate: number | null;
        /** @description 바이트. 모르면 `null`. */
        Bytes: number | null;
        /** @description 밀리초. 모르면 `null`. */
        Millis: number | null;
        WeightedString: {
            value: string;
            weight: number;
        };
        ToolInfo: {
            /** @description 도구 빌드 버전(git describe) */
            version: string;
            /** @description 바인딩 주소 (`127.0.0.1:8090`) */
            listen: string;
            /** @description 루프백 밖에서 받는가 */
            remote: boolean;
            /** @enum {string} */
            tls: "none" | "provided" | "self_signed";
            /** @description 허용 목록을 사람이 읽는 모양으로. 비어 있으면 루프백만 된다 */
            allow_targets: components["schemas"]["AllowRule"][];
            data_dir_writable: boolean;
            /** @description 저장 건수 대조용 질의 주소·토큰이 시작 옵션으로 들어왔는가(토큰 값은 주지 않는다) */
            query_configured?: boolean;
            /** @description 내장 템플릿의 원천 */
            builtin_schema: {
                /**
                 * @description `embedded`(바이너리에 넣은 log-schema.json) 또는 `file`(`--schema`)
                 * @enum {string}
                 */
                source?: "embedded" | "file";
                modules: number;
            };
            limits: components["schemas"]["Limits"];
        };
        AllowRule: {
            /** @enum {string} */
            kind: "cidr" | "host" | "host_port" | "cidr_port";
            /** @description `10.0.0.0/24`, `ingest.lab`, `192.0.2.10:5514`, `10.0.0.0/24:6514` */
            value: string;
        };
        /** @description 이 도구가 받는 상한. 화면이 입력 검증에 쓴다 */
        Limits: {
            /** @constant */
            max_body_bytes: 1048576;
            /** @constant */
            max_targets: 16;
            /** @constant */
            max_mix: 64;
            /** @constant */
            max_steps: 64;
            /** @constant */
            max_fields: 256;
            /** @constant */
            max_enum_values: 4096;
            /**
             * @description 목표 EPS 상한(대상 하나가 아니라 실행 전체)
             * @constant
             */
            max_eps: 10000000;
            /** @constant */
            max_preview_lines: 50;
        };
        Catalog: {
            /** @description 생성기 종류와 화면용 설명 */
            generators: {
                kind: components["schemas"]["GeneratorKind"];
                label: string;
            }[];
            formats: ("csv" | "leef" | "kv" | "json")[];
            headers: ("none" | "rfc5424" | "rfc3164")[];
            /** @description `dictionary` 생성기가 쓸 수 있는 사전. 값은 저장된 코드값(장비가 보내는 원본 값이 아니면 그렇다고 `note`) */
            dictionaries: {
                name: string;
                note?: string;
                values: {
                    code: string;
                    label?: string;
                }[];
            }[];
            /** @description `Scenario.counters.modules`에 쓸 수 있는 카운터·상태 모듈(B6). 없으면 카운터를 모르는 도구다 */
            counter_modules?: {
                key: string;
                label?: string;
                /** @description 장비 유형 이름(`device_types[].name`) */
                device_type: string;
                module_id?: number | null;
                /** @description 공격 일정의 시작·끝 줄 모듈(`Attack_Start`·`Attack_End`)이면 참 */
                attack?: boolean;
            }[];
            /** @description A8 이후 장비 유형(NGFW·IPS·DDOS·ATP·EPP·SYSTEM). 내장 템플릿의 모듈 목록도 이 유형만 담는다 */
            device_types: {
                code: number;
                name: string;
            }[];
        };
        /** @enum {string} */
        TargetProtocol: "udp" | "tcp" | "tls" | "http" | "https";
        /** 보낼 대상 */
        Target: {
            /** @description 저장한 대상의 ID. 만들 때 생략하면 도구가 정한다 */
            id?: components["schemas"]["Id"];
            name: string;
            protocol: components["schemas"]["TargetProtocol"];
            /** @description IP 또는 이름. 이름은 실행 시작 때 한 번 푼다 */
            host: string;
            port: number;
            /** @description 보내는 쪽 주소(바인딩). ingest가 송신 주소로 `device_id`를 정하므로, 실행 전용 장비를 만들 때 쓴다
             *     (위 "실행과 저장 데이터의 대응"). 이 기계에 있는 주소여야 한다. 생략하면 운영체제가 고른다.
             *      */
            source_ip?: string | null;
            /**
             * @description TCP·TLS 프레이밍 (RFC 6587 §3.4.1 octet-counting / §3.4.2 줄바꿈)
             * @default octet
             * @enum {string}
             */
            tcp_framing?: "octet" | "newline";
            tls?: {
                /** @description 데이터 디렉터리 `certs/` 안의 파일 이름. 검증을 끄는 옵션은 없다(docs/coding-rules.md §3.6) */
                ca_file?: string;
                server_name?: string;
            } | null;
            http?: {
                /** @default /api/v1/ingest/raw */
                path?: string;
                /** @default false */
                gzip?: boolean;
                max_request_bytes?: number;
                max_lines?: number;
            } | null;
            /**
             * @description 이 대상으로 보내는 워커 수. UDP는 1을 권한다(B1 §3)
             * @default 1
             */
            workers?: number;
            /**
             * @description 대상이 여럿일 때 전체 EPS를 나누는 상대 비율
             * @default 1
             */
            weight?: number;
        };
        SavedTarget: {
            target: components["schemas"]["Target"];
            /** @description `true`면 지금 허용 목록으로 보낼 수 있다. 이름은 이 응답 때 푼 결과로 판정한다(실행 때 다시 본다) */
            allowed: boolean;
            denied_reason?: string | null;
        };
        TargetCheck: {
            /** @enum {string} */
            result: "ok" | "refused" | "timeout" | "tls_error" | "dns_error" | "not_allowed" | "unknown";
            /** @description 푼 주소 */
            resolved: string[];
            took_ms?: components["schemas"]["Millis"];
            detail?: string | null;
        };
        TemplateSummary: {
            id: components["schemas"]["TemplateRef"];
            name: string;
            /** @enum {string} */
            source: "builtin" | "user";
            based_on?: components["schemas"]["TemplateRef"] | null;
            device_type?: string | null;
            module_id?: number | null;
            /** @enum {string} */
            format: "csv" | "leef" | "kv" | "json";
            /** @enum {string} */
            header: "none" | "rfc5424" | "rfc3164";
            field_count: number;
            updated_at?: components["schemas"]["Timestamp"] | null;
        };
        /**
         * 로그 템플릿
         * @description 로그 한 종류의 모양과 필드별 생성기. 내장(`builtin:`)은 log-schema.json에서 만든 것이고 읽기 전용이다.
         *     고치려면 `based_on`에 내장 ID를 적고 `user:` ID로 저장한다(log-schema.json은 바뀌지 않는다).
         *
         *     **컴파일 규칙:** 시작 때 필드마다 "바이트를 덧붙이는 함수"와 값 풀을 한 번 만든다. 생성 중에는
         *     할당·정규식·맵 조회를 하지 않는다(AGENTS.md §5.6). 그래서 문자열 생성기의 고유값은 미리 만든
         *     풀에서 고르고(`cardinality`), 패턴은 정규식이 아니라 아래 문자 규칙으로 컴파일한다.
         *
         */
        Template: {
            id: components["schemas"]["TemplateRef"];
            name: string;
            description?: string;
            based_on?: components["schemas"]["TemplateRef"] | null;
            /** @description 장비 유형 이름(Catalog.device_types의 `name`). 표시·분류용이고 생성 결과에 넣지 않는다 */
            device_type?: string | null;
            /** @description 이 템플릿이 흉내 내는 모듈의 코드(module-id 대장). 저장 건수 대조에서 모듈별로 맞출 때 쓴다.
             *     새 유형이면 `null`(대조 대상 아님).
             *      */
            module_id?: number | null;
            format: components["schemas"]["LineFormat"];
            header?: components["schemas"]["SyslogHeader"];
            fields: components["schemas"]["TemplateField"][];
            /** @description 응답에만 있다(요청에 있으면 무시) */
            updated_at?: components["schemas"]["Timestamp"] | null;
        };
        /** 줄 형식 */
        LineFormat: {
            /**
             * @description | 값 | 모양 |
             *     |---|---|
             *     | `csv` | 값을 `delimiter`로 잇는다. 이름은 쓰지 않는다. 값에 구분자가 있으면 `quote`로 감싼다(없으면 구분자를 `_`로 바꾼다) |
             *     | `leef` | `LEEF:<version>|vendor|product|version|event_id|` + 속성(`name=value`)을 `delimiter`(기본 Tab)로 |
             *     | `kv` | `name<kv_separator>value`를 `delimiter`(기본 공백)로. 값에 구분자·공백이 있으면 `quote`로 감싼다 |
             *     | `json` | 한 줄 JSON 객체. 문자열은 JSON 이스케이프. `number` 표시 필드는 따옴표 없이 |
             *
             * @enum {string}
             */
            kind: "csv" | "leef" | "kv" | "json";
            /** @description 한 바이트 또는 `\t`. csv 기본 `,`, leef 기본 Tab, kv 기본 공백 */
            delimiter?: string;
            /** @description 값 감싸기 문자. 빈 문자열이면 감싸지 않는다 */
            quote?: string;
            /** @default = */
            kv_separator?: string;
            leef?: {
                /**
                 * @default 2.0
                 * @enum {string}
                 */
                version?: "1.0" | "2.0";
                vendor?: string;
                product?: string;
                product_version?: string;
                /** @description 고정값. 필드 값으로 바꾸려면 `event_id_field` */
                event_id?: string;
                /** @description 이 필드의 값을 LEEF 머리의 event_id로 쓴다 */
                event_id_field?: string | null;
            } | null;
            /**
             * @description kv·leef·json에서 빈 값 필드를 빼는가
             * @default false
             */
            omit_empty?: boolean;
        };
        /** Syslog 헤더 */
        SyslogHeader: {
            /**
             * @description `rfc5424`: `<PRI>1 TIMESTAMP HOST APP PROCID MSGID - `, `rfc3164`: `<PRI>Mmm dd hh:mm:ss HOST TAG: `, `none`: 헤더 없음
             * @enum {string}
             */
            kind: "none" | "rfc5424" | "rfc3164";
            /** @default 16 */
            facility?: number;
            /** @default 6 */
            severity?: number;
            /** @description 고정 HOSTNAME. `hostname_field`가 있으면 그것을 쓴다. 둘 다 없으면 NILVALUE(`-`) */
            hostname?: string;
            /** @description 이 필드의 값을 HOSTNAME으로 쓴다(장비 이름 필드와 맞추려고) */
            hostname_field?: string | null;
            app_name?: string;
            msgid?: string;
        };
        TemplateField: {
            /** @description 필드 이름. kv·leef·json에서는 키로 쓰고 csv에서는 표시용이다 */
            name: string;
            /**
             * @description json에서 따옴표를 붙일지 정한다
             * @default string
             * @enum {string}
             */
            value_type?: "string" | "number" | "boolean";
            generator: components["schemas"]["Generator"];
        };
        /** @enum {string} */
        GeneratorKind: "fixed" | "enum" | "int_range" | "float_range" | "sequence" | "ip" | "port" | "timestamp" | "uuid" | "pattern" | "charset" | "dictionary" | "ref";
        /**
         * 필드 생성기
         * @description 모든 무작위는 실행의 `seed`에서 워커마다 갈라진 난수원을 쓴다. 같은 seed·같은 워커 수면 같은 값이다
         *     (`timestamp`의 `now` 제외). 통계용 난수라 암호학적 난수가 아니다(docs/coding-rules.md §3.6).
         *
         */
        Generator: components["schemas"]["GenFixed"] | components["schemas"]["GenEnum"] | components["schemas"]["GenIntRange"] | components["schemas"]["GenFloatRange"] | components["schemas"]["GenSequence"] | components["schemas"]["GenIP"] | components["schemas"]["GenPort"] | components["schemas"]["GenTimestamp"] | components["schemas"]["GenUUID"] | components["schemas"]["GenPattern"] | components["schemas"]["GenCharset"] | components["schemas"]["GenDictionary"] | components["schemas"]["GenRef"];
        /**
         * @description 풀에서 고르는 방식. `zipf`는 앞쪽 소수에 몰린다(`zipf_s` > 1)
         * @default uniform
         * @enum {string}
         */
        Distribution: "uniform" | "zipf";
        GenFixed: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "fixed";
            value: string;
        };
        /** 가중치 목록 */
        GenEnum: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "enum";
            values: components["schemas"]["WeightedString"][];
            /** @description 같은 `group`의 필드는 한 이벤트 안에서 같은 색인을 쓴다(GenIP.group 참고). 무리 안에서는 색인 i에 값 하나가 붙는다(시작 때 가중치로 정한다) */
            group?: string | null;
        };
        GenIntRange: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "int_range";
            min: number;
            /** @description 포함. `min` 이상이어야 한다 */
            max: number;
            distribution?: components["schemas"]["Distribution"];
            /** @default 1.2 */
            zipf_s?: number;
        };
        GenFloatRange: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "float_range";
            min: number;
            max: number;
            /** @default 2 */
            decimals?: number;
        };
        /**
         * 순번
         * @description 워커마다 따로 센다(워커 사이 잠금 없음). 워커가 여럿이면 `start`에 워커 번호 × `stride`를 더해 겹치지 않게 한다
         */
        GenSequence: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "sequence";
            /** @default 1 */
            start?: number;
            /** @default 1 */
            step?: number;
            /**
             * @description 워커 사이 간격. 0이면 겹쳐도 된다
             * @default 1000000000
             */
            stride?: number;
            /** @description 이 값을 넘으면 `start`로 돌아간다. 생략하면 돌지 않는다 */
            wrap_at?: number | null;
            /**
             * @description 앞을 0으로 채운 자릿수
             * @default 0
             */
            pad?: number;
        };
        /**
         * IP 주소
         * @description `cidr` 안에서 `cardinality`개 주소를 시작 때 골라 풀을 만들고, 매 이벤트 `distribution`으로 고른다.
         *     IPv4·IPv6는 `cidr`이 정한다. `cidr`을 생략하면 예약 대역(RFC 5737·6598·1918, IPv6는 RFC 3849
         *     `2001:db8::/32`)만 쓴다 — 실제 고객 주소처럼 보이지 않게(AGENTS.md §8).
         *
         */
        GenIP: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "ip";
            cidr?: string[];
            /** @default 1000 */
            cardinality?: number;
            distribution?: components["schemas"]["Distribution"];
            /** @default 1.2 */
            zipf_s?: number;
            /** @description 같은 `group` 이름을 가진 필드(예: 출발지 IP와 출발지 국가)는 한 이벤트 안에서 **같은 색인**을 쓴다.
             *     국가·주소가 서로 맞아야 통계가 의미 있다(gen의 기존 동작).
             *     무리의 색인 범위와 분포는 무리에서 **처음 나온 `ip`의 `cardinality`·`distribution`**이 정한다(`ip`가 없으면 처음 나온 구성원의 `cardinality`, 그것도 없으면 값 목록 길이).
             *      */
            group?: string | null;
        };
        GenPort: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "port";
            /** @description 자주 나오는 포트와 비율 */
            values?: {
                port: number;
                weight: number;
            }[];
            /**
             * @description 이 비율만큼은 `random_min`~`random_max`에서 고르게 고른다(임시 포트)
             * @default 0
             */
            random_ratio?: number;
            /** @default 1024 */
            random_min?: number;
            /** @default 65535 */
            random_max?: number;
        };
        /** 시각 */
        GenTimestamp: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "timestamp";
            /**
             * @description | 값 | 뜻 |
             *     |---|---|
             *     | `event` | 이벤트 시각. 실시간이면 지금, 시나리오가 과거 구간(`time_range`)이면 그 구간에 고르게 편 시각. 한 이벤트의 모든 `event` 필드가 같은 값이다 |
             *     | `range` | 이 필드만 `start`~`end`에서 고르게 |
             *
             * @default event
             * @enum {string}
             */
            source?: "event" | "range";
            start?: components["schemas"]["Timestamp"] | null;
            end?: components["schemas"]["Timestamp"] | null;
            /**
             * @description 이벤트 시각에 더하는 고정 차이(음수 가능). 시작·끝 시각 쌍을 만들 때
             * @default 0
             */
            offset_ms?: number;
            /**
             * @description 0~이 값 사이를 더하거나 뺀다(장비 시계 흔들림)
             * @default 0
             */
            jitter_ms?: number;
            /**
             * @description | 값 | 예 |
             *     |---|---|
             *     | `rfc3339` | `2026-12-06T09:30:00Z` |
             *     | `rfc3339_ms` | `2026-12-06T09:30:00.123Z` |
             *     | `epoch_s` / `epoch_ms` | `1796549400` / `1796549400123` |
             *     | `custom` | `pattern`의 토큰: `yyyy MM dd HH mm ss SSS`, 그 밖의 문자는 그대로. 시작 때 덧붙이기 단계로 컴파일한다 |
             *
             * @enum {string}
             */
            layout: "rfc3339" | "rfc3339_ms" | "epoch_s" | "epoch_ms" | "custom";
            pattern?: string;
            /**
             * @description `custom`·`rfc3339*`의 시간대. 기본 UTC
             * @default 0
             */
            utc_offset_minutes?: number;
        };
        /** @description 버전 4 모양. 실행 난수원에서 만들어 재현된다(고유성 보장용이 아니다) */
        GenUUID: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "uuid";
            /** @default false */
            upper?: boolean;
        };
        /**
         * 문자 패턴
         * @description 정규식이 아니다. 한 글자씩: `#` 숫자, `?` 소문자, `^` 대문자, `*` 영숫자, `\`는 다음 글자를 그대로.
         *     그 밖의 글자는 그대로 쓴다. 예: `host-###.example.com`, `USR^^##`.
         *     `cardinality`가 있으면 그 수만큼 미리 만든 풀에서 고른다(사용자 이름처럼 반복되는 값).
         *
         */
        GenPattern: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "pattern";
            pattern: string;
            cardinality?: number | null;
            distribution?: components["schemas"]["Distribution"];
            /** @default 1.2 */
            zipf_s?: number;
            /** @description 같은 `group`의 필드는 한 이벤트 안에서 같은 색인을 쓴다(GenIP.group 참고). 무리 안에서는 색인 i에 값 하나가 붙는다(시작 때 가중치로 정한다) */
            group?: string | null;
        };
        /** 문자 집합 + 길이 */
        GenCharset: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "charset";
            /**
             * @default alnum
             * @enum {string}
             */
            charset?: "alnum" | "alpha" | "lower" | "upper" | "digits" | "hex" | "custom";
            /** @description `custom`일 때 쓸 글자(ASCII 인쇄 가능 문자만) */
            chars?: string;
            min_length: number;
            max_length: number;
            cardinality?: number | null;
            distribution?: components["schemas"]["Distribution"];
            /** @description 같은 `group`의 필드는 한 이벤트 안에서 같은 색인을 쓴다(GenIP.group 참고). 무리 안에서는 색인 i에 값 하나가 붙는다(시작 때 가중치로 정한다) */
            group?: string | null;
        };
        /**
         * 스키마 사전의 값
         * @description `Catalog.dictionaries`의 이름(action, severity, proto, direction 등). `weights`로 코드별 비율을 줄 수 있다(없으면 고르게)
         */
        GenDictionary: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "dictionary";
            name: string;
            /**
             * @description 코드값을 쓸지 라벨을 쓸지
             * @default code
             * @enum {string}
             */
            emit?: "code" | "label";
            weights?: components["schemas"]["WeightedString"][];
        };
        /**
         * 다른 필드 값 복사
         * @description 같은 이벤트의 앞선 필드 값을 그대로 쓴다. 뒤의 필드나 자기 자신을 가리키면 컴파일 오류다(순환 방지)
         */
        GenRef: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "ref";
            field: string;
        };
        PreviewRequest: {
            template: components["schemas"]["Template"];
            seed?: number | null;
            /** @default 10 */
            count?: number;
        };
        PreviewResult: {
            seed: number;
            /** @description 만든 줄. 화면은 글자로만 보인다(HTML로 해석하지 않는다) */
            lines: string[];
            avg_bytes?: number;
            warnings?: string[];
        };
        TemplateBundle: {
            /** @constant */
            format_version: 1;
            exported_at?: components["schemas"]["Timestamp"] | null;
            templates: components["schemas"]["Template"][];
        };
        ImportResult: {
            imported: components["schemas"]["TemplateRef"][];
            /** @description `on_conflict=rename`에서 바뀐 ID (원래 → 새) */
            renamed?: {
                [key: string]: components["schemas"]["TemplateRef"];
            };
            skipped: number;
        };
        /**
         * 시나리오 (화면과 CLI가 같은 파일을 쓴다)
         * @description `loggen run --scenario x.json`이 읽는 파일과 **같은 모양**이다. 모르는 필드는 거절한다(오타가 조용히
         *     묻히지 않게, B1과 같다). `templates`에 사용자 템플릿을 넣으면 파일 하나로 다른 기계에서 돈다 —
         *     같은 ID가 데이터 디렉터리에 있어도 파일 안의 것을 쓴다.
         *
         */
        Scenario: {
            /** @constant */
            format_version: 1;
            id?: components["schemas"]["Id"];
            name: string;
            description?: string;
            /** @description 생략하면 실행 때 정하고 실행 이력에 남긴다(재현하려면 그 값을 넣는다) */
            seed?: number | null;
            /** @description 저장한 대상의 ID 또는 대상 정의. 전체 EPS를 `weight`로 나눠 보낸다 */
            targets: (components["schemas"]["TargetByRef"] | components["schemas"]["Target"])[];
            mix: components["schemas"]["MixEntry"][];
            rate: components["schemas"]["RatePlan"];
            stop?: components["schemas"]["StopCondition"];
            /** @description 과거 구간 채우기. 있으면 `event` 시각을 이 구간에 고르게 편다(`stop.count` 필요). 없으면 실시간 */
            time_range?: {
                start: components["schemas"]["Timestamp"];
                end: components["schemas"]["Timestamp"];
            } | null;
            counters?: components["schemas"]["CounterPlan"];
            options?: components["schemas"]["RunOptions"];
            verify?: components["schemas"]["VerifySpec"];
            /** @description 시나리오와 함께 들고 다니는 사용자 템플릿 */
            templates?: components["schemas"]["Template"][];
        };
        TargetByRef: {
            target_id: components["schemas"]["Id"];
            /** @default 1 */
            weight?: number;
        };
        MixEntry: {
            template: components["schemas"]["TemplateRef"];
            /** @description 상대 비율 */
            weight: number;
            /** @description 이 시나리오에서만 바꿀 필드 생성기(필드 이름 → 생성기). 템플릿을 복제하지 않고 분포만 바꿀 때 쓴다
             *     (예: 출발지 IP 카디널리티만 5만으로).
             *      */
            overrides?: {
                [key: string]: components["schemas"]["Generator"];
            };
        };
        /** 속도 계획 */
        RatePlan: components["schemas"]["RateConstant"] | components["schemas"]["RateSteps"] | components["schemas"]["RateUnlimited"];
        RateConstant: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            mode: "constant";
            eps: number;
            /** @description 한 번에 몰아 보낼 수 있는 건수(토큰 버킷 깊이). 생략하면 배치 크기 */
            burst?: number | null;
        };
        /**
         * 단계 부하
         * @description 예: 5천 → 1만 → 2만 EPS를 단계마다 N분. 단계는 자동으로 넘어간다. 단계마다 달성 EPS·오류·재연결이
         *     실행 이력의 `steps`에 따로 남는다. 마지막 단계가 끝나면 실행이 끝난다(`stop`이 먼저 오면 그때).
         *
         */
        RateSteps: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            mode: "steps";
            steps: {
                eps: number;
                duration_seconds: number;
                label?: string;
            }[];
            /**
             * @description 첫 단계 앞에 이만큼 첫 단계 EPS로 보내고 결과에서 뺀다(연결·캐시 데우기)
             * @default 0
             */
            warmup_seconds?: number;
        };
        /** @description 제한 없음(상한 측정). 다른 흐름과 같은 시간에 돌리지 않는다(AGENTS.md §6) */
        RateUnlimited: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            mode: "unlimited";
        };
        /**
         * 카운터·상태 로그 (B6)
         * @description `loggen counters`(B5)와 같은 생성기를 시나리오 안에서 돌린다. 장비 유형마다 `devices`대, 장비마다 존(인터페이스)
         *     `zones`개의 카운터·상태 줄을 **구간(`interval_seconds`)마다 한 묶음**으로 만든다. 칸끼리 맞고(합계 = 합, 받음 = 통과 + 차단),
         *     공격 구간(`attacks`)에는 그 존의 인바운드와 차단이 솟는다.
         *
         *     | 실행 | 동작 |
         *     |---|---|
         *     | 실시간(`time_range` 없음) | 벽시계 구간 경계마다 한 구간을 보낸다. 실행이 끝나면(정지·`stop`·마지막 단계) 함께 멈춘다 |
         *     | 과거 구간(`time_range`) | 실행을 시작할 때 `(start, end]`의 구간 전부를 기다리지 않고 보낸다. 이벤트 송신과 따로 돈다 |
         *
         *     - 카운터 줄은 이벤트 속도(`rate`)·`stop.count`에 들지 않는다. 이벤트 부하 경로(워커·토큰 버킷)와 **따로 연결 하나**로
         *       보낸다 — 카운터를 켜도 이벤트 부하의 EPS가 바뀌지 않는다.
         *     - 보낼 곳은 `targets[target_index]`다(그 대상의 `source_ip`로 보낸다 — ingest는 DDOS 장비를 송신 주소로 알아본다).
         *       `target_by_ref`면 저장한 대상을 쓴다.
         *     - 장비 이름은 `<유형>-01`부터(B4 씨앗 장비와 같다). 모듈이 정하는 장비 유형만 만든다.
         *     - 생략한 칸은 `loggen counters`의 기본값이다. 공격은 `attacks`가 있을 때만 만든다(없거나 `null`이면 공격 없음).
         *
         */
        CounterPlan: {
            /**
             * @description 카운터 줄을 보낼 `targets[]`의 번호(0부터). 목록 밖이면 점검 오류
             * @default 0
             */
            target_index?: number;
            /** @description 카운터 모듈 키(`Catalog.counter_modules[].key`). 생략하면 전부 */
            modules?: string[];
            /**
             * @description 장비 유형마다 만들 장비 수
             * @default 1
             */
            devices?: number;
            /**
             * @description 장비 하나의 존(DDOS)·인터페이스(NGFW·IPS) 수
             * @default 4
             */
            zones?: number;
            /**
             * @description 송출 주기이자 카운터 한 줄이 덮는 구간. security-content.md §5.4의 "10초에 한 줄"
             * @default 10
             */
            interval_seconds?: number;
            /**
             * @description `delta_time` 칸의 단위(로그 정의의 설명과 예시가 달라 어플라이언스에서 확인할 값, B5 결정 5)
             * @default s
             * @enum {string}
             */
            delta_unit?: "s" | "ms";
            /**
             * @description 존 하나의 평상시 인바운드 bit/s. 존·장비·시각마다 흔든다
             * @default 200000000
             */
            base_bps?: number;
            attacks?: components["schemas"]["AttackPlan"];
        } | null;
        /**
         * 공격 일정
         * @description `Attack_Start`·`Attack_End` 모듈이 있는 장비 유형(DDOS)에만 생긴다. 장비마다 한 번에 하나, 시작 간격은 평균
         *     `every_seconds`(지수 분포), 길이는 `min_seconds`~`max_seconds`. 공격 중 존 하나·프로토콜 하나의 인바운드가 `factor`배가
         *     되고 대부분 차단된다. 같은 `seed`면 같은 일정이다.
         *
         */
        AttackPlan: {
            /** @description 장비 하나의 평균 공격 간격 */
            every_seconds: number;
            /** @default 120 */
            min_seconds?: number;
            /**
             * @description `min_seconds` 이상
             * @default 360
             */
            max_seconds?: number;
            /**
             * @description 공격 중 그 존 인바운드 트래픽의 배수
             * @default 8
             */
            factor?: number;
        } | null;
        /** @description 먼저 닿는 쪽에서 멈춘다. `rate.mode`가 `steps`면 생략해도 된다 */
        StopCondition: {
            duration_seconds?: number | null;
            count?: number | null;
        } | null;
        RunOptions: {
            /** @default 256 */
            batch_size?: number;
            /**
             * @description 줄 끝 순번·시각 꼬리표(B1). logsink로 유실·지연을 잴 때만. 파서를 시험할 때는 끈다
             * @default false
             */
            probe_trailer?: boolean;
            /**
             * @description 모든 템플릿의 Syslog 헤더 종류를 이것으로(대상 리스너에 맞출 때). `null`이면 템플릿대로
             * @enum {string|null}
             */
            header_override?: "none" | "rfc5424" | "rfc3164" | null;
        } | null;
        /** 저장 건수 대조 설정 */
        VerifySpec: {
            /** @default false */
            enabled?: boolean;
            query?: {
                /** @description 제품 server 주소(`https://server.lab:8443`). 허용 목록 검사를 받는다. 생략하면 `--query-url` */
                base_url?: string | null;
                /** @description data-query.yaml의 `engine`. 생략하면 server 기본 */
                engine?: string | null;
                /** @description 요청 본문에서만 받는다. **저장·기록하지 않고** 시나리오 파일로 내보내지 않는다 */
                token?: string | null;
                tls_ca_file?: string | null;
            };
            /** @description 이 실행이 쓰는 device_id(대상의 `source_ip`를 ingest에 등록한 값). 비우면 대조하지 않는다 — 모든 장비를 세면 다른 트래픽이 섞인다 */
            device_ids?: number[];
            /**
             * @default recv_time
             * @enum {string}
             */
            time_field?: "recv_time" | "event_time";
            /**
             * @description 실행이 끝난 뒤 저장이 따라잡기를 기다리는 시간(구간 끝에도 더한다)
             * @default 30
             */
            grace_seconds?: number;
            /**
             * @description 모듈별로도 맞춰 본다(`group_by module_id`)
             * @default true
             */
            by_module?: boolean;
        } | null;
        StoredCountResult: {
            /**
             * @description | 값 | 뜻 |
             *     |---|---|
             *     | `match` | 저장 = 보낸 수 |
             *     | `loss` | 저장 < 보낸 수 (`loss_ratio`) |
             *     | `contaminated` | 저장 > 보낸 수. 같은 장비·구간에 다른 트래픽이 있었거나 재전송 중복(at-least-once) |
             *     | `partial` | 일부 모듈만 셀 수 있었다(새 로그 유형·사용자 템플릿은 `not_comparable`) |
             *     | `unverifiable` | 이 실행의 레코드를 가려낼 수 없다(`unverifiable_reason`). **유실로 보고하지 않는다** |
             *
             * @enum {string}
             */
            verdict: "match" | "loss" | "contaminated" | "partial" | "unverifiable";
            /**
             * @description `verdict`가 `unverifiable`일 때만. 위 표
             * @enum {string|null}
             */
            unverifiable_reason?: "no_device_ids" | "sender_unregistered" | "no_records" | null;
            /** @description 같은 구간에 저장된 `device_id = 0`(미등록 장비) 레코드 수. 등록 누락을 알리는 단서다 */
            unregistered_in_window?: components["schemas"]["Count"];
            /** @description 실행 전용 장비로 등록해야 할 송신 주소와 등록 방법(화면이 그대로 보여 준다) */
            registration?: {
                /** @description 대상별 `source_ip`(없으면 운영체제가 고른 실제 송신 주소) */
                source_ips?: string[];
                device_ids?: number[];
                /** @description 사람이 읽는 등록 단계(ingest 설정의 `devices[]` 예시 포함) */
                steps?: string[];
            } | null;
            /** @description 끝까지 나간 건수(TCP·TLS는 프레임 단위, HTTP는 `accepted`, UDP는 보낸 데이터그램) */
            sent: number;
            stored: components["schemas"]["Count"];
            /** @description 1 − stored / sent. 모르면 `null` */
            loss_ratio?: number | null;
            time_range: components["schemas"]["TimeRange"];
            engine?: string | null;
            query_took_ms?: components["schemas"]["Millis"];
            by_module?: {
                template: components["schemas"]["TemplateRef"];
                module_id?: number | null;
                sent: number;
                stored?: components["schemas"]["Count"];
                not_comparable?: boolean;
            }[];
            notes?: string[];
            checked_at: components["schemas"]["Timestamp"];
        };
        StartRunRequest: {
            scenario: components["schemas"]["Scenario"];
        } | {
            scenario_id: components["schemas"]["Id"];
        };
        ScenarioSummary: {
            id: components["schemas"]["Id"];
            name: string;
            /** @enum {string} */
            rate_mode: "constant" | "steps" | "unlimited";
            targets: number;
            mix: number;
            /** @description 단계·지속 시간으로 정해지면 그 합. 건수로 끝나면 `null` */
            planned_seconds?: number | null;
            updated_at?: components["schemas"]["Timestamp"] | null;
        };
        ScenarioValidation: {
            ok: boolean;
            /** @description 실행을 막는 문제(허용 목록 밖, 컴파일 실패, 없는 템플릿·대상). common.yaml `ProblemItem` 모양 */
            errors: components["schemas"]["ProblemItem"][];
            /** @description 돌기는 하지만 결과 해석에 주의할 것(UDP 워커 1개 40만 EPS 초과, 워커 1개로 목표 EPS 달성이 어려움, probe_trailer + 파서 대상 등) */
            warnings: string[];
            /** @description 단계별 시작 초·EPS */
            timeline?: {
                at_seconds: number;
                eps: number | null;
                label?: string | null;
            }[];
            planned_events?: components["schemas"]["Count"];
            /** @description 템플릿 표본 평균 크기로 어림한 값 */
            planned_bytes?: components["schemas"]["Bytes"];
            /** @description `counters`가 있으면 구간 하나의 최대 카운터 줄 수(공격 시작·끝 줄 포함 — 평소 구간은 그보다 적다). 없으면 `null` */
            counter_lines_per_tick?: number | null;
            /** @description 시나리오에 없으면 이번 점검이 고른 값(실행 때 다시 고른다) */
            seed?: number;
        };
        /**
         * @description | 값 | 뜻 |
         *     |---|---|
         *     | `idle` | 실행 없음 |
         *     | `starting` | 이름 풀기·연결·컴파일 중 |
         *     | `running` | 보내는 중 |
         *     | `stopping` | 정지 요청 또는 끝 조건 도달, 남은 배치 마무리 중 |
         *     | `finished` | 끝남(이력에 저장됨). 다음 조회부터 `idle` |
         *     | `error` | 실패로 끝남. `error`에 이유 |
         *
         * @enum {string}
         */
        RunState: "idle" | "starting" | "running" | "stopping" | "finished" | "error";
        /**
         * @description 대상별 연결 상태. UDP는 연결이 없어 `n/a`.
         *     `reconnecting`은 끊겨서 다시 붙는 중, `down`은 상한을 넘겨 배치를 포기하는 중(B1의 실패 규칙).
         *
         * @enum {string}
         */
        ConnState: "connecting" | "connected" | "reconnecting" | "down" | "backoff" | "n/a";
        /** 지금 실행의 실시간 상태 */
        RunStatus: {
            state: components["schemas"]["RunState"];
            /** @description 마지막 표본 번호. 다음 조회의 `since_seq`로 준다 */
            seq: number;
            run_id?: components["schemas"]["Id"] | null;
            scenario_name?: string | null;
            seed?: number | null;
            started_at?: components["schemas"]["Timestamp"] | null;
            elapsed_seconds?: number | null;
            planned_seconds?: number | null;
            /** @description 단계 부하에서 지금 단계. 아니면 `null` */
            step?: {
                index: number;
                count: number;
                eps: number;
                label?: string | null;
                remaining_seconds?: number | null;
                warmup?: boolean;
            } | null;
            /** @description 지금 목표(제한 없음이면 `null`) */
            target_eps?: components["schemas"]["Count"];
            totals?: components["schemas"]["RunCounters"];
            targets?: components["schemas"]["TargetStatus"][];
            modules?: components["schemas"]["ModuleStatus"][];
            counters?: components["schemas"]["CounterStatus"];
            /** @description 1초 표본(최근 300개까지, `since_seq` 뒤의 것만) */
            samples?: components["schemas"]["RunSample"][];
            error?: string | null;
        };
        /**
         * 카운터 줄 송신 (B6)
         * @description `Scenario.counters`가 있을 때만. 없으면 `null`. 이벤트 수치(`totals`)와 따로 센다
         */
        CounterStatus: {
            /** @description 보낸 구간 수 */
            ticks: components["schemas"]["Count"];
            sent_lines: components["schemas"]["Count"];
            sent_bytes: components["schemas"]["Bytes"];
            /** @description 보내지 못한 구간(배치) 수 */
            send_errors: components["schemas"]["Count"];
            attacks_started: components["schemas"]["Count"];
            /** @description 마지막으로 보낸 구간의 시각(줄에 적힌 시각) */
            last_tick_at?: components["schemas"]["Timestamp"] | null;
            /** @description 보낸 대상 이름 */
            target?: string | null;
        } | null;
        /** @description 누적값. 실행 시작부터 */
        RunCounters: {
            /** @description 직전 1초 동안 끝까지 나간 건수 */
            eps: components["schemas"]["Rate"];
            sent_events: components["schemas"]["Count"];
            sent_bytes: components["schemas"]["Bytes"];
            /** @description 포기한 배치 수(B1 `send_errors_total`과 같은 뜻) */
            send_errors: components["schemas"]["Count"];
            /** @description 끝내 보내지 못한 이벤트 수 */
            failed_events?: components["schemas"]["Count"];
            /** @description 목표 일정보다 뒤처진 건수(생성기·전송이 목표를 못 따라감). 제한 없음이면 `null` */
            behind_events?: components["schemas"]["Count"];
        };
        TargetStatus: {
            name: string;
            protocol: components["schemas"]["TargetProtocol"];
            /** @description 실제로 연결한 주소(푼 IP:포트) */
            address: string;
            conn_state: components["schemas"]["ConnState"];
            /** @description 워커별 연결 중 열린 수 */
            connections?: number | null;
            eps: components["schemas"]["Rate"];
            sent_events: components["schemas"]["Count"];
            sent_bytes?: components["schemas"]["Bytes"];
            send_errors?: components["schemas"]["Count"];
            /** @description TCP·TLS 재연결 성공 수. 그 밖은 `null` */
            reconnects?: components["schemas"]["Count"];
            truncated_frames?: components["schemas"]["Count"];
            slow_writes?: components["schemas"]["Count"];
            /** @description HTTP 재시도 버퍼에 쌓인 바이트. HTTP가 아니면 `null` */
            retry_buffer_bytes?: components["schemas"]["Bytes"];
            retry_buffer_dropped?: components["schemas"]["Count"];
            /** @description 이 대상 몫으로 만들었지만 아직 나가지 않은 이벤트(보내던 배치 + 재시도 버퍼) */
            backlog_events?: components["schemas"]["Count"];
            /** @description HTTP 응답에서 읽은 값. HTTP가 아니면 `null` */
            http?: {
                accepted?: components["schemas"]["Count"];
                rejected?: components["schemas"]["Count"];
                rejected_by_reason?: {
                    [key: string]: number;
                };
                backpressure?: components["schemas"]["Count"];
                /** @description 요청 왕복. 직전 10초 창 */
                latency_p50_ms?: components["schemas"]["Millis"];
                latency_p99_ms?: components["schemas"]["Millis"];
            } | null;
        };
        /** @description 템플릿(모듈)별 보낸 수. 워커가 배치마다 템플릿별 카운터를 더한다(이벤트마다 원자 연산 없음) */
        ModuleStatus: {
            template: components["schemas"]["TemplateRef"];
            module_id?: number | null;
            sent_events: components["schemas"]["Count"];
            eps?: components["schemas"]["Rate"];
        };
        RunSample: {
            seq: number;
            t: components["schemas"]["Timestamp"];
            eps: components["schemas"]["Rate"];
            target_eps?: components["schemas"]["Count"];
            /** @description 이 1초 동안 새로 생긴 전송 실패(배치) */
            errors?: components["schemas"]["Count"];
            reconnects?: components["schemas"]["Count"];
            /** @description `targets[]`와 같은 순서 */
            by_target_eps?: components["schemas"]["Rate"][];
        };
        RunSummary: {
            run_id: components["schemas"]["Id"];
            scenario_name: string;
            /** @enum {string} */
            state: "finished" | "error" | "stopped";
            started_at: components["schemas"]["Timestamp"];
            ended_at?: components["schemas"]["Timestamp"] | null;
            sent_events?: components["schemas"]["Count"];
            avg_eps?: components["schemas"]["Rate"];
            send_errors?: components["schemas"]["Count"];
            /**
             * @description 저장 건수 대조를 했으면 그 결과
             * @enum {string|null}
             */
            verdict?: "match" | "loss" | "contaminated" | "partial" | "unverifiable" | null;
        };
        /** 끝난 실행의 전체 결과 */
        RunRecord: {
            summary: components["schemas"]["RunSummary"];
            /** @description 실행한 시나리오 그대로(사용자 템플릿을 넣은 모양). 이것만으로 다시 돌릴 수 있다. 질의 토큰은 빠진다 */
            scenario: components["schemas"]["Scenario"];
            seed: number;
            tool_version?: string;
            totals: components["schemas"]["RunCounters"];
            targets: components["schemas"]["TargetStatus"][];
            modules: components["schemas"]["ModuleStatus"][];
            counters?: components["schemas"]["CounterStatus"];
            /** @description 단계 부하의 단계별 결과 */
            steps?: {
                index: number;
                label?: string | null;
                /** @description 목표 */
                eps: number;
                duration_seconds: number;
                avg_eps?: components["schemas"]["Rate"];
                /** @description 1초 표본 중 가장 낮은 값(처음 1초 제외) */
                min_eps?: components["schemas"]["Rate"];
                sent_events?: components["schemas"]["Count"];
                send_errors?: components["schemas"]["Count"];
                reconnects?: components["schemas"]["Count"];
            }[];
            rate_changes?: {
                at: components["schemas"]["Timestamp"];
                eps: number;
            }[];
            /** @description 1초 표본 전체(최대 86,400개 — 하루를 넘는 실행은 10초 평균으로 줄여 저장) */
            samples?: components["schemas"]["RunSample"][];
            stored?: components["schemas"]["StoredCountResult"] | null;
            error?: string | null;
        };
        /** 세부 오류 한 건 */
        ProblemItem: {
            /** @description 사람이 읽는 이유. */
            reason: string;
            /**
             * @description 요청 본문 안의 위치 (RFC 6901 JSON Pointer).
             * @example /ir/filter/nodes/1/value
             */
            pointer?: string;
            /** @description 문제가 된 필드 이름. */
            field?: string;
            /** @description DSL 문자열의 줄 번호. 1부터 센다. */
            line?: number;
            /** @description DSL 문자열의 열 번호. 1부터 센다. H1의 파싱 오류가 이 값을 채운다. */
            column?: number;
            /** @description 문제가 된 부분의 짧은 발췌. */
            snippet?: string;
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
            /**
             * Format: uri
             * @description 문제 유형 URN. 등록부는 info.description §1에 있다.
             * @default about:blank
             * @example urn:problem:data.query.time-range-required
             */
            type: string;
            /** @description 사람이 읽는 짧은 요약. 같은 `type`이면 같은 문장을 쓴다. */
            title: string;
            status: number;
            /** @description 이 요청에 한정된 설명. 내부 구조나 스택트레이스를 담지 않는다. */
            detail?: string;
            /** Format: uri-reference */
            instance?: string;
            /** @description 응답 헤더 `X-Request-Id`와 같은 값. */
            request_id?: string;
            /** @description 위치가 있는 세부 오류. DSL 파싱 오류가 여기에 열 번호를 담는다. */
            errors?: components["schemas"]["ProblemItem"][];
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /** 페이지 정보 */
        PageInfo: {
            /** @description 다음 페이지 커서. 더 없으면 `null`이다. */
            next_cursor?: components["schemas"]["Cursor"] | null;
            has_more: boolean;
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
    };
    responses: {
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
    };
    parameters: {
        TargetId: components["schemas"]["Id"];
        TemplateId: components["schemas"]["TemplateRef"];
        ScenarioId: components["schemas"]["Id"];
        RunId: components["schemas"]["Id"];
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
        Limit: number;
        Cursor: components["schemas"]["Cursor"];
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
    getLoadgenInfo: {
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
            /** @description 정보 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ToolInfo"];
                };
            };
            401: components["responses"]["Unauthorized"];
            429: components["responses"]["TooManyRequests"];
        };
    };
    getLoadgenCatalog: {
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
            /** @description 목록 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Catalog"];
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    listTargets: {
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
            /** @description 목록. 각 대상에 허용 여부가 붙는다 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items: components["schemas"]["SavedTarget"][];
                    };
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    createTarget: {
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
                "application/json": components["schemas"]["Target"];
            };
        };
        responses: {
            /** @description 저장됨 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SavedTarget"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
        };
    };
    getTarget: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                targetId: components["parameters"]["TargetId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 대상 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SavedTarget"];
                };
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    replaceTarget: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                targetId: components["parameters"]["TargetId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["Target"];
            };
        };
        responses: {
            /** @description 고친 뒤 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SavedTarget"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
            413: components["responses"]["PayloadTooLarge"];
        };
    };
    deleteTarget: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                targetId: components["parameters"]["TargetId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지움 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    checkTarget: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                targetId: components["parameters"]["TargetId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 점검 결과 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["TargetCheck"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    listTemplates: {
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
            /** @description 목록 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items: components["schemas"]["TemplateSummary"][];
                    };
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    createTemplate: {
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
                "application/json": components["schemas"]["Template"];
            };
        };
        responses: {
            /** @description 저장됨 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Template"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getTemplate: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                templateId: components["parameters"]["TemplateId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 템플릿 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Template"];
                };
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    replaceTemplate: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                templateId: components["parameters"]["TemplateId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["Template"];
            };
        };
        responses: {
            /** @description 고친 뒤 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Template"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    deleteTemplate: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                templateId: components["parameters"]["TemplateId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지움 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
        };
    };
    previewTemplate: {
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
                "application/json": components["schemas"]["PreviewRequest"];
            };
        };
        responses: {
            /** @description 표본 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["PreviewResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    importTemplates: {
        parameters: {
            query?: {
                on_conflict?: "fail" | "replace" | "rename";
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["TemplateBundle"];
            };
        };
        responses: {
            /** @description 결과 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ImportResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    exportTemplates: {
        parameters: {
            query?: {
                /** @description 내보낼 템플릿 ID. 여러 번 줄 수 있다. 생략하면 사용자 템플릿 전부. 내장도 고를 수 있다(가져온 쪽에서 복제본으로 쓰려고) */
                id?: components["schemas"]["TemplateRef"][];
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
            /** @description 묶음 (`Content-Disposition: attachment`) */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["TemplateBundle"];
                };
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    listScenarios: {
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
            /** @description 목록 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items: components["schemas"]["ScenarioSummary"][];
                    };
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    createScenario: {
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
                "application/json": components["schemas"]["Scenario"];
            };
        };
        responses: {
            /** @description 저장됨 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Scenario"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    getScenario: {
        parameters: {
            query?: {
                /** @description `true`면 시나리오가 쓰는 사용자 템플릿을 `templates`에 넣어 돌려준다. **다른 기계로 가져갈 파일**은
                 *     이것으로 받는다(파일 하나로 CLI가 돈다).
                 *      */
                inline_templates?: boolean;
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                scenarioId: components["parameters"]["ScenarioId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 시나리오 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Scenario"];
                };
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    replaceScenario: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                scenarioId: components["parameters"]["ScenarioId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["Scenario"];
            };
        };
        responses: {
            /** @description 고친 뒤 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Scenario"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    deleteScenario: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                scenarioId: components["parameters"]["ScenarioId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지움 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    validateScenario: {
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
                "application/json": components["schemas"]["Scenario"];
            };
        };
        responses: {
            /** @description 점검 결과 (문제가 있어도 200, `ok`로 구분) */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ScenarioValidation"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            413: components["responses"]["PayloadTooLarge"];
        };
    };
    listRuns: {
        parameters: {
            query?: {
                limit?: components["parameters"]["Limit"];
                cursor?: components["parameters"]["Cursor"];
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
            /** @description 이력 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": {
                        items: components["schemas"]["RunSummary"][];
                        page: components["schemas"]["PageInfo"];
                    };
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    startRun: {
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
                "application/json": components["schemas"]["StartRunRequest"];
            };
        };
        responses: {
            /** @description 시작됨 */
            202: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RunStatus"];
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
    getCurrentRun: {
        parameters: {
            query?: {
                since_seq?: number;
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
            /** @description 상태 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RunStatus"];
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    stopCurrentRun: {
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
            /** @description 정지 요청 후 상태 (`stopping` 또는 `idle`) */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RunStatus"];
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    setCurrentRunRate: {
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
                "application/json": {
                    eps: number;
                };
            };
        };
        responses: {
            /** @description 적용 후 상태 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RunStatus"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            409: components["responses"]["Conflict"];
        };
    };
    getRun: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 결과 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RunRecord"];
                };
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    deleteRun: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지움 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
            /** @description 지금 실행 중인 것은 지울 수 없다 */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
        };
    };
    getRunReport: {
        parameters: {
            query?: {
                format?: "json" | "markdown";
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 리포트 (`Content-Disposition: attachment`) */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": Record<string, never>;
                    "text/markdown": string;
                };
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
        };
    };
    verifyRunStored: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["VerifySpec"];
            };
        };
        responses: {
            /** @description 대조 결과 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["StoredCountResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            /** @description 질의 server 오류 (`loadgen.query-failed`) */
            502: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
        };
    };
}
