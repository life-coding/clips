/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/reports.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/reports/runs": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 보고서 이력
         * @description 최근 것부터. 예약·상태로 거른다. 파일을 지운 줄도 남는다(`files[].available = false`).
         */
        get: operations["listReportRuns"];
        put?: never;
        /**
         * 보고서 만들기(수시 — 화면의 "PDF 받기·Excel 받기")
         * @description 지금 보고 있는 템플릿·기간·켠 항목 그대로 만든다(RP-R3). 작업을 만들고 곧바로 202를 준다 — 진행률은 `job_id`로 본다.
         *     끝나면 `GET /api/v1/reports/runs/{runId}/files/{format}`으로 받는다. 메일은 보내지 않는다.
         *
         */
        post: operations["createReportRun"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/runs/{runId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        /** 이력 한 줄 — 발송 결과·항목별 실패 포함 */
        get: operations["getReportRun"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/runs/{runId}/deliveries": {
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
         * 다시 보내기 — 이미 만든 파일을 이번만 쓸 받는 사람에게
         * @description 다시 계산하지 않는다. 작업 `report.deliver`를 만들고 202를 준다. 결과는 같은 실행의 `deliveries`에 **더한다**.
         *     감사에 받는 사람이 남는다(RP-D8). 파일을 지웠으면 410.
         *
         */
        post: operations["deliverReportRun"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/runs/{runId}/files/{format}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                format: components["schemas"]["ReportFormat"];
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        /**
         * 파일 받기
         * @description `Content-Disposition: attachment; filename="report.<형식>"; filename*=UTF-8''<템플릿 제목>_<기간>.<형식>`.
         *     받기 감사는 MVP 다음이다(AC-D4). 다시 계산하지 않는다 — 만든 때의 파일 그대로다.
         *
         */
        get: operations["downloadReportFile"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/runs/{runId}/retry": {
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
         * 실패한 실행 다시 시도
         * @description 같은 조건(템플릿·기간·항목·형식)으로 **새 실행**을 만든다(이력은 덮어쓰지 않는다 — 새 줄의 `trigger.retry_of`가 원래 줄).
         *     예약 실행이었으면 **예약의 받는 사람에게** 보낸다. 성공하면 그 예약의 `sys.report_failure` 알람이 해소된다(RP-R9).
         *
         */
        post: operations["retryReportRun"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/schedule-tests": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 저장 전 시험 — 본문의 예약 내용으로 한 번 보내 보기
         * @description `/schedules/{id}/test`와 같다. 예약을 저장하지 않는다 — 이력 줄의 `trigger.schedule_id`는 `null`이다(RP-R6).
         */
        post: operations["testUnsavedReportSchedule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/schedules": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 예약 목록 — 다음 실행 시각·마지막 결과 포함 */
        get: operations["listReportSchedules"];
        put?: never;
        /**
         * 예약 만들기 (감사)
         * @description 만든 사람이 **소유자**다 — 생성 실패 메일을 받는다(RP-R9). 감사에 받는 사람까지 남는다(RP-D8).
         */
        post: operations["createReportSchedule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/schedules/{scheduleId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                scheduleId: components["parameters"]["ScheduleId"];
            };
            cookie?: never;
        };
        /** 예약 하나 */
        get: operations["getReportSchedule"];
        /**
         * 예약 바꾸기 — 켜기·끄기 포함 (감사, 전후)
         * @description 주기를 바꾸면 다음 실행 시각을 지금부터 다시 센다. 소유자는 바뀌지 않는다.
         */
        put: operations["updateReportSchedule"];
        post?: never;
        /** 예약 지우기 (감사) — 이력은 남는다 */
        delete: operations["deleteReportSchedule"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/reports/schedules/{scheduleId}/test": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                scheduleId: components["parameters"]["ScheduleId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 지금 한 번 보내 보기 — 저장한 예약 기준, 지난 기간
         * @description 예약의 주기에 맞는 **지금 기준 지난 기간**으로 한 번 만들어 받는 사람에게 보낸다(RP-R6). 결과는 이력에 남고 `job_id`로 본다.
         */
        post: operations["testReportSchedule"];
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
         * 주기 (RP-R4)
         * @description 시각은 시스템 시간대(RP-N9). `weekly`는 `weekday`(1 = 월요일 … 7 = 일요일, ISO 8601), `monthly`는 `day`(1~28 또는 `last` = 말일).
         *     다른 종류의 칸을 주면 422다. 하루에 두 번 있는 시각(일광 절약 시간 되돌림)은 앞의 것, 없는 시각은 그 뒤 첫 시각이다.
         *
         */
        Cadence: {
            day?: number | "last";
            /** @enum {string} */
            kind: "daily" | "weekly" | "monthly";
            /** @description `HH:mm`(24시간). */
            time: string;
            weekday?: number;
        };
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        DeliveryRequest: {
            /** @description 알림 채널(메일) ID(alerting.yaml `ChannelId`). */
            channel_id: string;
            recipients: components["schemas"]["Recipients"];
        };
        /** @description 끈 항목(RP-R2 "꺼진 항목만 저장" — 템플릿에 새 항목이 생기면 켜진 채로 들어온다, RP-D9). */
        DisabledItems: components["schemas"]["WidgetId"][];
        /** @description 메일 주소. 모양·제어 문자 검사는 알림 채널과 같은 규칙이다(alerting.yaml `EmailChannelSettings`). */
        EmailAddress: string;
        /** @description 만들 형식. 겹치지 않게. */
        Formats: components["schemas"]["ReportFormat"][];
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
        Recipients: components["schemas"]["EmailAddress"][];
        ReportDelivery: {
            at: components["schemas"]["Timestamp"];
            /** @description 파일을 첨부했나. 거짓이면 첨부 상한을 넘어 링크만 보냈다(RP-D5). */
            attached: boolean;
            attempts: number;
            /** @description 실패 분류(alerting.yaml `ChannelTestResult.category`와 같은 열린 값). 성공이면 `null`. */
            category: string | null;
            recipient: components["schemas"]["EmailAddress"];
            /**
             * @description `accepted` 릴레이가 넘겨받았다(DATA 250) · `rejected` 거절 · `failed` 연결·시간 초과 등
             * @enum {string}
             */
            result: "accepted" | "rejected" | "failed";
        };
        ReportFile: {
            /** @description 받을 수 있나. 거짓이면 보관 기간·영역 상한으로 지웠다(`deleted_at`). */
            available: boolean;
            deleted_at: components["schemas"]["Timestamp"] | null;
            format: components["schemas"]["ReportFormat"];
            sha256: string;
            size_bytes: number;
        };
        /** @enum {string} */
        ReportFormat: "pdf" | "xlsx";
        /** 이력 한 줄 (RP-R7) */
        ReportRun: {
            compare_from: components["schemas"]["Timestamp"];
            compare_to: components["schemas"]["Timestamp"];
            created_at: components["schemas"]["Timestamp"];
            /** @description 받는 사람별 발송 결과. 다시 보내기는 여기에 더한다. */
            deliveries: components["schemas"]["ReportDelivery"][];
            disabled_items: components["schemas"]["DisabledItems"];
            elapsed_ms: number | null;
            files: components["schemas"]["ReportFile"][];
            finished_at: components["schemas"]["Timestamp"] | null;
            formats: components["schemas"]["Formats"];
            from: components["schemas"]["Timestamp"];
            id: components["schemas"]["RunId"];
            /** @description 만들지 못한 항목(RP-R9 "어느 항목이 실패했는지"). */
            item_errors: {
                reason: string;
                title: string;
                widget_id: components["schemas"]["WidgetId"];
            }[];
            job_id?: string | null;
            /** @description 실패·건너뜀의 이유(사람이 읽는 문장). 장비 문자열을 담지 않는다. */
            reason: string | null;
            /** @description 예약 실행이 실패했을 때 다시 할 시각(5분 뒤 한 번 — RP-R9). 다시 하지 않으면 `null`. */
            retry_at: components["schemas"]["Timestamp"] | null;
            started_at: components["schemas"]["Timestamp"] | null;
            state: components["schemas"]["RunState"];
            template: {
                id: components["schemas"]["TemplateId"];
                title: string;
                /** @description 만든 때의 콘텐츠 판(`version`·콘텐츠 팩 판). 템플릿이 바뀐 뒤에도 "어떤 항목이었나"를 안다(RP-D9). */
                version: string;
            };
            /** @description 시스템 시간대(IANA 이름, RP-N9). */
            time_zone: string;
            to: components["schemas"]["Timestamp"];
            trigger: {
                /**
                 * @description `manual` 수시 · `schedule` 예약 · `test` 지금 보내 보기 · `retry` 다시 시도
                 * @enum {string}
                 */
                kind: "manual" | "schedule" | "test" | "retry";
                retry_of: components["schemas"]["RunId"] | null;
                schedule_id: components["schemas"]["ScheduleId"] | null;
                /** @description 만든 사람. 예약이 만든 실행이면 `null`. */
                user_id: string | null;
                /** @description 만든 사람의 **지금 이름**(계정 표시 이름, FX4 — 화면이 ID 대신 보인다). 서버는 늘 채운다. 예약이 만든 실행이거나 계정을 찾지
                 *     못하면(지운 계정의 이름은 남는다 — 비활성화일 뿐이다) `null`이다. 예전 서버는 이 칸을 주지 않는다 — 없으면 `user_id`를 보인다.
                 *      */
                user_name?: string | null;
            };
        };
        ReportRunAccepted: {
            /** @description 진행률은 `GET /api/v1/jobs/{jobId}`(jobs.yaml). */
            job_id: string;
            run: components["schemas"]["ReportRun"];
        };
        ReportRunListResponse: {
            page: components["schemas"]["PageInfo"];
            runs: components["schemas"]["ReportRun"][];
        };
        ReportRunRequest: {
            disabled_items?: components["schemas"]["DisabledItems"];
            formats: components["schemas"]["Formats"];
            from: components["schemas"]["Timestamp"];
            template_id: components["schemas"]["TemplateId"];
            to: components["schemas"]["Timestamp"];
        };
        /** 예약 — 저장한 내용(`ReportScheduleSpec`의 칸 전부) + server가 정한 칸 */
        ReportSchedule: {
            cadence: components["schemas"]["Cadence"];
            channel_id: string;
            created_at: components["schemas"]["Timestamp"];
            disabled_items: components["schemas"]["DisabledItems"];
            enabled: boolean;
            formats: components["schemas"]["Formats"];
            id: components["schemas"]["ScheduleId"];
            /** @description 마지막으로 이 예약이 만든 실행(요약). 없으면 `null`. */
            last_run: {
                finished_at: components["schemas"]["Timestamp"] | null;
                id: components["schemas"]["RunId"];
                state: components["schemas"]["RunState"];
            } | null;
            name: string;
            /** @description 다음 실행 시각. 꺼져 있으면 `null`. */
            next_run_at: components["schemas"]["Timestamp"] | null;
            owner: {
                display_name: string | null;
                user_id: string;
            };
            recipients: components["schemas"]["Recipients"];
            template_id: components["schemas"]["TemplateId"];
            time_zone: string;
            updated_at: components["schemas"]["Timestamp"];
        };
        ReportScheduleListResponse: {
            schedules: components["schemas"]["ReportSchedule"][];
        };
        ReportScheduleSpec: {
            cadence: components["schemas"]["Cadence"];
            /** @description 알림 채널(메일) ID. 메일이 아니거나 없으면 422(RP-R5·RP-D11). */
            channel_id: string;
            disabled_items?: components["schemas"]["DisabledItems"];
            enabled: boolean;
            formats: components["schemas"]["Formats"];
            name: string;
            recipients: components["schemas"]["Recipients"];
            template_id: components["schemas"]["TemplateId"];
        };
        /** @description 실행 ID. server가 발급한다(파일 이름에도 이것만 쓴다 — RP-N5). 불투명 문자열. */
        RunId: string;
        /** @enum {string} */
        RunState: "pending" | "running" | "succeeded" | "partially_succeeded" | "failed" | "skipped";
        /** @description 예약 ID. server가 발급한다. 불투명 문자열. */
        ScheduleId: string;
        /** @description 보고서 템플릿 = 보고서 콘텐츠 화면 id(`menu.section = report`, 지금 `report.summary`). */
        TemplateId: string;
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        /** @description 항목 = 템플릿 화면에 놓인 위젯 id. */
        WidgetId: string;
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
        Limit: number;
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
        RunId: components["schemas"]["RunId"];
        ScheduleId: components["schemas"]["ScheduleId"];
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
    listReportRuns: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                limit?: components["parameters"]["Limit"];
                schedule_id?: components["schemas"]["ScheduleId"];
                /** @description 상태로 거르기. 여러 번 줄 수 있다 */
                state?: components["schemas"]["RunState"][];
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
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportRunListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createReportRun: {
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
                "application/json": components["schemas"]["ReportRunRequest"];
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
                    "application/json": components["schemas"]["ReportRunAccepted"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            /** @description `app.report.run-rejected` — 모르는 템플릿, 기간이 `max_range`를 넘거나 끝이 시작보다 앞, 모르는 항목 */
            422: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getReportRun: {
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
            /** @description 실행 하나 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportRun"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    deliverReportRun: {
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
        requestBody: {
            content: {
                "application/json": components["schemas"]["DeliveryRequest"];
            };
        };
        responses: {
            /** @description 보내기 작업을 만들었다 */
            202: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportRunAccepted"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            /** @description `app.report.file-gone` */
            410: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            /** @description `app.report.schedule-rejected` — 메일 채널이 없거나 메일이 아니다, 받는 사람 모양·개수가 틀렸다 */
            422: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    downloadReportFile: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                format: components["schemas"]["ReportFormat"];
                runId: components["parameters"]["RunId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 파일 */
            200: {
                headers: {
                    "Content-Disposition"?: string;
                    [name: string]: unknown;
                };
                content: {
                    "application/pdf": string;
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": string;
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description 실행이 없거나 그 형식을 만들지 않았다 */
            404: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            /** @description `app.report.file-gone` — 보관 기간·영역 상한으로 지웠다. 같은 조건으로 다시 만들 수 있다 */
            410: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    retryReportRun: {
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
            /** @description 새 실행을 만들었다 */
            202: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportRunAccepted"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            /** @description `app.report.not-retryable` — 실패·건너뜀이 아닌 실행이다 */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    testUnsavedReportSchedule: {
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
                "application/json": components["schemas"]["ReportScheduleSpec"];
            };
        };
        responses: {
            /** @description 작업을 만들었다 */
            202: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportRunAccepted"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description `app.report.schedule-rejected` */
            422: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listReportSchedules: {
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
            /** @description 예약 목록 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportScheduleListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createReportSchedule: {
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
                "application/json": components["schemas"]["ReportScheduleSpec"];
            };
        };
        responses: {
            /** @description 만들었다 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportSchedule"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description `app.report.schedule-rejected` — `errors[].pointer` */
            422: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getReportSchedule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                scheduleId: components["parameters"]["ScheduleId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 예약 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportSchedule"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    updateReportSchedule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                scheduleId: components["parameters"]["ScheduleId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["ReportScheduleSpec"];
            };
        };
        responses: {
            /** @description 바꿨다 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportSchedule"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            /** @description `app.report.schedule-rejected` */
            422: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    deleteReportSchedule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                scheduleId: components["parameters"]["ScheduleId"];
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
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    testReportSchedule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                scheduleId: components["parameters"]["ScheduleId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 작업을 만들었다 */
            202: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReportRunAccepted"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
