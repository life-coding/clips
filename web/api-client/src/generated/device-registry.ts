/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/device-registry.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/device-types": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 장비 유형 목록 (내장 + 사용자 정의)
         * @description 내장(콘텐츠 팩 `schema/dictionaries/device-type.json`, 코드 1~999)과 사용자 정의(PostgreSQL `data.device_type`, 코드 1000+)를
         *     함께 돌려준다. 폐기된 유형은 `include_retired=true`일 때만 담는다. 정렬은 `code` 오름차순이다.
         *     이 목록은 상한(사용자 정의 1,000개 + 내장)이 작아 페이징하지 않는다.
         *
         */
        get: operations["listDeviceTypes"];
        put?: never;
        /**
         * 사용자 정의 장비 유형 등록
         * @description `DeviceTypeDefinition`(data-query.yaml, A9 확정)의 규칙을 따른다: `name`은 2~32자 `A`–`Z`·`0`–`9`·`_`·`-`, 소문자 입력은
         *     대문자로 바꿔 검사, 유일성은 대소문자 무시·`-`와 `_`를 같은 글자로, `OTHER` 금지. `code`는 server가 1000 이상에서 발급하고
         *     다시 쓰지 않는다.
         *
         *     | 경우 | 응답 |
         *     |---|---|
         *     | 본문 모양이 다르다 | `400 common.bad-request` |
         *     | 같은 `name`이 있다(내장·사용자, 폐기되지 않은 것) | `409 data.ingest.device-type-name-conflict` |
         *     | `default_log_type_id`가 없는 로그 유형이다 | `422 data.ingest.device-type-rejected` |
         *     | 사용자 정의 상한 1,000개(폐기 포함, 코드를 다시 쓰지 않으므로) | `422 data.ingest.device-type-rejected` |
         *
         *     저장하면 설정 리비전을 올린다 — 스냅샷의 `device_types[]`로 ingest에 간다.
         *
         */
        post: operations["createDeviceType"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/device-types/{code}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                code: components["schemas"]["DeviceTypeCode"];
            };
            cookie?: never;
        };
        /** 장비 유형 하나 (폐기된 것 포함) */
        get: operations["getDeviceType"];
        /**
         * 사용자 정의 장비 유형 수정
         * @description 본문 전체로 바꿔 쓴다. `code`는 바뀌지 않는다. 내장 유형(1~999)은 고칠 수 없다(`409 data.ingest.device-type-builtin`).
         *     폐기된 유형은 고칠 수 없다(`409 data.ingest.device-type-retired`). 나머지 규칙은 등록과 같다. 리비전을 올린다.
         *
         */
        put: operations["updateDeviceType"];
        post?: never;
        /**
         * 사용자 정의 장비 유형 폐기 (retired)
         * @description 행을 지우지 않고 `retired: true`로 둔다. 코드는 다시 쓰지 않고, 지난 레코드는 "(삭제된 유형) <ID>"로 보인다(A9).
         *     내장 유형은 `409 data.ingest.device-type-builtin`. **삭제되지 않은 장비가 이 유형을 쓰고 있으면** `409 data.ingest.device-type-in-use`
         *     (`detail`에 장비 수) — 장비의 파서 선택이 갑자기 바뀌지 않게 한다. 이미 폐기됐으면 `204`(멱등). 리비전을 올린다.
         *
         */
        delete: operations["retireDeviceType"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/device-types/{code}/log-types": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                code: components["schemas"]["DeviceTypeCode"];
            };
            cookie?: never;
        };
        get?: never;
        /**
         * 장비 유형에 붙인 사용자 로그 유형 목록을 바꾼다 (S33)
         * @description **내장·사용자 장비 유형 모두** 된다(내장 유형의 다른 칸은 고칠 수 없지만, 붙인 사용자 유형은 관리자 몫이다). 본문 목록으로 통째로 바꾼다 —
         *     빼면 **떼기**다(ingest-config.md §4.14: 뗀 종류의 줄은 다시 처음 보는 종류로 격리된다. 화면은 영향을 먼저 보인다).
         *     기본 제공 묶음은 목록에 넣지 않는다(콘텐츠가 정한다).
         *
         *     | 경우 | 응답 |
         *     |---|---|
         *     | 바꿨다 | `200`, 바뀐 `DeviceType`(`log_types`). 설정 리비전 +1 |
         *     | 폐기된 유형 | `409 data.ingest.device-type-retired` |
         *     | 없는 로그 유형, 기본 제공 묶음을 넣음 | `422 device.registry.unknown-reference` |
         *     | 상한 32(IC-N17) | `422 device.registry.limit-exceeded` |
         *     | 이 유형을 쓰는 장비의 유효 목록 중 하나라도 겹침(§4.12 R5) | `409 data.ingest.selection-conflict` |
         *
         *     감사 이벤트에 **변경 전후 목록**을 남긴다(IC-N18, AC-R15).
         *
         */
        put: operations["putDeviceTypeLogTypes"];
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/devices": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 장비 목록
         * @description 기본 정렬은 `name` 오름차순이다. 삭제된 장비는 `include_deleted=true`일 때만 담는다.
         *
         */
        get: operations["listDevices"];
        put?: never;
        /**
         * 장비 등록
         * @description info.description "검사 규칙과 오류"를 본다. 저장하면 리비전을 올리고 `201`과 `Device`를 돌려준다.
         *     미등록 출발지 표에서 "이 장비 등록"으로 열었다면 등록 뒤 그 출발지는 미등록 목록에서 빠진다.
         *     **등록 전에 받은 로그는 `device_id = 0`으로 이미 저장돼 있다** — 다시 붙이지 않는다(§2.3).
         *
         */
        post: operations["createDevice"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/devices/{deviceId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                deviceId: components["parameters"]["DeviceId"];
            };
            cookie?: never;
        };
        /**
         * 장비 하나
         * @description 삭제된 장비도 돌려준다(`deleted_at`이 있다). 검색 결과의 장비 이름을 풀 때 쓴다(IC-R19).
         */
        get: operations["getDevice"];
        /**
         * 장비 수정
         * @description 본문 전체로 **바꿔 쓴다**(빠진 선택 칸은 기본값이 된다). 검사 규칙은 등록과 같다.
         *     삭제된 장비는 고칠 수 없다(`409 device.registry.deleted`). 토큰은 이 본문으로 바꾸지 않는다(토큰 경로를 쓴다).
         *
         */
        put: operations["updateDevice"];
        post?: never;
        /**
         * 장비 삭제 ("삭제됨"으로 남긴다, IC-R19)
         * @description 행을 지우지 않고 `deleted_at`을 적는다(IC-D14). **저장된 로그는 그대로**이고 검색 결과의 장비 이름도 유지된다.
         *
         *     | 삭제가 하는 일 | |
         *     |---|---|
         *     | 식별 키·허용 출발지 | 대장에서 풀린다. 다른 장비가 같은 키를 등록할 수 있다. 이 장비 출발지의 이후 로그는 미등록이 된다 |
         *     | 토큰 | 모두 폐기한다. 그 토큰으로 오는 HTTP 수집은 `401`이다 |
         *     | 이름 | 풀린다(유일성 검사에서 빠진다). 삭제된 장비는 목록 기본값에서 빠진다 |
         *     | `id` | 다시 쓰지 않는다 |
         *
         *     **멱등이다.** 이미 삭제된 장비를 다시 지우면 `204`다. 없는 `deviceId`는 `404`다. 리비전을 올린다.
         *
         */
        delete: operations["deleteDevice"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/devices/{deviceId}/tokens": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                deviceId: components["parameters"]["DeviceId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * HTTP 수집 토큰 발급 (IC-R17)
         * @description 장비 하나에 HTTP 수집 토큰을 발급한다(ingest.yaml `deviceToken`). **원문은 이 응답에만 있다** — server는 해시만 저장하고
         *     (IC-N6) 다시 보여 줄 수 없다. 잃어버리면 새로 발급하고 옛것을 폐기한다.
         *
         *     | 규칙 | 내용 |
         *     |---|---|
         *     | 원문 | 32바이트 난수(CSPRNG)를 base64url(패딩 없음)로 적은 43자. 앞에 접두어를 붙이지 않는다 |
         *     | 저장 | `SHA-256(원문)`의 16진수. 비교는 상수 시간으로 한다 |
         *     | 상한 | 장비당 활성 토큰 2개(교체하는 동안 둘). 넘으면 `422 device.registry.limit-exceeded` |
         *     | 대상 | 삭제된 장비는 `409 device.registry.deleted` |
         *     | 반영 | 리비전을 올린다. ingest가 그 리비전을 적용한 뒤부터 받는다 |
         *
         *     응답에 `Cache-Control: no-store`를 둔다. 감사 이벤트에는 토큰 `id`만 남긴다.
         *
         */
        post: operations["issueDeviceToken"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/devices/{deviceId}/tokens/{tokenId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                deviceId: components["parameters"]["DeviceId"];
                tokenId: components["schemas"]["DeviceTokenId"]; // gitleaks:allow — 타입 선언(값이 아니다)
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        post?: never;
        /**
         * HTTP 수집 토큰 폐기
         * @description 폐기한 토큰은 ingest가 그 리비전을 적용한 뒤부터 `401`이다. **멱등이다** — 없거나 이미 폐기한 토큰이면 `204`다.
         *     없는 `deviceId`는 `404`다. 리비전을 올린다.
         *
         */
        delete: operations["revokeDeviceToken"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/devices/outages": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 기간 안 장비별 수신 끊긴 시간 (RP-R10, H39)
         * @description 보고서 머리 "기간 안 n대 수신 끊김(합계 h시간)"과 장비별 끊긴 시간 위젯(콘텐츠 원천 `device_outages`)의 값.
         *
         *     **끊김 기록:** server가 장비별 마지막 수신(`/devices/status`와 같은 값)을 보며, 마지막 수신 뒤 그 장비의 끊김 기준
         *     (`/devices/status`의 장비 행 `stale_after_seconds`와 같은 값 — 학습한 평소 간격, 없으면 기본 기준)이 지나면 끊김 하나를 연다(시작 = 마지막 수신 시각). 다시 받으면 닫는다(끝 = 다시 받은 것을 본 시각, 수 초 늦을 수 있다).
         *     끊김은 PostgreSQL(`device` 스키마)에 남고 400일 지나면 지운다. 기록을 시작하기 전(`recorded_since` 앞)의 끊김은 모른다.
         *     server가 멈춰 있던 동안 회복한 끊김은 다음 기동 때 그때 시각으로 닫는다(길게 잡힌다).
         *
         *     끊긴 시간은 `[from, to)`에 걸친 부분만 센다. 아직 열린 끊김은 지금(또는 `to`)까지다. 한 번도 받지 않은 장비, 삭제된 장비는
         *     담지 않는다. 정렬은 끊긴 시간 내림차순, 같으면 `device_id` 오름차순.
         *
         */
        get: operations["listDeviceOutages"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/devices/status": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 장비별 마지막 수신·EPS·상태 (IC-R10)
         * @description | 값 | 어디서 |
         *     |---|---|
         *     | `eps`, 최근 `last_received_at` | ingest 지표(`IngestMetrics.by_device[]`, `include=devices`) → server 메모리. ingest 여럿은 EPS를 더하고 시각은 가장 늦은 것 |
         *     | `last_received_date` | ClickHouse 일 요약(`rollup_device_types_1d`의 `device_id`). 재기동 뒤에도 남는 "마지막으로 받은 날" (IC-D8) |
         *
         *     `state` 판단(server): 메모리의 `last_received_at`이 **그 장비의 끊김 기준**(장비 행 `stale_after_seconds`) 안이면
         *     `receiving`, 그보다 오래됐거나 메모리에 없고 일 요약에 날짜가 있으면 `stale`(끊김), 둘 다 없으면 `never`(받은 적 없음).
         *     ingest 지표를 못 받는 동안은 `unknown`이다 — "끊김"으로 그리지 않는다.
         *
         *     **끊김 기준(한 정의):** 알람 `sys.device_log_gap`과 같은 문턱이다 — 평소 수신 간격을 배운 장비(본 지 1주 이상)는
         *     `max(2 × 지금 요일·시각대의 평소 간격(최대 하루), 기본 기준)`, 아직 못 배운 장비는 기본 기준(응답 `stale_after_seconds`,
         *     기본 300초, 설정 `data.ingest.device_status.stale_after`). 화면(Monitor·System Devices·Dashboard), 끊김 기록(`/devices/outages`),
         *     알람이 모두 이 기준을 쓴다. `never`(받은 적 없음)는 끊김이 아니다 — 화면은 따로 세고, 끊김 기록·알람에도 들어가지 않는다.
         *
         *     삭제된 장비는 담지 않는다. 기본 정렬은 `device_id` 오름차순이다.
         *
         */
        get: operations["listDeviceReceiveStatus"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/devices/unregistered": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 미등록 출발지 목록 (IC-R5)
         * @description 등록된 어느 장비와도 맞지 않은 출발지다. ingest마다 상한 있는 표로 세고(ops-metrics.yaml `IngestMetrics.unregistered`)
         *     server가 모든 ingest의 표를 **출발지 IP로 합친다**(건수는 더하고 처음 시각은 가장 이른 것, 마지막 시각·호스트 이름·리스너는
         *     가장 늦은 것). 메모리에만 있고 PostgreSQL에 쓰지 않는다(IC-D5) — ingest를 재기동하면 그 ingest 몫은 처음부터 센다.
         *
         *     server는 **지금 등록된 장비와 맞는 출발지를 뺀다**(ingest가 아직 새 리비전을 적용하지 않아 센 것 포함). 기본 정렬은
         *     `last_seen` 내림차순이다. 화면의 "이 장비 등록"은 행의 값으로 `DeviceSpec`을 채운다.
         *
         */
        get: operations["listUnregisteredSources"];
        put?: never;
        post?: never;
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
        /** @description 시스템이 발급한다. 등록 요청에 적지 않는다 */
        code: number;
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /** 장비 */
        Device: {
            created_at: components["schemas"]["Timestamp"];
            /** @description 삭제됨으로 표시한 시각(IC-R19). 사용 중이면 `null`. */
            deleted_at: components["schemas"]["Timestamp"] | null;
            device_type_code: components["schemas"]["DeviceTypeCode"];
            /** @description 장비 유형 ID(예 `NGFW`). 폐기된 유형이면 그 ID 그대로. */
            device_type_name?: string | null;
            /** @description **이관 중(S33) — 옛 칸.** 실제로 쓰는 로그 유형(장비 → 장비 유형 기본 순으로 푼 값). 둘 다 없으면 `null` — 이 장비의 줄은 봉투만 읽고
             *     본문은 원문으로 저장한다(§4.3 3단계). 목록이 생긴 뒤에는 `effective_log_types`의 첫 유형이다.
             *      */
            effective_log_type_id: components["schemas"]["LogTypeRef"] | null;
            /** @description (S33) **유효 목록**(info "로그 유형 목록") — ingest가 줄마다 이 안에서 고르는 순서 그대로. 비면 이 장비의 줄은 모두 처음 보는 형식·종류다.
             *     구현(H40) 전의 server는 이 칸을 내지 않는다.
             *      */
            effective_log_types?: components["schemas"]["LogTypeListEntry"][];
            enabled: boolean;
            id: components["schemas"]["DeviceId"];
            ident_mode: components["schemas"]["IdentMode"];
            /** @description (S33) "로그 유형 N종(기본 a · 추가 b)"의 수. 구현(H40) 전의 server는 이 칸을 내지 않는다. */
            log_kinds?: components["schemas"]["LogKindSummary"];
            /** @description 장비에 직접 정한 로그 유형. 없으면 `null`. */
            log_type_id: components["schemas"]["LogTypeRef"] | null;
            /** @description (S33) 이 장비에만 붙인 로그 유형. 없으면 빈 목록. */
            log_type_ids?: components["schemas"]["LogTypeRef"][];
            /** @description 정규화한 값(IP 축약, CIDR 네트워크 주소). 호스트 이름·헤더 ID는 등록한 글자 그대로. */
            match: components["schemas"]["MatchKeys"];
            name: string;
            /**
             * Format: int64
             * @description 이 장비를 마지막으로 바꾼 설정 리비전(ingest-config.yaml "리비전").
             */
            revision: number;
            site_id: components["schemas"]["SiteId"];
            /** @description 테넌트 번호(ADR-0002). 호출자 범위에서 정한다. 온프레미스 0. */
            tenant_id: number;
            timezone: string | null;
            /** @description 활성 토큰 목록(원문 없음). 폐기한 토큰은 담지 않는다. */
            tokens: components["schemas"]["DeviceToken"][];
            updated_at: components["schemas"]["Timestamp"];
            /** @description (S33) 장비 유형의 로그 유형 목록을 쓰나. `false`면 화면은 "기본 제공 종류를 읽지 않는다"를 경고로 보인다(이관, §4.16). */
            use_device_type_log_types?: boolean;
        };
        /**
         * Format: int64
         * @description 장비 번호. server가 발급하고 다시 쓰지 않는다. 레코드의 `device_id`(uint64, spec/journal/record.proto)와 같은 값이다.
         *     0은 "미등록"이라 쓰지 않는다. JSON 숫자의 정밀도(브라우저)를 위해 2^53 − 1을 넘지 않는다.
         *
         */
        DeviceId: number;
        DeviceListResponse: {
            devices: components["schemas"]["Device"][];
            page: components["schemas"]["PageInfo"];
            /**
             * Format: int64
             * @description 이 목록을 읽은 설정 리비전.
             */
            revision: number;
        };
        DeviceOutage: {
            device_id: components["schemas"]["DeviceId"];
            device_type_code: components["schemas"]["DeviceTypeCode"];
            name: string;
            /** @description 지금도 끊겨 있다. */
            open: boolean;
            /** @description 기간 안 끊긴 시간(초). */
            outage_seconds: number;
            /** @description 기간에 걸친 끊김 수. */
            outages: number;
        };
        DeviceOutageListResponse: {
            devices: components["schemas"]["DeviceOutage"][];
            from: components["schemas"]["Timestamp"];
            /** @description `limit`에 걸려 줄이 잘렸다. */
            has_more: boolean;
            /** @description 끊김 기록을 시작한 시각(가장 이른 기록 또는 기록기가 처음 돈 시각). 이보다 앞의 끊김은 모른다. 모르면 `null`. */
            recorded_since: components["schemas"]["Timestamp"] | null;
            /** @description 기본 끊김 기준(초) — `/devices/status`의 응답 `stale_after_seconds`와 같다. 평소 간격을 배운 장비는 그 장비의 기준(더 길 수 있다)으로 끊김을 연다. */
            stale_after_seconds: number;
            summary: {
                /** @description 기간 안에 끊김이 있던 장비 수. */
                devices: number;
                /** @description 그 장비들의 끊긴 시간 합(초). */
                total_seconds: number;
            };
            to: components["schemas"]["Timestamp"];
        };
        /**
         * @description `receiving` 수신 중 / `stale` 끊김(받은 적은 있다) / `never` 받은 적 없음 / `unknown` ingest 지표를 못 받아 모른다
         *
         * @enum {string}
         */
        DeviceReceiveState: "receiving" | "stale" | "never" | "unknown";
        DeviceReceiveStatus: {
            device_id: components["schemas"]["DeviceId"];
            device_type_code: components["schemas"]["DeviceTypeCode"];
            /** @description 최근 EPS(ingest 합). 모르면 `null`(0이 아니다). */
            eps: number | null;
            /** @description server 메모리(ingest 지표)의 마지막 수신 시각. server·ingest 재기동 뒤 받은 적 없으면 `null`. */
            last_received_at: components["schemas"]["Timestamp"] | null;
            /**
             * Format: date
             * @description ClickHouse 일 요약의 마지막 수신 날짜(UTC 날짜, `YYYY-MM-DD`). 없거나 조회 실패면 `null`.
             */
            last_received_date: string | null;
            name: string;
            /**
             * Format: int64
             * @description (S33) 이 장비의 줄 중 **읽지 못한**(파싱 실패, `FLAG_PARSE_FAILED`) 누적 수 — ingest 기동 뒤 누적(ops-metrics `DeviceCounter.parse_failed_total`의 합).
             *     장비 패널 "로그 확인"의 "읽지 못한 줄"(IC-R28). 모르면(옛 ingest) 생략한다.
             *
             */
            parse_failed_total?: number;
            /**
             * Format: int64
             * @description (S33) 이 장비의 줄 중 일부만 매핑한 누적 수. 모르면 생략한다.
             */
            parse_partial_total?: number;
            /** @description 이 장비의 끊김 기준(초) — `state` 판단에 쓴 값(위 "끊김 기준"). 평소 간격을 배운 장비는 기본 기준보다 길 수 있다.
             *     없으면(옛 server) 응답의 `stale_after_seconds`를 쓴다.
             *      */
            stale_after_seconds?: number;
            state: components["schemas"]["DeviceReceiveState"];
        };
        /** 장비 등록·수정 본문 */
        DeviceSpec: {
            device_type_code: components["schemas"]["DeviceTypeCode"];
            /**
             * @description 사용 여부. 기본 `true`. **수신 경로에서의 뜻은 정해지지 않았다**(S5 PR "결정 필요"). 정해질 때까지 ingest는 이 칸을
             *     식별에 쓰지 않는다(사용 중과 같게 식별·저장한다). 화면의 끊김 알림에서만 뺀다.
             *
             * @default true
             */
            enabled?: boolean;
            ident_mode?: components["schemas"]["IdentMode"];
            /** @description **이관 중(S33) — 옛 칸.** 이 장비의 로그 유형. `null`이거나 생략하면 장비 유형의 기본 로그 유형(IC-R6).
             *     server는 info "로그 유형 목록"의 이관 규칙으로 `use_device_type_log_types`·`log_type_ids`로 바꿔 저장한다. `log_type_ids`와 함께 보내면 `400`.
             *      */
            log_type_id?: components["schemas"]["LogTypeRef"] | null;
            /** @description (S33) 이 장비에**만** 붙인 로그 유형(사용자 유형). 장비 유형 목록 뒤에 이 순서로 붙는다. 생략하면 바꾸지 않는다(수정) / 빈 목록(등록).
             *     `null`은 빈 목록과 같다. 상한 8(IC-N17) — 넘으면 `422 device.registry.limit-exceeded`. 겹치면 `409 data.ingest.selection-conflict`.
             *      */
            log_type_ids?: components["schemas"]["LogTypeRef"][] | null;
            match?: components["schemas"]["MatchKeys"];
            /** @description 화면 이름. 앞뒤 공백을 지운 뒤 1~64자. 테넌트 안에서 유일(삭제되지 않은 장비끼리). */
            name: string;
            /** @description 생략하면 0(온프레미스 기본 사이트). */
            site_id?: components["schemas"]["SiteId"];
            /** @description 장비 시간대(IANA 이름, 예: `Asia/Seoul`, IC-R8). 시각에 시간대가 없는 형식(RFC 3164 등)을 이 시간대로 읽는다.
             *     `null`이거나 생략하면 어플라이언스 시간대. 시각 안에 시간대가 있으면 그 값이 앞선다(§4.3).
             *      */
            timezone?: string | null;
            /**
             * @description (S33) 장비 유형의 로그 유형 목록을 쓰나. 기본 `true`. `false`면 이 장비는 `log_type_ids`만 읽는다 — 기본 제공 종류를 읽지 않는다
             *     (이관으로만 생기는 경우, IC-Q37).
             *
             * @default true
             */
            use_device_type_log_types?: boolean;
        };
        DeviceStatusListResponse: {
            collected_at: components["schemas"]["Timestamp"];
            devices: components["schemas"]["DeviceReceiveStatus"][];
            /** @description ClickHouse 일 요약을 읽었는가. `false`면 `last_received_date`가 모두 `null`이다. */
            history_available?: boolean;
            page: components["schemas"]["PageInfo"];
            /** @description 기본 끊김 기준(초) — 평소 간격을 아직 못 배운 장비의 기준이고 배운 장비 기준의 바닥값이다. 기본 300. 장비마다의 기준은 장비 행 `stale_after_seconds`. */
            stale_after_seconds: number;
        };
        /** 토큰 정보 (원문 없음) */
        DeviceToken: {
            created_at: components["schemas"]["Timestamp"];
            id: components["schemas"]["DeviceTokenId"];
            label?: string | null;
            /** @description ingest가 이 토큰으로 마지막으로 받은 시각(지표로 모은 값, 분 단위로 늦을 수 있다). 쓴 적 없으면 `null`. */
            last_used_at?: components["schemas"]["Timestamp"] | null;
        };
        /** @description 토큰 번호(불투명). 원문이 아니다. */
        DeviceTokenId: string;
        DeviceTokenRequest: {
            /** @description 사람이 구분하려고 붙이는 이름(예 `2026-12 교체`). 비밀정보를 넣지 않는다. */
            label?: string;
        };
        /**
         * 장비 유형 (조회 모양)
         * @description `DeviceTypeDefinition`(data-query.yaml, A9 확정)의 칸에 기본 로그 유형과 리비전을 더한 것이다. 칸의 규칙은 그 스키마의
         *     속성을 그대로 참조한다(`DeviceTypeDefinition`은 닫힌 잎이라 `allOf`로 넓힐 수 없다). 내장 유형의 `default_log_type_id`는
         *     콘텐츠 팩이 정한다.
         *
         */
        DeviceType: {
            code: components["schemas"]["code"];
            default_log_type_id: components["schemas"]["LogTypeRef"] | null;
            display_name: components["schemas"]["display_name"];
            /** @description (S33) 이 장비 유형 목록의 종류 수. */
            log_kinds?: components["schemas"]["LogKindSummary"];
            /** @description (S33) **장비 유형 목록** — 기본 제공 묶음(`via: content`) + 붙인 사용자 유형(`via: device_type`), 줄마다 고르는 순서 그대로.
             *     구현(H40) 전의 server는 이 칸을 내지 않는다.
             *      */
            log_types?: components["schemas"]["LogTypeListEntry"][];
            name: components["schemas"]["name"];
            ocsf_device_type_id?: components["schemas"]["ocsf_device_type_id"];
            origin: components["schemas"]["origin"];
            retired: components["schemas"]["retired"];
            /**
             * Format: int64
             * @description 사용자 정의 유형을 마지막으로 바꾼 설정 리비전. 내장 유형은 `null`.
             */
            revision?: number | null;
        };
        /** @description 장비 유형 코드(레코드 `device_type` uint32). 내장 1~999, 사용자 정의 1000 이상. 0은 미지정이라 쓰지 않는다. */
        DeviceTypeCode: number;
        DeviceTypeListResponse: {
            device_types: components["schemas"]["DeviceType"][];
        };
        /** 장비 유형에 붙인 사용자 유형 목록 (S33, `PUT /api/v1/device-types/{code}/log-types`) */
        DeviceTypeLogTypes: {
            /** @description 붙일 사용자 유형(이 순서). 기본 제공 묶음은 넣지 않는다(콘텐츠가 정한다 — 넣으면 `422`). 상한 32(IC-N17). */
            log_type_ids: components["schemas"]["LogTypeRef"][];
        };
        /**
         * 사용자 정의 장비 유형 등록·수정 본문
         * @description `DeviceTypeDefinition`(data-query.yaml)에서 사용자가 적는 칸만 받는다(`code`·`origin`·`retired`는 server가 정한다).
         *     `name`은 소문자도 받아 대문자로 바꾼 뒤 `DeviceTypeDefinition.name` 규칙으로 검사한다.
         *
         */
        DeviceTypeSpec: {
            /** @description **이관 중(S33) — 옛 칸.** 이 장비 유형의 기본 로그 유형(IC-R6 2단계). `null`이면 기본이 없다 — 장비에 로그 유형을 직접 정해야 본문을 읽는다.
             *     server는 `log_type_ids: [이 값]`으로 바꿔 저장한다. `log_type_ids`와 함께 보내면 `400`.
             *      */
            default_log_type_id?: components["schemas"]["LogTypeRef"] | null;
            display_name: string;
            /** @description (S33) 이 장비 유형에 붙일 사용자 유형(장비 등록 패널의 "＋ 새 장비 유형"은 보통 비워 만든다 — 사용자 장비 유형의 기본 제공 묶음은 없다).
             *     `PUT …/{code}/log-types`와 같은 규칙. 생략하면 바꾸지 않는다(수정) / 빈 목록(등록).
             *      */
            log_type_ids?: components["schemas"]["LogTypeRef"][] | null;
            name: string;
            ocsf_device_type_id?: number | null;
        };
        display_name: string;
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
        /** @description IP 주소 하나. IPv4 점 표기 또는 IPv6(RFC 4291 표기). server는 저장 전에 정규화한다(IPv4-mapped IPv6 → IPv4,
         *     IPv6는 RFC 5952 소문자 축약). 존 ID(`%eth0`)는 받지 않는다.
         *      */
        IpAddress: string;
        /** @description IP 주소 하나 또는 CIDR(`10.0.0.0/24`, `2001:db8::/32`). 호스트 비트가 서 있으면 server가 네트워크 주소로 맞춘다. */
        IpOrCidr: string;
        /** 발급한 토큰 (원문 포함, 한 번만) */
        IssuedDeviceToken: {
            created_at: components["schemas"]["Timestamp"];
            device_id: components["schemas"]["DeviceId"];
            id: components["schemas"]["DeviceTokenId"];
            label?: string | null;
            /**
             * Format: int64
             * @description 이 발급으로 오른 설정 리비전. ingest가 이 리비전을 적용한 뒤부터 토큰이 통한다.
             */
            revision: number;
            /** @description **원문.** 이 응답에만 있다. 장비의 HTTP 송신 설정에 `Authorization: Bearer <token>`으로 넣는다(ingest.yaml).
             *     화면은 복사 단추와 "다시 볼 수 없다" 안내를 보이고, 화면 상태·로그·URL에 남기지 않는다.
             *      */
            token: string;
        };
        /** 로그 종류 수 (S33, "로그 유형 N종(기본 a · 추가 b)") */
        LogKindSummary: {
            /** @description 기본 제공 묶음에 든 종류 수. */
            builtin: number;
            /** @description 사용자 유형 수(유형 하나 = 종류 하나). */
            custom: number;
            total: number;
        };
        /** 로그 유형 목록의 한 항목 (S33) */
        LogTypeListEntry: {
            /** @description 화면 이름. 모르면(지워진 유형 등) `null`. */
            display_name?: string | null;
            /** @description 이 유형이 가진 로그 종류(모듈) 수. 사용자 유형은 1. */
            kinds: number;
            /** @description 로그 유형 ID. 기본 제공은 파서 id(묶음), 사용자 유형은 log-onboarding.yaml `LogTypeId`. */
            log_type_id: components["schemas"]["LogTypeRef"];
            /**
             * @description `builtin` 기본 제공 묶음 / `custom` 화면에서 만든 유형(log-onboarding.yaml `LogTypeOrigin`과 같은 값)
             * @enum {string}
             */
            origin: "builtin" | "custom";
            /**
             * @description `content` 장비 유형의 기본 제공 묶음 / `device_type` 장비 유형에 붙인 것 / `device` 이 장비에만 붙인 것
             * @enum {string}
             */
            via: "content" | "device_type" | "device";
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
        /** @description 장비 유형 ID(대문자 저장 모양). 유일성은 대소문자 무시, `-`와 `_`를 같은 글자로 본다 */
        name: string;
        ocsf_device_type_id: number | null;
        /** @enum {string} */
        origin: "builtin" | "custom";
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
         * @description 지운(폐기) 유형이면 `true`. 코드는 다시 쓰지 않는다
         * @default false
         */
        retired: boolean;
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
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        UnregisteredListResponse: {
            counters: {
                /**
                 * Format: int64
                 * @description 상한 때문에 ingest들이 잊은 출발지 수의 합.
                 */
                evicted_total: number;
                ingests_expected: number;
                /** @description 표를 받은 ingest 수. `ingests_expected`보다 작으면 목록이 모자랄 수 있다. */
                ingests_reporting: number;
                /** @description ingest 하나가 기억하는 출발지 상한(65,536). */
                limit_per_ingest: number;
                /** @description 합친 뒤 미등록 출발지 수(등록 장비와 맞는 것은 뺀 값). */
                total: number;
            };
            page: components["schemas"]["PageInfo"];
            sources: components["schemas"]["UnregisteredSource"][];
        };
        /** 미등록 출발지 하나 (server가 합친 값) */
        UnregisteredSource: {
            /**
             * Format: int64
             * @description 카운터를 시작한 뒤 이 출발지에서 받은 줄 수(ingest 합).
             */
            event_count: number;
            first_seen: components["schemas"]["Timestamp"];
            /** @description 짐작한 장비 유형. 미등록 줄은 봉투만 읽으므로(IC-D3) server는 짐작하지 않고 `null`을 준다. 화면이 저장된 샘플로
             *     짐작해 보일 자리다. 값이 있어도 **제안일 뿐**이다.
             *      */
            guessed_device_type_code?: components["schemas"]["DeviceTypeCode"] | null;
            /** @description 로그 헤더의 장비 ID. 미등록은 봉투만 읽으므로(IC-D3) 지금은 늘 `null`이다. */
            header_device_id?: string | null;
            /** @description 마지막으로 본 syslog HOSTNAME. **적대적 입력** — 화면은 글자로만 보인다. 없으면 `null`. */
            hostname?: string | null;
            last_seen: components["schemas"]["Timestamp"];
            /** @description 마지막으로 받은 리스너. */
            listener_id?: string | null;
            source_ip: components["schemas"]["IpAddress"];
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
        DeviceId: components["schemas"]["DeviceId"];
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
    listDeviceTypes: {
        parameters: {
            query?: {
                include_retired?: boolean;
                origin?: "builtin" | "custom";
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
            /** @description 장비 유형 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceTypeListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    createDeviceType: {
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
                "application/json": components["schemas"]["DeviceTypeSpec"];
            };
        };
        responses: {
            /** @description 등록했다 */
            201: {
                headers: {
                    /** @description `/api/v1/device-types/{code}` */
                    Location?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceType"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getDeviceType: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                code: components["schemas"]["DeviceTypeCode"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 장비 유형 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceType"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    updateDeviceType: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                code: components["schemas"]["DeviceTypeCode"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["DeviceTypeSpec"];
            };
        };
        responses: {
            /** @description 고쳤다 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceType"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    retireDeviceType: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                code: components["schemas"]["DeviceTypeCode"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 폐기했다 (또는 이미 폐기됨) */
            204: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    putDeviceTypeLogTypes: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                code: components["schemas"]["DeviceTypeCode"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["DeviceTypeLogTypes"];
            };
        };
        responses: {
            /** @description 바꿨다 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceType"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listDevices: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                device_type_code?: components["schemas"]["DeviceTypeCode"];
                include_deleted?: boolean;
                limit?: components["parameters"]["Limit"];
                /** @description 이름에 이 글자가 들어간 장비(대소문자 무시). 식별 키(IP·호스트 이름)도 같은 값과 비교한다. */
                q?: string;
                site_id?: components["schemas"]["SiteId"];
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
            /** @description 장비 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createDevice: {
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
                "application/json": components["schemas"]["DeviceSpec"];
            };
        };
        responses: {
            /** @description 등록했다 */
            201: {
                headers: {
                    /** @description `/api/v1/devices/{deviceId}` */
                    Location?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Device"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getDevice: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                deviceId: components["parameters"]["DeviceId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 장비 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Device"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    updateDevice: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                deviceId: components["parameters"]["DeviceId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["DeviceSpec"];
            };
        };
        responses: {
            /** @description 고쳤다 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Device"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    deleteDevice: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                deviceId: components["parameters"]["DeviceId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 삭제됨으로 표시했다 (또는 이미 삭제됨) */
            204: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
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
    issueDeviceToken: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                deviceId: components["parameters"]["DeviceId"];
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["DeviceTokenRequest"];
            };
        };
        responses: {
            /** @description 발급했다. 원문은 지금만 볼 수 있다 */
            201: {
                headers: {
                    /** @description `no-store` */
                    "Cache-Control"?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["IssuedDeviceToken"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    revokeDeviceToken: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                deviceId: components["parameters"]["DeviceId"];
                tokenId: components["schemas"]["DeviceTokenId"]; // gitleaks:allow — 타입 선언(값이 아니다)
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 폐기했다 (또는 이미 없었다) */
            204: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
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
    listDeviceOutages: {
        parameters: {
            query: {
                /** @description 이 유형 코드 중 하나인 장비만(`/devices/status`와 같다). */
                device_type_code?: components["schemas"]["DeviceTypeCode"][];
                from: components["schemas"]["Timestamp"];
                /** @description 장비 줄 수 상한. 요약(`summary`)은 상한과 무관하게 모든 장비를 센다. */
                limit?: number;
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
            /** @description 장비별 끊긴 시간 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceOutageListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listDeviceReceiveStatus: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                /** @description 이 유형 코드 중 하나인 장비만(H37). 여러 번 줄 수 있다(`?device_type_code=1&device_type_code=2`). 생략하면 모든 유형.
                 *     화면은 장비 유형 보기의 자리에서 보기의 유형(content.yaml `BoardView.device_types`)을 넣는다(spec/content/README.md §4.2 7번).
                 *     등록되지 않았거나 폐기된 코드는 오류가 아니다 — 그 코드의 장비가 없을 뿐이다.
                 *      */
                device_type_code?: components["schemas"]["DeviceTypeCode"][];
                limit?: components["parameters"]["Limit"];
                state?: components["schemas"]["DeviceReceiveState"];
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
            /** @description 장비별 수신 상태 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceStatusListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listUnregisteredSources: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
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
            /** @description 미등록 출발지 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["UnregisteredListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
}
