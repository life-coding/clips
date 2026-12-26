/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/system.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/system/backups": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 장비에 있는 설정 백업(최근 것부터) */
        get: operations["listBackups"];
        put?: never;
        /**
         * 설정 백업 만들기(백업 암호로 잠근다)
         * @description 범위(§3)를 한 파일로 묶어 암호로 잠그고 장비에 보관한다. 받기는 `GET …/{backupId}/file`. 감사에 남긴다(암호는 남기지 않는다).
         *     만드는 동안 다른 쓰기와 섞이지 않게 한 읽기 트랜잭션(스냅샷)으로 읽는다.
         *
         */
        post: operations["createBackup"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/system/backups/{backupId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                backupId: components["parameters"]["BackupId"];
            };
            cookie?: never;
        };
        /** 백업 하나 */
        get: operations["getBackup"];
        put?: never;
        post?: never;
        /** 백업 지우기(장비에서만 — 받은 파일은 그대로다) */
        delete: operations["deleteBackup"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/system/backups/{backupId}/file": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                backupId: components["parameters"]["BackupId"];
            };
            cookie?: never;
        };
        /**
         * 백업 파일 받기
         * @description `Content-Disposition: attachment; filename="<backupId>.cbk"`. 파일은 백업 암호로 잠겨 있다 — 받는 쪽도 암호를 알아야 연다. 감사에 남긴다.
         *
         */
        get: operations["downloadBackup"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/system/backups/uploads": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 다른 장비의 백업 파일 올리기
         * @description 본문은 `.cbk` 파일 그대로다(최대 64 MiB). 머리만 읽어 모양을 확인하고 목록에 넣는다(`origin: uploaded`) — 암호는 받지 않는다.
         *     머리의 값(원본 판·장비 이름·만든 시각)은 **암호로 열기 전까지 확인되지 않은 값**이다(`verified: false`).
         *     감사에 남긴다. 보관 개수를 넘으면 가장 오래된 백업을 지운다.
         *
         */
        post: operations["uploadBackup"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/system/info": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 판·프로파일·Journal 모드·시스템 시간대·최근 백업·마지막 업그레이드 */
        get: operations["getSystemInfo"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/system/restore": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 복원 미리 보기(`preview`)·실행(`apply`)
         * @description §4. `preview`는 아무것도 바꾸지 않는다 — 판이 맞지 않아도 200(`compatible: false`). `apply`는 범위를 통째로 바꾸고(한 트랜잭션)
         *     모든 세션을 끊는다. 판이 맞지 않으면 `apply`는 409이고 아무것도 바꾸지 않는다. 실행은 감사에 남긴다.
         *     복원 미리 보기·실행은 **한 번에 하나**다 — 다른 복원이 돌고 있으면 409 `common.conflict`.
         *
         */
        post: operations["restoreBackup"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/system/retention": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 원본 보관 기간(묶음마다 설정 일수·실제 보관 일수)과 롤업 보관(보기만)
         * @description §7. 저장소 표에서 읽는다 — 저장소에 닿지 못하면 503.
         */
        get: operations["getRetention"];
        /**
         * 원본 보관 기간 바꾸기(묶음마다)
         * @description §7. 보낸 묶음만 바꾼다(빠진 묶음은 그대로). 지울 날이 생기는 줄이기는 `confirm_delete: true`가 있어야 한다 — 없으면 409이고
         *     아무것도 바꾸지 않는다. 감사에 남긴다(묶음마다 전·후 일수, 지울 양). 감사를 먼저 쓰고 적용한다 — 감사를 쓰지 못하면 503이고
         *     아무것도 바꾸지 않는다. 묶음 몇 개를 적용하다 실패하면 500이고 적용한 묶음까지는 바뀌어 있다(응답 전에 실패를 감사에 남긴다 —
         *     다시 `GET`으로 지금 값을 본다). 바꾸기는 **한 번에 하나**다 — 다른 바꾸기가 돌고 있으면 409 `common.conflict`.
         *
         */
        put: operations["updateRetention"];
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/system/retention/preview": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 보관 기간을 바꾸면 바로 지워질 양(아무것도 바꾸지 않는다)
         * @description §7. 본문은 `PUT`과 같다(`confirm_delete`는 보지 않는다). 늘리는 묶음은 지울 양이 0이다.
         */
        post: operations["previewRetention"];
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
        Backup: {
            /**
             * Format: date-time
             * @description 만든 시각(머리). 올린 파일이면 원본 장비가 적은 값이다
             */
            created_at: string;
            /** @description 만든 사람(사용자 ID). 올린 파일이면 올린 사람 */
            created_by?: string | null;
            /** @description 만든 장비 이름(호스트 이름) */
            device_name: string;
            /** @description 파일 형식 판. 지금 1 */
            format_version: number;
            id: components["schemas"]["BackupId"];
            /** @enum {string} */
            origin: "created" | "uploaded";
            /** @description 백업을 만든 제품 판 */
            product_version: string;
            /** @description 범위별 건수. 이 장비가 만든 것만 안다 — 올린 파일은 미리 보기 전까지 빈 배열이다 */
            sections: components["schemas"]["BackupSection"][];
            size_bytes: number;
            /**
             * Format: date-time
             * @description 이 장비에 놓인 시각(만든 것은 `created_at`과 같다)
             */
            stored_at?: string;
            /** @description `true`면 이 장비가 만들었거나 암호로 열어 머리·내용을 확인했다. 올리기만 한 파일은 `false` */
            verified: boolean;
        };
        BackupCreateRequest: {
            password: components["schemas"]["BackupPassword"]; // gitleaks:allow — 타입 선언(값이 아니다)
        };
        /**
         * @description 서버가 만든 ID. 파일 이름으로도 쓴다 — 이 무늬 밖의 값은 404다(경로 조작 방지).
         * @example bk-20261225T031500Z-1a2b3c4d
         */
        BackupId: string;
        BackupListResponse: {
            items: components["schemas"]["Backup"][];
            /** @description 보관 개수(설정 `platform.backup.keep`) */
            keep: number;
        };
        /** @description 백업 암호(§3). 저장하지 않는다. 상한 128은 키 유도 비용 폭탄 방지다. */
        BackupPassword: string;
        BackupRef: {
            /** Format: date-time */
            created_at: string;
            id: components["schemas"]["BackupId"];
        };
        BackupSection: {
            /** @description 범위 이름. `iam`·`device`·`ingest-config`·`alerting`·`forwarding`·`saved-search`·`report`(열거로 닫지 않는다 — 판이 오르며 는다) */
            name: string;
            /** @description 그 범위의 스키마 판(모듈 이력 표의 마지막 판). 복원은 백업 ≤ 이 장비일 때만 */
            schema_version: number;
            tables: components["schemas"]["BackupTableCount"][];
        };
        BackupTableCount: {
            rows: number;
            /** @description `<스키마>.<표>` */
            table: string;
        };
        LogRetention: {
            /** @description 표가 지금 차지하는 디스크(활성 part 합) */
            bytes: number;
            /** @description 제품 기본값(storage.properties). 바꾼 값과 견주어 보이려고 준다 */
            default_days: components["schemas"]["RetentionDays"];
            group: components["schemas"]["RetentionGroup"];
            /**
             * Format: date
             * @description 남아 있는 가장 오래된 날(UTC). 데이터가 없으면 `null`
             */
            oldest_day: string | null;
            /** @description 실제 보관 일수 = `today` − `oldest_day`. 데이터가 없으면 `null` */
            retained_days: number | null;
            /** @description 지금 설정 일수(표의 TTL). 표에서 읽지 못했으면 `null` */
            retention_days: components["schemas"]["RetentionDays"] | null;
            rows: number;
            /** @description 저장소 표 이름(`log_<묶음>`) */
            table: string;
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
        RestoreReport: {
            /** @description `apply`이고 커밋까지 끝났다. 이 응답 뒤 모든 세션이 끊겼다 */
            applied: boolean;
            backup_id: components["schemas"]["BackupId"];
            /** @description 이 장비가 이 백업을 복원할 수 있다(판·범위·칸이 맞다) */
            compatible: boolean;
            /** Format: date-time */
            created_at: string;
            device_name: string;
            /** @enum {string} */
            mode: "preview" | "apply";
            /** @description `compatible: false`인 까닭. 사람이 읽는 한 줄씩 */
            problems: string[];
            /** @description 백업을 만든 제품 판(확인된 값) */
            product_version: string;
            /** @description 참고 사본으로 든 설정 파일 이름. 복원하지 않는다(OP-Q7) — 사람이 새 장비 파일과 비교한다 */
            reference_files: string[];
            /** @description 백업을 만든 장비에서 이미 풀 수 없던 비밀 값 수 — 그 채널·규칙은 비밀 값을 다시 넣어야 한다(§4.6.3) */
            secrets_missing?: number;
            /** @description `apply`에서 새 장비 키로 다시 잠근 비밀 값 수 */
            secrets_reencrypted?: number;
            /** @description 범위별 백업 건수와 이 장비의 지금 건수(통째로 바뀐다 — 지금 것은 없어진다) */
            sections: components["schemas"]["RestoreSection"][];
        };
        RestoreRequest: {
            backup_id: components["schemas"]["BackupId"];
            /** @enum {string} */
            mode: "preview" | "apply";
            password: components["schemas"]["BackupPassword"]; // gitleaks:allow — 타입 선언(값이 아니다)
        };
        RestoreSection: {
            backup_schema_version: number;
            /** @description 이 장비의 판. 이 장비가 모르는 범위면 `-1` */
            current_schema_version: number;
            name: string;
            tables: components["schemas"]["RestoreTableCount"][];
        };
        RestoreTableCount: {
            backup_rows: number;
            /** @description 이 장비의 지금 행 수. 이 장비에 없는 표면 `-1` */
            current_rows: number;
            table: string;
        };
        RetentionChange: {
            delete_bytes: number;
            /** @description 지워질 날(일 파티션) 수 */
            delete_days: number;
            delete_rows: number;
            /** @description 지금 일수. 표에서 읽지 못했으면 `null` */
            from_days: components["schemas"]["RetentionDays"] | null;
            group: components["schemas"]["RetentionGroup"];
            /**
             * Format: date
             * @description 바꾼 뒤 남는 가장 오래된 날(UTC) = `today` − `to_days`. 그보다 오래된 날이 지워진다
             */
            keep_from_day: string;
            to_days: components["schemas"]["RetentionDays"];
        };
        /** @description 보관 일수. 기술 범위 1~3650(§7) */
        RetentionDays: number;
        /**
         * @description 원본 표 묶음 이름 = 카테고리(`log_<묶음>`), 원문 표는 `raw`(§7)
         * @example traffic
         * @example threat
         * @example raw
         */
        RetentionGroup: string;
        RetentionPreview: {
            /** @description 보낸 묶음마다(묶음 이름 순) */
            changes: components["schemas"]["RetentionChange"][];
            /** @description 모든 묶음의 지울 바이트 합 */
            delete_bytes: number;
            delete_rows: number;
            /** Format: date */
            today: string;
        };
        RetentionSettings: {
            /** @description 원본 묶음마다(묶음 이름 순) */
            logs: components["schemas"]["LogRetention"][];
            /** @description 바꿀 수 있는 가장 큰 일수(3650) */
            max_days: number;
            measured_at: components["schemas"]["Timestamp"];
            /** @description 바꿀 수 있는 가장 작은 일수(1) */
            min_days: number;
            /** @description 롤업 간격마다(보기만 — §7) */
            rollups: components["schemas"]["RollupRetention"][];
            /**
             * Format: date
             * @description 서버의 오늘(UTC 날). `retained_days`의 기준이다
             */
            today: string;
        };
        RetentionUpdate: {
            /**
             * @description 줄여서 지울 날이 있어도 바꾼다(사람이 미리 보기의 지울 양을 보고 확인했다). 기본 `false`
             * @default false
             */
            confirm_delete?: boolean;
            /** @description 묶음 → 새 일수. 보낸 묶음만 바꾼다 */
            logs: {
                [key: string]: components["schemas"]["RetentionDays"];
            };
        };
        RollupRetention: {
            /** @enum {string} */
            interval: "1m" | "1h" | "1d";
            /** @description 보관 일수(storage.properties `rollup.retention_days.<간격>`) */
            retention_days: number;
            /** @description 그 간격의 롤업 표 이름 */
            tables: string[];
        };
        SystemInfo: {
            /**
             * @description 공유 Journal 설정(`journal.json`)의 모드. 바꾸기는 명령(`clips-ctl journal set-mode`, OP-Q4)
             * @enum {string|null}
             */
            journal_mode: "performance" | "durable" | null;
            /** @description 가장 최근 설정 백업(만든 것 — 올린 것은 세지 않는다). 없으면 `null` */
            last_backup: components["schemas"]["BackupRef"] | null;
            /** @description 마지막 업그레이드·되돌림 결과(`clips-upgrade`가 쓴다). 한 번도 없으면 `null` */
            last_upgrade: components["schemas"]["UpgradeResult"] | null;
            /**
             * @description 장비 프로파일(operations.md §3.3). 설치 파일이 없으면 `null`
             * @enum {string|null}
             */
            profile: "S" | "M" | "L" | null;
            /**
             * Format: date-time
             * @description 응답을 만든 서버 시각(UTC). 화면이 브라우저 시계와 어긋남을 볼 수 있게
             */
            server_time: string;
            time_zone: components["schemas"]["SystemTimeZone"];
            /**
             * @description 지금 판(`/opt/clips/current`가 가리키는 `releases/<판>`). 개발 실행이면 빌드 판
             * @example 0.1.0-1
             */
            version: string | null;
        };
        /** @description 시스템 시간대(report.md RP-N9, 설정 `platform.time.zone`). 보고서 기간·예약 시각·달력 단위를 이 시간대로 센다 */
        SystemTimeZone: {
            /**
             * @description IANA 이름
             * @example Asia/Seoul
             */
            id: string;
            /**
             * @description 지금(`server_time`)의 UTC 차이. `+09:00` 꼴
             * @example +09:00
             */
            utc_offset: string;
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        UpgradeResult: {
            /** Format: date-time */
            finished_at: string;
            from_version: string;
            /**
             * @description `succeeded` 새 판으로 올렸다 · `rolled_back` 건강 확인 실패 등으로 옛 판·덤프로 되돌렸다(자동 또는 `--rollback`) ·
             *     `failed` 되돌림까지 실패했다 — 사람이 복구 절차서를 본다
             *
             * @enum {string}
             */
            outcome: "succeeded" | "rolled_back" | "failed";
            /** @description 되돌린·실패한 까닭(한 줄). 비밀 값을 담지 않는다 */
            reason?: string | null;
            to_version: string;
        };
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
        BackupId: components["schemas"]["BackupId"];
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
    listBackups: {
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
            /** @description 백업 목록. 보관 개수(`keep`)만큼만 있다 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["BackupListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createBackup: {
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
                "application/json": components["schemas"]["BackupCreateRequest"];
            };
        };
        responses: {
            /** @description 만들었다 */
            201: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Backup"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description `platform.backup.password-policy` — 백업 암호가 12자보다 짧거나 128자를 넘는다 */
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
    getBackup: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                backupId: components["parameters"]["BackupId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 백업 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Backup"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    deleteBackup: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                backupId: components["parameters"]["BackupId"];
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
    downloadBackup: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                backupId: components["parameters"]["BackupId"];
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
                    "application/octet-stream": string;
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    uploadBackup: {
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
                "application/octet-stream": string;
            };
        };
        responses: {
            /** @description 올렸다 */
            201: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Backup"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            /** @description `platform.backup.invalid-file` — 백업 파일이 아니다(머리 표시·판·머리 크기) */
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
    getSystemInfo: {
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
            /** @description 시스템 정보 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SystemInfo"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    restoreBackup: {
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
                "application/json": components["schemas"]["RestoreRequest"];
            };
        };
        responses: {
            /** @description 미리 보기 결과 또는 실행 결과 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RestoreReport"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            /** @description `platform.backup.incompatible` — 판·범위가 맞지 않아 실행하지 않았다, 또는 `common.conflict` — 다른 복원이 돌고 있다 */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            /** @description `platform.backup.wrong-password-or-corrupt` — 암호가 틀렸거나 파일이 깨졌다(가르지 않는다), `platform.backup.invalid-file` — 상한·모양 */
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
    getRetention: {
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
            /** @description 보관 기간 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RetentionSettings"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    updateRetention: {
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
                "application/json": components["schemas"]["RetentionUpdate"];
            };
        };
        responses: {
            /** @description 바꾼 뒤의 보관 기간 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RetentionSettings"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description `data.retention.confirm-required` — 줄이면 지울 날이 있는데 `confirm_delete`가 참이 아니다, 또는 `common.conflict` — 다른 바꾸기가 돌고 있다 */
            409: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            /** @description `data.retention.rejected` — 모르는 묶음, 범위(1~3650일) 밖. `errors[].field`에 묶음 */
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
    previewRetention: {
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
                "application/json": components["schemas"]["RetentionUpdate"];
            };
        };
        responses: {
            /** @description 묶음마다 지울 양 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RetentionPreview"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description `data.retention.rejected` — 모르는 묶음, 범위(1~3650일) 밖 */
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
}
