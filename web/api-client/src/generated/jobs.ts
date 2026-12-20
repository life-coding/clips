/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/jobs.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/jobs": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 작업 목록
         * @description 내가 볼 수 있는 작업을 최근 순으로 준다. `kind`·`state`로 거른다.
         *
         *     끝난 작업은 보관 기간 뒤 사라진다(ADR-0010 §2 — PostgreSQL에 이력을 쌓지 않는다).
         *     무엇을 했는지의 영구 기록은 **감사 이벤트**다(audit.yaml).
         *
         */
        get: operations["listJobs"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/jobs/{jobId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                jobId: components["schemas"]["JobId"];
            };
            cookie?: never;
        };
        /**
         * 작업 하나 — 상태와 진행률
         * @description 화면이 이것을 주기적으로 부른다. 끝났으면 `result`에 결과가 있다.
         *
         *     **진행률은 단위를 함께 준다.** 내보내기는 바이트다 — 상한이 바이트(1 GiB)이므로 사용자가 보는
         *     숫자와 상한의 단위가 같아야 한다(SS-D16).
         *
         */
        get: operations["getJob"];
        put?: never;
        post?: never;
        /**
         * 작업 취소
         * @description `pending`이면 바로 `cancelled`가 된다. `running`이면 **취소 신호를 보내고** 핸들러가
         *     멈출 때까지 기다린다 — 응답은 즉시 오고 상태는 아직 `running`일 수 있다.
         *
         *     이미 끝난 작업(`succeeded`·`failed`·`cancelled`·`partially_succeeded`)에 부르면
         *     `409 platform.job.already-finished`다. 취소는 **되돌리기가 아니다** — 이미 만든 결과 파일은
         *     지워지지 않고 보관 기간대로 사라진다.
         *
         */
        delete: operations["cancelJob"];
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
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /**
         * 내보내기 작업 결과
         * @description `Job.result`에 들어가는 모양(`kind: logs.export`). `SS-D16`·`SS-D18`이 요구하는 것을 담는다.
         *
         */
        ExportJobResult: {
            /** @description 만들어진 파일 크기 */
            bytes: number;
            /** @description 결과 파일이 지워지는 시각. **7일**이다(SS-D18) */
            download_expires_at: components["schemas"]["Timestamp"];
            effective_range?: components["schemas"]["TimeRange"] | null;
            /** @description 요청한 기간이 **저장소 보관 기간 밖**이라 범위를 잘랐나(SS-D15).
             *     잘랐으면 실제로 내보낸 기간을 `effective_range`에 담는다.
             *      */
            range_clamped?: boolean;
            /** @description 끊긴 자리. 이 시각부터 다시 요청하면 이어받는다(SS-D16).
             *     끊기지 않았으면 `null`.
             *      */
            resume_from?: components["schemas"]["Timestamp"] | null;
            /** @description 내보낸 건수. 참고용이고 **상한은 크기로만 건다**(SS-D16) */
            rows?: number;
            /** @description 상한(1 GiB)에 닿아 **끊겼나**. `true`면 `Job.state`는 `partially_succeeded`이고
             *     `resume_from`이 있다.
             *      */
            truncated: boolean;
        };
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
        /** 작업 목록 응답 */
        JobListResponse: {
            jobs: components["schemas"]["Job"][];
            page: components["schemas"]["PageInfo"];
        };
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
    listJobs: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                /** @description 작업 종류로 거르기 (예 `logs.export`) */
                kind?: components["schemas"]["JobKind"];
                limit?: components["parameters"]["Limit"];
                /** @description 상태로 거르기. 여러 번 줄 수 있다 */
                state?: components["schemas"]["JobState"][];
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
            /** @description 작업 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["JobListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getJob: {
        parameters: {
            query?: never;
            header?: never;
            path: {
                jobId: components["schemas"]["JobId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 작업 상태 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Job"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    cancelJob: {
        parameters: {
            query?: never;
            header?: never;
            path: {
                jobId: components["schemas"]["JobId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 취소를 접수했다 */
            202: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Job"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
