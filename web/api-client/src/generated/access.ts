/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/access.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/session": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 내 정보 — 계정 종류·권한 집합·비밀번호 변경 필요 여부
         * @description 화면이 메뉴·단추를 숨기는 근거다(AC-R12). 숨기기는 편의일 뿐이고 막는 것은 서버다(AC-N5).
         *     `X-Background: 1`로 불러도 된다(유휴 시계를 늘리지 않는다).
         *
         */
        get: operations["getSession"];
        put?: never;
        /**
         * 로그인 (인증 전 — 허용 목록)
         * @description info.description "로그인"의 순서대로 검사한다. 성공하면 **새 세션 식별자**를 쿠키로 준다(세션 고정 방지). 이미 세션이 있었어도 새로 만든다.
         *
         *     벽걸이 화면은 비밀번호 대신 `kiosk_code`(1회용, `POST /api/v1/users/{userId}/kiosk-sessions`가 준다)로 들어온다 — **S28 제안, README §5 O12**.
         *
         */
        post: operations["login"];
        /** 로그아웃 — 이 세션을 지우고 쿠키를 지운다 */
        delete: operations["logout"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/session/password": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        /**
         * 내 비밀번호 바꾸기 (현재 비밀번호 필요)
         * @description 정책(`SecuritySettings.password`)을 검사한다 — 어기면 `422 platform.iam.password-policy`, `errors[].reason`에 어긴 규칙(길이·문자 종류·
         *     로그인 ID 포함·같은 문자 4번 연속·직전 재사용). 현재 비밀번호가 틀리면 `422 platform.iam.current-password-mismatch`다 — `401`로 주면 화면이
         *     세션 만료로 착각한다. 틀린 횟수는 로그인 실패와 같이 센다(잠금, AC-R4).
         *
         *     바꾸면 **이 계정의 모든 세션을 끊고**(AC-R6) 이 요청에 새 세션 쿠키를 준다. 1회용 비밀번호 파일이 있으면 지운다(최상위 관리자, §4.3.5).
         *     감사 `platform:user:password`(칸 이름만).
         *
         *     권한 문자열은 `platform:user:*`지만 **분류는 `authenticated`**다 — 자기 비밀번호는 누구나 바꾼다(access.md §4.2 "권한 없음" 행).
         *     `x-access-class`가 분류 규칙보다 앞선다(common.yaml §5).
         *
         */
        put: operations["changeMyPassword"];
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/settings/security": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 비밀번호·잠금·세션 정책, 감사 보관 기간
         * @description 읽기도 최상위 관리자만이다(access.md §4.5.1 "`account`(읽기도)") — 정책 값은 공격자에게 쓸모 있는 정보다.
         */
        get: operations["getSecuritySettings"];
        /**
         * 정책 바꾸기 (전체 바꾸기)
         * @description 범위 밖 값은 `400`(스키마). 바뀐 정책은 **다음 검사부터** 적용한다 — 이미 정한 비밀번호를 다시 검사하지 않고, 이미 있는 세션의 만료는
         *     새 값으로 다시 계산한다. 감사 보관 기간을 바꾸면 server가 감사 본체의 TTL을 고친다(access.md §4.4.4). 감사 `platform:security:write`(전후).
         *
         */
        put: operations["updateSecuritySettings"];
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/users": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 계정 목록 (비활성 포함 선택)
         * @description 다른 사람의 메일·잠금 상태가 있어 최상위 관리자만 본다(access.md §4.2). 다른 관리자는 `GET /api/v1/session`으로 자기 정보만 본다.
         */
        get: operations["listUsers"];
        put?: never;
        /**
         * 관리자 계정 추가 → 임시 비밀번호 한 번
         * @description 종류는 `admin`·`readonly`만 받는다 — 최상위 관리자는 화면·API로 만들 수 없다(AC-R10). 로그인 ID는 소문자로 정규화하고
         *     **비활성 계정을 포함해** 유일해야 한다(AC-R9) — 겹치면 `409 platform.iam.login-id-taken`.
         *     새 계정은 `must_change_password: true`다(AC-R3). 감사 `platform:user:manage`(변경 후 값, 비밀번호 가림).
         *
         */
        post: operations["createUser"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/users/{userId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        /** 계정 상세 + 세션 목록 */
        get: operations["getUser"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        /**
         * 이름·메일·종류·상태 바꾸기 (삭제 = `state: disabled`)
         * @description 보낸 칸만 바꾼다(JSON Merge Patch, RFC 7396). `DELETE /api/v1/users/{userId}`는 **없다** — "삭제"는 비활성화다(AC-R9).
         *     내부 ID는 영구히 남고 로그인 ID도 다시 쓰지 않는다.
         *
         *     | 거절 | 응답 |
         *     |---|---|
         *     | 대상이 최상위 관리자인데 `kind`·`state`를 보냈다 | `409 platform.iam.superadmin-immutable` (AC-R10) |
         *     | `kind: superadmin` | `400` (스키마가 막는다) |
         *
         *     종류·상태를 바꾸면 그 계정의 **모든 세션을 끊는다**(AC-R6) — 권한 집합(`permissions`)은 같은 트랜잭션에서 종류에 맞게 다시 쓴다(§4.3.1).
         *     감사 `platform:user:manage`(전후: 종류·상태·이름·메일).
         *
         */
        patch: operations["updateUser"];
        trace?: never;
    };
    "/api/v1/users/{userId}/kiosk-sessions": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 벽걸이(관제 화면) 세션 발급 — 읽기 관리자 계정만 (AC-D8)
         * @description 벽걸이 세션은 **유휴 만료가 없고** 최대 7일이며 동시 세션 상한(5)에 세지 않는다. 대상이 `readonly`가 아니면
         *     `422 platform.iam.kiosk-target`(설정·내보내기가 없는 계정만 화면을 켜 둔다). 비활성 계정은 `409 common.conflict`.
         *     끊기는 `DELETE /api/v1/users/{userId}/sessions`.
         *
         *     **화면으로 넘기는 방법은 S28 제안이다(README §5 O12, lead 결정 필요).** 응답의 `kiosk_code`(1회용, 10분)를 벽걸이 브라우저의
         *     로그인 화면에 넣으면 `POST /api/v1/session`(`KioskLoginRequest`)이 벽걸이 세션 쿠키를 준다. 세션 식별자 자체를 응답에 싣지 않는 이유:
         *     발급한 사람의 화면·브라우저 기록에 세션이 남지 않게.
         *
         *     감사 `platform:user:manage`(대상 계정·만료 시각, 코드는 가림).
         *
         */
        post: operations["issueKioskSession"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/users/{userId}/password-reset": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 임시 비밀번호 재발급
         * @description 새 임시 비밀번호를 **이 응답에서 한 번만** 준다. 그 계정은 `must_change_password: true`가 되고 세션이 모두 끊긴다(AC-R6·R8).
         *     잠금도 함께 푼다. 최상위 관리자 자신의 비밀번호는 여기서 재설정하지 않는다(`409 platform.iam.superadmin-immutable`) —
         *     `PUT /api/v1/session/password` 또는 root 복구 명령(AC-R13)이다. 비활성 계정은 `409 common.conflict`. 감사 `platform:user:manage`(비밀번호 가림).
         *
         */
        post: operations["resetUserPassword"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/users/{userId}/sessions": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        post?: never;
        /**
         * 그 계정의 세션 모두 끊기 (벽걸이 세션 포함)
         * @description 끊긴 세션의 다음 요청은 `401`이고, 실시간 연결은 1분 안에 닫힌다. 자기 계정에 부르면 이 요청의 세션도 끊긴다.
         *     감사 `platform:user:manage`(끊은 세션 수).
         *
         */
        delete: operations["revokeUserSessions"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/users/{userId}/unlock": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 잠금 해제 (AC-R4)
         * @description `failed_count`를 0으로, `locked_until`을 `null`로. 잠기지 않았어도 `200`(바뀌지 않음, 감사 없음). 감사 `platform:user:manage`.
         */
        post: operations["unlockUser"];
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
         * @description 계정 종류(AC-D2). `superadmin` 최상위 관리자(하나뿐) / `admin` 일반 관리자 / `readonly` 읽기 관리자. 할 수 있는 일은 info.description 표.
         *
         * @enum {string}
         */
        AccountKind: "superadmin" | "admin" | "readonly";
        /**
         * @description `active` / `disabled`(삭제한 계정 — 로그인 불가, 목록에서 기본 숨김, AC-R9)
         * @enum {string}
         */
        AccountState: "active" | "disabled";
        /** 감사 보관 기간 (AC-R20, ADR-0006 §4) */
        AuditRetentionPolicy: {
            /**
             * @description 보관 일수. **기본 365, 하한 183(6개월)** — 하한 밑은 규제 위반이 조용히 생겨 받지 않는다. 상한 3650(10년)은 입력 방어다.
             *
             * @default 365
             */
            retention_days: number;
        };
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /** 벽걸이 코드 로그인 (S28 제안 — README §5 O12) */
        KioskLoginRequest: {
            /** @description `KioskSessionIssued.kiosk_code`. 1회용 — 쓰면 지운다. */
            kiosk_code: string;
        };
        /** 벽걸이 세션 발급 결과 (S28 제안 — README §5 O12) */
        KioskSessionIssued: {
            code_expires_at: components["schemas"]["Timestamp"];
            /** @description 1회용 코드. **이 응답에만 있다.** 10분 안에 벽걸이 브라우저에서 `POST /api/v1/session`으로 바꾼다. */
            kiosk_code: string;
            /** @description 코드로 만든 세션이 끝나는 시각(발급 시각 + `valid_hours`). */
            session_expires_at: components["schemas"]["Timestamp"];
        };
        /** 벽걸이 세션 발급 요청 */
        KioskSessionRequest: {
            /** @description 어느 화면인지(예 "관제실 2번 화면"). 세션 목록에 보인다. */
            label?: string | null;
            /**
             * @description 세션 최대 시간(시간). 기본 168(7일), 상한 168(AC-D8).
             * @default 168
             */
            valid_hours?: number;
        };
        /**
         * 잠금 정책 (AC-D7)
         * @description 출발지 IP 속도 제한(IP당 1분 20회)은 고정이라 여기 없다(AC-N8).
         */
        LockoutPolicy: {
            /**
             * @description 잠금 시간(분). 지나면 자동으로 풀린다. `null`이면 **무기한** — 최상위 관리자만 풀고, 최상위 관리자 자신은 root 복구 명령으로만
             *     풀린다(§4.3.2, 화면이 이 점을 알린다). 상한 10080(7일)은 입력 방어다.
             *
             * @default 10
             */
            duration_minutes: number | null;
            /**
             * @description 연속 실패 몇 번에 잠그나.
             * @default 5
             */
            threshold: number;
        };
        /** @description 로그인 ID. 소문자로 정규화해 저장한다(대문자 입력은 소문자로 바꾼다 — 그래서 패턴은 대문자도 받는다). 3~64자 `[a-z0-9._-]`.
         *     비활성 계정을 포함해 유일하고 다시 쓰지 않는다(AC-R9).
         *      */
        LoginId: string;
        /** 로그인 요청 */
        LoginRequest: components["schemas"]["PasswordLoginRequest"] | components["schemas"]["KioskLoginRequest"];
        /**
         * @description API로 만들거나 바꿀 수 있는 종류. 최상위 관리자는 설치 때만 생긴다(AC-R10).
         * @enum {string}
         */
        ManagedAccountKind: "admin" | "readonly";
        /** 페이지 정보 */
        PageInfo: {
            has_more: boolean;
            /** @description 다음 페이지 커서. 더 없으면 `null`이다. */
            next_cursor?: components["schemas"]["Cursor"] | null;
        };
        /** @description 비밀번호. 길이 상한 128은 해시 비용 폭탄 방지다(§4.3.2 "최대 길이"). 그 밖의 정책은 서버가 `SecuritySettings.password`로 검사한다. */
        Password: string;
        /** 내 비밀번호 바꾸기 */
        PasswordChangeRequest: {
            current_password: components["schemas"]["Password"]; // gitleaks:allow — 타입 선언(값이 아니다)
            new_password: components["schemas"]["Password"]; // gitleaks:allow — 타입 선언(값이 아니다)
        };
        /** ID·비밀번호 로그인 */
        PasswordLoginRequest: {
            /** @description 길이만 본다(모양이 틀려도 `401`로 같게 답한다 — ID 존재를 알리지 않는다, AC-N6). */
            login_id: string;
            password: components["schemas"]["Password"]; // gitleaks:allow — 타입 선언(값이 아니다)
        };
        /**
         * 비밀번호 정책 (AC-D6)
         * @description 고정 규칙(바꿀 수 없다): 최대 128자, 로그인 ID 포함 금지, 같은 문자 4번 이상 연속 금지.
         *
         */
        PasswordPolicy: {
            /**
             * @description 직전 몇 개를 다시 쓰지 못하나.
             * @default 2
             */
            history: number;
            /**
             * @description 변경 주기(일). 지나면 로그인 때 변경을 강제한다. `null`이면 끔.
             * @default 90
             */
            max_age_days: number | null;
            /**
             * @description 영문 대문자·소문자·숫자·특수 중 몇 종 이상.
             * @default 2
             */
            min_char_classes: number;
            /** @default 10 */
            min_length: number;
        };
        /**
         * @description 권한 집합의 항목. **MVP 값은 굵은 권한 4개** `view`·`change`·`export`·`account`다(access.md §4.2, common.yaml §5).
         *     MVP 다음에 권한 문자열(`logs:event:read` 꼴)이 더해진다(AC-D15) — 열거로 닫지 않는다. 화면은 모르는 값을 무시한다.
         *
         * @example view
         * @example change
         * @example export
         * @example account
         */
        Permission: string;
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
         * 보안 정책 (access.md §4.3.2·§4.3.3, AC-D6·D7·D8, ADR-0006 §4)
         * @description 행 하나(`platform.security_settings`). 범위는 access.md 표 그대로다.
         */
        SecuritySettings: {
            audit: components["schemas"]["AuditRetentionPolicy"];
            lockout: components["schemas"]["LockoutPolicy"];
            password: components["schemas"]["PasswordPolicy"]; // gitleaks:allow — 타입 선언(값이 아니다)
            session: components["schemas"]["SessionPolicy"];
            /** @description 응답에만. 요청에 있으면 무시한다. */
            readonly updated_at?: components["schemas"]["Timestamp"] | null;
        };
        /** 지금 세션 (내 정보) */
        SessionInfo: {
            /** @description 이 세션이 늦어도 끝나는 시각(최대 시간). 유휴 만료는 더 이를 수 있다. */
            expires_at: components["schemas"]["Timestamp"];
            /** @description 유휴 만료 길이(초). 벽걸이 세션은 `null`. */
            idle_timeout_seconds?: number | null;
            /** @description 벽걸이 세션인가(유휴 만료 없음). */
            kiosk: boolean;
            /** @description `true`면 비밀번호 변경 화면만 연다(AC-R3) — 1회용·임시 비밀번호이거나 변경 주기가 지났다. */
            must_change_password: boolean;
            /** @description 변경 주기로 비밀번호가 만료되는 시각. 주기를 껐으면 `null`. */
            password_expires_at?: components["schemas"]["Timestamp"] | null; // gitleaks:allow — 타입 선언(값이 아니다)
            /** @description 내 권한 집합(AC-R12). 화면이 메뉴·단추를 숨기는 근거다. 순서는 뜻이 없다. */
            permissions: components["schemas"]["Permission"][];
            user: components["schemas"]["UserSummary"];
        };
        /**
         * 세션 정책 (AC-D8)
         * @description 계정당 동시 세션 5개, 벽걸이 최대 7일은 고정이라 여기 없다(AC-D8·D9).
         */
        SessionPolicy: {
            /** @default 30 */
            idle_minutes: number;
            /** @default 12 */
            max_hours: number;
        };
        /**
         * 세션 하나 (계정 상세의 목록)
         * @description **세션 식별자를 담지 않는다**(AC-N2·N7). `id`는 표시·구분용이고 쿠키로 쓸 수 없다.
         */
        SessionSummary: {
            created_at: components["schemas"]["Timestamp"];
            expires_at: components["schemas"]["Timestamp"];
            id: string;
            kiosk: boolean;
            last_seen_at: components["schemas"]["Timestamp"];
            source_ip?: string | null;
            /** @description 표시용, 256자에서 자른다. 적대적 입력이다 — 화면은 글자로만 보인다. */
            user_agent?: string | null;
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        /**
         * 계정 (최상위 관리자가 보는 모양)
         * @description access.md §4.3.1 `platform.user_account`. 비밀번호 해시는 담지 않는다.
         */
        User: {
            created_at: components["schemas"]["Timestamp"];
            disabled_at?: components["schemas"]["Timestamp"] | null;
            display_name: string;
            /** @description 알람 메일을 받는 주소. 없으면 `null`. */
            email?: string | null;
            /** @description 연속 로그인 실패 수. 성공하면 0. */
            failed_count: number;
            id: components["schemas"]["UserId"];
            kind: components["schemas"]["AccountKind"];
            last_login_at?: components["schemas"]["Timestamp"] | null;
            last_login_ip?: string | null;
            /** @description 지금 잠겼나(AC-R4). */
            locked: boolean;
            /** @description 잠긴 동안 자동으로 풀리는 시각. 안 잠겼거나 **무기한** 잠금(`LockoutPolicy.duration_minutes`가 `null`)이면 `null` — `locked`로 가른다. */
            locked_until?: components["schemas"]["Timestamp"] | null;
            login_id: components["schemas"]["LoginId"];
            must_change_password: boolean;
            password_changed_at?: components["schemas"]["Timestamp"] | null; // gitleaks:allow — 타입 선언(값이 아니다)
            /** @description 권한 집합(MVP는 종류가 정한다 — 편집 경로 없음, AC-D15). */
            permissions: components["schemas"]["Permission"][];
            state: components["schemas"]["AccountState"];
            updated_at?: components["schemas"]["Timestamp"] | null;
        };
        /** 관리자 계정 추가 (AC-R7) */
        UserCreateRequest: {
            display_name: string;
            /** Format: email */
            email?: string | null;
            kind: components["schemas"]["ManagedAccountKind"];
            login_id: components["schemas"]["LoginId"];
        };
        /** 계정 상세 (+ 세션 목록) */
        UserDetail: {
            /** @description 살아 있는 세션(일반 최대 5 + 벽걸이). 최근 순. */
            sessions: components["schemas"]["SessionSummary"][];
            user: components["schemas"]["User"];
        };
        /** @description 계정 내부 ID. 서버가 만들고 **바뀌지 않는다**. 감사의 `actor.id`다(access.md §4.3.1). 불투명 문자열. */
        UserId: string;
        UserListResponse: {
            page: components["schemas"]["PageInfo"];
            users: components["schemas"]["User"][];
        };
        /** 계정 바꾸기 (JSON Merge Patch) */
        UserPatchRequest: {
            display_name?: string;
            /**
             * Format: email
             * @description `null`이면 지운다.
             */
            email?: string | null;
            kind?: components["schemas"]["ManagedAccountKind"];
            state?: components["schemas"]["AccountState"];
        };
        /** 계정 요약 (내 정보) */
        UserSummary: {
            display_name: string;
            email?: string | null;
            id: components["schemas"]["UserId"];
            kind: components["schemas"]["AccountKind"];
            login_id: components["schemas"]["LoginId"];
        };
        /** 계정 + 임시 비밀번호 (한 번만) */
        UserWithTemporaryPassword: {
            /** @description 임시 비밀번호. **이 응답에만 있다**(AC-R7) — 저장소에는 해시만 있다. 로그·감사·지표에 쓰지 않는다(AC-N7).
             *     이것으로 로그인하면 변경만 할 수 있다(AC-R3).
             *      */
            temporary_password: string;
            user: components["schemas"]["User"];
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
        Limit: number;
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
        UserId: components["schemas"]["UserId"];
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
    getSession: {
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
            /** @description 지금 세션 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SessionInfo"];
                };
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    login: {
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
                "application/json": components["schemas"]["LoginRequest"];
            };
        };
        responses: {
            /** @description 로그인했다 */
            200: {
                headers: {
                    /** @description `session=<불투명 식별자>; HttpOnly; SameSite=Strict; Path=/` (`Secure`는 MVP 다음 — AC-D11) */
                    "Set-Cookie": string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SessionInfo"];
                };
            };
            400: components["responses"]["BadRequest"];
            /** @description `platform.iam.invalid-credentials` — ID 또는 비밀번호가 틀렸다. 없는 ID·비활성 계정·틀린 비밀번호를 **가르지 않는다**(AC-N6).
             *     `kiosk_code`가 없거나 만료·사용됨도 같다.
             *      */
            401: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            /** @description `platform.iam.account-locked` — 잠겼다. 비밀번호가 맞을 때만 이 응답이다(AC-N6). `detail`에 풀리는 시각(무기한이면 "최상위 관리자 해제") */
            403: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            429: components["responses"]["TooManyRequests"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    logout: {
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
            /** @description 로그아웃했다 */
            204: {
                headers: {
                    /** @description `session=; Max-Age=0; HttpOnly; SameSite=Strict; Path=/` */
                    "Set-Cookie": string;
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
        };
    };
    changeMyPassword: {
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
                "application/json": components["schemas"]["PasswordChangeRequest"];
            };
        };
        responses: {
            /** @description 바꿨다. 새 세션 */
            200: {
                headers: {
                    /** @description 새 세션 식별자 */
                    "Set-Cookie": string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SessionInfo"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            422: components["responses"]["UnprocessableEntity"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getSecuritySettings: {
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
            /** @description 지금 정책 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SecuritySettings"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
        };
    };
    updateSecuritySettings: {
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
                "application/json": components["schemas"]["SecuritySettings"];
            };
        };
        responses: {
            /** @description 바꾼 정책 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SecuritySettings"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listUsers: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                /** @description 비활성(삭제한) 계정도 보인다. 기본은 숨긴다(AC-R9) */
                include_disabled?: boolean;
                limit?: components["parameters"]["Limit"];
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
            /** @description 계정 목록 — 로그인 ID 순 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["UserListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
        };
    };
    createUser: {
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
                "application/json": components["schemas"]["UserCreateRequest"];
            };
        };
        responses: {
            /** @description 만들었다. **임시 비밀번호는 이 응답에만 있다** */
            201: {
                headers: {
                    /** @description `no-store` */
                    "Cache-Control": string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["UserWithTemporaryPassword"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            409: components["responses"]["Conflict"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getUser: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 계정 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["UserDetail"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    updateUser: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/merge-patch+json": components["schemas"]["UserPatchRequest"];
            };
        };
        responses: {
            /** @description 바꾼 계정 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["User"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    issueKioskSession: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["KioskSessionRequest"];
            };
        };
        responses: {
            /** @description 발급했다. 코드는 이 응답에만 있다 */
            201: {
                headers: {
                    /** @description `no-store` */
                    "Cache-Control": string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["KioskSessionIssued"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            422: components["responses"]["UnprocessableEntity"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    resetUserPassword: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 재발급했다 */
            200: {
                headers: {
                    /** @description `no-store` */
                    "Cache-Control": string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["UserWithTemporaryPassword"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    revokeUserSessions: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 끊었다 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    unlockUser: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                userId: components["parameters"]["UserId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 풀린 계정 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["User"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
