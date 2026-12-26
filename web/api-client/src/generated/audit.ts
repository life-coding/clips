/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/audit.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/audit-events": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 감사 이벤트 조회
         * @description 최근 순으로 준다. 시간 범위·주체·동작·결과로 거른다(AC-R16). 화면의 "분류"(수신 설정·장비 …)는 `actions`(동작 목록)로 바꿔 보낸다(access.md §4.4.5).
         *     같은 `id`가 두 번 전달돼도(at-least-once) **한 번만** 준다(access.md §4.4.4).
         *
         *     MVP에서는 이 호출을 감사에 남기지 않는다(AC-D4). ADR-0006 §결정 6은 MVP 다음에 연다.
         *
         */
        get: operations["listAuditEvents"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/audit-events/exports": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 감사 검색 결과 CSV 작업 (일반 관리자 이상, AC-R17)
         * @description 거른 결과를 CSV로 만드는 **작업**(ADR-0007, [jobs.yaml](jobs.yaml), 종류 `audit.export`)을 만든다. 상한 **100만 건**(access.md §4.4.5) —
         *     넘으면 앞(최근)에서 100만 건까지 쓰고 `partially_succeeded`, `AuditExportJobResult.truncated: true`.
         *     진행·취소는 작업 API, 파일은 `GET /api/v1/audit-events/exports/{jobId}/download`다.
         *
         *     권한 문자열은 감사 조회와 같은 `platform:audit:read`이지만 **밖으로 가져가는 일이라 분류는 `export`**다 — `x-access-class`(common.yaml §5,
         *     access.md §4.5.3 예외 표기). 읽기 관리자는 `403`.
         *
         *     CSV는 칸 하나에 한 값이고, `change.before`·`after`는 JSON 문자열로 넣는다. **스프레드시트 수식 주입을 막는다** — `=`·`+`·`-`·`@`·탭·CR로
         *     시작하는 칸은 앞에 `'`를 붙인다(감사 칸에는 적대적 입력에서 온 이름이 있다). 가린 값은 원래부터 없다(`masked_fields`).
         *
         */
        post: operations["createAuditExport"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/audit-events/exports/{jobId}/download": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                jobId: components["schemas"]["JobId"];
            };
            cookie?: never;
        };
        /**
         * 감사 CSV 받기
         * @description `text/csv; charset=utf-8`(BOM 없음, 줄 끝 CRLF — RFC 4180). 만든 사람만 받는다(jobs.yaml "권한"). 파일은 **7일** 뒤 지워진다
         *     (내보내기 SS-D18과 같은 값) — 지난 뒤면 `410`. 분류는 `export`(만드는 경로와 같다).
         *
         */
        get: operations["downloadAuditExport"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/audit-events/verifications": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 해시체인 무결성 검사 작업 (AC-R18)
         * @description 고른 기간을 `seq` 순으로 읽어 해시를 다시 계산하는 **작업**(종류 `audit.verify`)을 만든다 — 1년 치도 가능해야 해서 비동기다(access.md §4.4.4).
         *     결과는 작업의 `result`(`AuditVerificationResult`): 정상 / 첫 불일치 `seq` / 빠진 `seq`. 보관 기간으로 지운 앞부분은 체크포인트
         *     (`platform.audit_checkpoint`)로 "보관 기간으로 지움"과 가른다. 테넌트에 동시에 1개 — 돌고 있으면 `409 common.conflict`.
         *
         *     보기다(`view`, 세 종류 모두 — AC-R16·R18). 감사에 남지 않는다(AC-D4).
         *     **못 막는 것:** DB를 통째로 쥔 사람의 전체 재작성은 체인만으로 드러나지 않는다 — 외부 앵커는 MVP 다음(AC-D14).
         *
         */
        post: operations["createAuditVerification"];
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
        /** 주체 (who) */
        AuditActor: {
            /** @description 인증 수단 (예 `session`, `bearer`, `api_key`, `mtls`). 로그인 감사는 `password`·`kiosk_code` */
            auth_method?: string | null;
            /** @description 주체 ID. 사람이면 계정 내부 ID, 시스템이면 `system` 또는 `system:<이름>`. **로그인 실패**는 아직 누구인지 모르므로
             *     `anonymous`다(access.md §4.4.2 "로그인 감사").
             *      */
            id: string;
            /** @description 위임한 사용자. `type: ai_delegate`일 때 채운다 — AI가 누구 권한으로 했는지
             *     모르면 추적이 끊긴다(ADR-0003 §결정 6).
             *      */
            on_behalf_of?: string | null;
            source_ip?: string | null;
            type: components["schemas"]["AuditActorType"];
        };
        /**
         * @description 주체 종류 (ADR-0006 §결정 1)
         * @enum {string}
         */
        AuditActorType: "user" | "api_client" | "system" | "ai_delegate";
        /**
         * 변경 (전후)
         * @description 변경 전후 값. **비밀정보·개인정보는 마스킹한다**(ADR-0006 §감수할 점).
         *     읽기 동작에는 없다.
         *
         */
        AuditChange: {
            after?: Record<string, unknown> | null;
            before?: Record<string, unknown> | null;
            /** @description 마스킹한 칸 이름. **무엇을 가렸는지는 밝힌다** — 가린 사실 자체를 숨기면
             *     감사가 아니다.
             *      */
            masked_fields?: string[];
        };
        /** 감사 이벤트 */
        AuditEvent: {
            /** @description 동작. **권한 문자열과 같은 형식**이다(ADR-0003 `<도메인>:<리소스>:<동작>`).
             *     같은 문자열을 쓰는 이유: 권한을 검사한 그 문자열로 감사가 남아야 **권한과 감사가 어긋날 수 없다**.
             *      */
            action: string;
            actor: components["schemas"]["AuditActor"];
            change?: components["schemas"]["AuditChange"] | null;
            id: string;
            /** @description 작업 ID (ADR-0007). 작업이 한 일이면 채운다 */
            job_id?: string | null;
            occurred_at: components["schemas"]["Timestamp"];
            outcome: components["schemas"]["AuditOutcome"];
            /** @description 실패·거부 사유 */
            reason?: string | null;
            /** @description `X-Request-Id`. 같은 요청에서 난 일들을 잇는다 (ADR-0008) */
            request_id?: string | null;
            scope: components["schemas"]["AuditScope"];
            /** @description (S28) 해시체인 순번(access.md §4.4.4). 무결성 검사 결과가 가리키는 번호다. 본체에 들어가기 전이면 `null`. */
            seq?: number | null;
            target?: components["schemas"]["AuditTarget"] | null;
        };
        /**
         * 감사 검색 조건 (CSV 작업 본문)
         * @description `GET /api/v1/audit-events`의 질의 인자와 같은 뜻이다.
         */
        AuditEventFilter: {
            actions?: string[];
            actor_id?: string;
            from: components["schemas"]["Timestamp"];
            outcome?: components["schemas"]["AuditOutcome"];
            /** @description (P4) 대상 종류. `GET /api/v1/audit-events`의 `resource_type`과 같다 */
            resource_type?: string;
            to: components["schemas"]["Timestamp"];
        };
        /** 감사 이벤트 목록 응답 */
        AuditEventListResponse: {
            events: components["schemas"]["AuditEvent"][];
            page: components["schemas"]["PageInfo"];
        };
        /** 감사 CSV 작업 결과 (`Job.result`, 종류 `audit.export`) */
        AuditExportJobResult: {
            bytes: number;
            /** @description 파일이 지워지는 시각(7일). */
            download_expires_at: components["schemas"]["Timestamp"];
            rows: number;
            /** @description 상한 100만 건에 닿아 끊겼나. `true`면 `Job.state`는 `partially_succeeded`. */
            truncated: boolean;
        };
        /**
         * @description 결과. **`denied`를 `failure`와 가른다** — 권한이 없어 막힌 것과 하다가 실패한 것은
         *     보안상 뜻이 전혀 다르다.
         *
         * @enum {string}
         */
        AuditOutcome: "success" | "failure" | "denied";
        /** 범위 (where) */
        AuditScope: {
            /** @description 조직 경로(ADR-0002 `ltree`). 트리가 서기 전까지 `null` */
            org_path?: string | null;
            site_id?: number | null;
            tenant_id: number;
        };
        /** 대상 (what) */
        AuditTarget: {
            /** @description 사람이 알아보는 이름(지워진 뒤에도 무엇이었는지 알 수 있게 **찍어 둔다**) */
            name?: string | null;
            resource_id?: string | null;
            /** @description 리소스 종류. 권한 문자열의 `<리소스>`와 맞춘다(ADR-0003) */
            resource_type: string;
        };
        /** 무결성 검사 범위 */
        AuditVerificationRequest: {
            /** @description 시작 시각(포함). 이 시각 이후 첫 이벤트의 `seq`부터 검사한다. */
            from: components["schemas"]["Timestamp"];
            /** @description 끝 시각(제외). */
            to: components["schemas"]["Timestamp"];
        };
        /** 무결성 검사 결과 (`Job.result`, 종류 `audit.verify`) */
        AuditVerificationResult: {
            checked_events: number;
            /** @description 다시 계산한 해시가 처음 어긋난 `seq`. 없으면 `null`. */
            first_mismatch_seq?: number | null;
            /** @description 검사한 첫 `seq`. 범위에 이벤트가 없으면 `null`. */
            first_seq?: number | null;
            last_seq?: number | null;
            /** @description 빠진 `seq`(앞에서 100개까지). 없으면 빈 배열. */
            missing_seqs?: number[];
            /** @description 보관 기간으로 지워진 마지막 `seq`(체크포인트). 그 앞은 검사하지 않는다. 지운 적이 없으면 `null`. */
            retention_cut_seq?: number | null;
            /**
             * @description `intact` 정상 / `broken` 해시가 맞지 않는 곳이 있다 / `missing` 빠진 `seq`가 있다(보관 기간으로 지운 것은 빠짐이 아니다)
             * @enum {string}
             */
            status: "intact" | "broken" | "missing";
        };
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /** 작업 */
        Job: {
            /** @description 몇 번째 실행인가. 재시작 복구로 다시 돌면 늘어난다(ADR-0007 §결정 4).
             *     **1보다 크면 앞선 시도가 끊겼다는 뜻**이라 화면이 알려 주는 편이 낫다.
             *      */
            attempt?: number;
            created_at: components["schemas"]["Timestamp"];
            /** @description 만든 주체 ID (사용자 또는 API 클라이언트) */
            created_by: string;
            error?: components["schemas"]["JobError"] | null;
            finished_at?: components["schemas"]["Timestamp"] | null;
            id: components["schemas"]["JobId"];
            kind: components["schemas"]["JobKind"];
            progress?: components["schemas"]["JobProgress"] | null;
            /** @description 끝난 작업의 결과. 모양은 **작업 종류마다 다르다** — 내보내기는
             *     `ExportJobResult`(data-query.yaml 아님, 아래 참고)다. 끝나지 않았으면 `null`.
             *      */
            result?: Record<string, unknown> | null;
            started_at?: components["schemas"]["Timestamp"] | null;
            state: components["schemas"]["JobState"];
        };
        /** 실패 이유 */
        JobError: {
            /** @description 기계가 보는 이유. `Problem.code`와 같은 형식이다 */
            code: string;
            /** @description 사람이 보는 이유. **비밀정보를 담지 않는다** */
            message: string;
        };
        /** @description 작업 ID. 불투명 문자열이다 */
        JobId: string;
        /**
         * @description 작업 종류. `<도메인>.<동작>` 형식이고, **platform-job은 이 값의 의미를 모른다**
         *     (ADR-0007 §결정 1 — 종류별 핸들러가 등록한다).
         *
         * @example logs.export
         */
        JobKind: string;
        /** 진행률 */
        JobProgress: {
            /** @description 지금까지 처리한 양 */
            done: number;
            /** @description 전체. **모를 수 있다** — 내보내기는 다 뽑아 보기 전에는 바이트 수를 모른다(추정치만 안다).
             *     모르면 `null`이고, 화면은 그때 퍼센트 대신 처리량만 보인다.
             *      */
            total?: number | null;
            unit: components["schemas"]["JobProgressUnit"];
        };
        /**
         * @description 진행률 단위. 작업 종류가 정한다
         * @enum {string}
         */
        JobProgressUnit: "bytes" | "rows" | "targets";
        /**
         * @description ADR-0007 §결정 1의 상태
         * @enum {string}
         */
        JobState: "pending" | "running" | "succeeded" | "partially_succeeded" | "failed" | "cancelled";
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
        Limit: number;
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
    listAuditEvents: {
        parameters: {
            query: {
                /** @description 동작으로 거르기. 권한 문자열과 **같은 형식**이다(ADR-0003) — 예 `logs:event:export`.
                 *     끝에 `*`를 붙이면 접두어로 찾는다(`logs:*`).
                 *      */
                action?: string;
                /** @description (S28) 동작 **여럿** 중 하나로 거르기 — 쉼표로 잇는다(`ingest:config:write,devices:device:write`). 항목마다 `action`과 같은 규칙(끝 `*`는 접두어).
                 *     화면의 분류 하나가 동작 여럿이라 더했다. `action`과 함께 오면 둘 다 맞아야 한다.
                 *      */
                actions?: string[];
                /** @description 주체 ID로 거르기 */
                actor_id?: string;
                cursor?: components["parameters"]["Cursor"];
                /** @description 시작 시각(포함). 범위는 반열린 구간 `[from, to)` */
                from: components["schemas"]["Timestamp"];
                limit?: components["parameters"]["Limit"];
                outcome?: components["schemas"]["AuditOutcome"];
                /** @description (P4) 대상 종류로 거르기 — `AuditTarget.resource_type`과 **정확히 같은** 값만(`device`, `rule`, `user` …).
                 *     대상이 없는 이벤트(`target: null`)는 이 인자가 오면 빠진다.
                 *      */
                resource_type?: string;
                /** @description 끝 시각(제외) */
                to: components["schemas"]["Timestamp"];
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
            /** @description 감사 이벤트 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AuditEventListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createAuditExport: {
        parameters: {
            query?: never;
            header?: {
                /** @description 같은 키로 두 번 요청하면 작업이 하나만 생긴다(ADR-0007 §결정 4). */
                "Idempotency-Key"?: string;
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AuditEventFilter"];
            };
        };
        responses: {
            /** @description 작업을 만들었다 */
            202: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Job"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    downloadAuditExport: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                jobId: components["schemas"]["JobId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description CSV 파일 */
            200: {
                headers: {
                    "Content-Disposition"?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "text/csv": string;
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            /** @description 아직 끝나지 않았다 (`common.conflict`) */
            409: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            /** @description 보관 기간(7일)이 지나 파일이 없다 */
            410: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
        };
    };
    createAuditVerification: {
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
                "application/json": components["schemas"]["AuditVerificationRequest"];
            };
        };
        responses: {
            /** @description 작업을 만들었다 */
            202: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Job"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            409: components["responses"]["Conflict"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
