/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/content.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/content/boards": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 화면 목록 (메뉴 만들기)
         * @description 콘텐츠 팩의 화면 목록이다. 메뉴는 이 목록의 `menu`로 만든다(security-content.md §4.6 규칙 2).
         *     `menu` 인자를 주면 그 구역의 메뉴 화면만, 없으면 메뉴에 없는(드릴다운 전용) 화면까지 전부 준다.
         *
         *     정렬: `menu.section`(dashboard → monitor → analysis → report) → `menu.order` → `id`. 메뉴 없는 화면은 맨 뒤, `id` 순.
         *     화면 수는 콘텐츠가 정하는 작은 수(최대 64)라 **페이징하지 않는다.**
         *
         *     내장 화면(Monitor › Devices·System, Analysis › Statistics 등)은 이 목록에 없다. 화면이 콘텐츠 화면과
         *     섞는 순서는 spec/content/README.md §4.6이다.
         *
         */
        get: operations["listContentBoards"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/content/boards/{boardId}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 화면 하나 — 배치와 펼친 위젯 정의
         * @description 화면 하나를 그리는 데 필요한 전부다: 공통 기간·장비 고르개·인자, 12칸 격자 배치, 배치에 쓰인 위젯의
         *     **펼친** 정의(상수 풀림, 이름 → 코드, 조건 합침, 사용 가능 여부). 같은 위젯을 두 자리에 놓아도
         *     `widgets`에는 한 번만 든다.
         *
         *     모르는 `boardId`는 `404`다. `enabled: false`인 화면도 `200`으로 준다(장비 등록 안내를 그리려고).
         *
         */
        get: operations["getContentBoard"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/content/entities": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 개체 사전 (옆 패널·조사 화면, S11-IA)
         * @description 콘텐츠 팩의 개체 종류 목록이다(spec/content/README.md §4.19, constants.json `entities`). Analysis › 조사
         *     (`#/analysis/investigate?entity=<종류>&v=<값>`, SC2-D18)의 종류 고르개와, 주소 `peek=<종류>:<값>`을 다시 열 때 쓴다.
         *     화면 안의 값 → 개체 판정은 이 목록이 아니라 위젯의 `interaction`(server가 푼 것)으로 한다.
         *
         *     정렬: `order` → 종류 이름. 수가 작아(최대 16) 페이징하지 않는다. 옆 패널·전체 화면 화면은 `GET /api/v1/content/boards/{boardId}`로 읽는다.
         *
         */
        get: operations["listContentEntities"];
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
        /** @enum {string|null} */
        ActionKindOrNull: "filter" | "exclude" | "peek" | "search" | "open" | "time_zoom" | "expand" | null;
        /**
         * @description 룰 ID. 기본 룰은 콘텐츠 ID(spec/content alert-rule.schema.json `AlertRuleId`, 예: `sys.device_log_gap`), 사용자 룰은 server가 발급하는
         *     `user.<번호>`(번호는 다시 쓰지 않는다). 지운 룰의 ID를 다른 룰이 받지 않게 — 옛 알람의 `rule_id`가 엉뚱한 룰을 가리키지 않는다.
         *
         * @example fw.mass_block_same_src
         * @example user.1024
         */
        AlertRuleId: string;
        /**
         * @description spec/content alert-rule.schema.json `AlertRuleKind`와 같은 값(AL-R7·AL-D17·AL-D22).
         * @enum {string}
         */
        AlertRuleKind: "realtime" | "periodic" | "health";
        /**
         * 기간 알람 요약 원천(펼친 것) — FX12, RP-G1
         * @description `GET /api/v1/alerts/summary`(alerting.yaml `summarizeAlerts`)의 질의 인자. 화면 기간을 `from`·`to`로 더하고, 장비 유형 보기의
         *     `global`이 아닌 자리와 장비 유형 탭 보드에서는 유형 코드를 `device_type_code`로 넣는다(`alerts`와 같다). 결과는 한 행이고 칸은
         *     `AlertPeriodSummary`의 `raised`·`resolved`·`open_at_end`·`mean_resolve_seconds`다(spec/content/README.md §4.36).
         *
         */
        AlertSummaryWidgetSource: {
            /** @enum {string} */
            compare: "none" | "previous_period";
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "alert_summary";
            query: {
                /** @description 룰 종류(콘텐츠 `rule_kind`). 없으면 모두. */
                kind?: components["schemas"]["AlertRuleKind"][];
            };
        };
        /**
         * 알람 목록 요청 하나
         * @description `GET /api/v1/alerts`의 질의 인자(배열은 `explode` — 값마다 한 번). `sort`·`limit`은 `AlertsWidgetSource`에 있다.
         */
        AlertsWidgetQuery: {
            condition_state?: components["schemas"]["ConditionState"];
            handling_state: components["schemas"]["HandlingState"][];
            kind?: components["schemas"]["AlertRuleKind"][];
            rule_id?: components["schemas"]["AlertRuleId"];
            severity?: components["schemas"]["Severity"][];
        };
        /**
         * 알람 원천(펼친 것) — CC1, A27
         * @description `GET /api/v1/alerts`(alerting.yaml `listAlerts`)의 요청 목록. 콘텐츠 `rule_ids`가 있으면 룰마다 하나, 없으면 하나다(1~3).
         *     server는 콘텐츠 `handling_state`가 없으면 열린 알람(`new`·`acknowledged`·`assigned`)으로 채운다. 결과 칸은 alerting.yaml `Alert`의
         *     홑값 속성 + 숫자 타일·막대의 `row_count`(spec/content/README.md §4.35).
         *
         */
        AlertsWidgetSource: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "alerts";
            /** @description 요청마다의 `limit` 인자이자 합친 뒤 그릴 행 수 상한. 1~1000(common.yaml `Limit`). */
            limit: number;
            queries: components["schemas"]["AlertsWidgetQuery"][];
            /**
             * @description `none` = 기간 없음, `board` = 화면 기간을 `from`·`to`로(`last_at`에 걸린다).
             * @enum {string}
             */
            range: "none" | "board";
            /**
             * @description 요청마다의 `sort` 인자이자 합친 행을 다시 늘어놓는 순서(alerting.yaml `listAlerts` — `severity`는 심각도 내림차순 → `last_at` 내림차순).
             * @enum {string}
             */
            sort: "severity" | "last_at" | "first_at";
        };
        /** 화면 하나(펼친 것) */
        Board: {
            /** @description 탭 보드의 탭 머리 상태 숫자(J39, spec/content/README.md §4.34 — 보기 `badge`와 같은 모양·뜻). 위젯은 이 보드에서 펼친 것(`widgets`에 있다).
             *     `menu.tab`이 있는 장비 유형 탭은 `device_status` 위젯에 보드 `device_types`의 코드를 `device_type_code`로 넣는다(README §4.2).
             *     없거나 빠졌으면 머리 숫자를 그리지 않는다.
             *      */
            badge?: components["schemas"]["ViewBadge"] | null;
            description: string | null;
            /** @description 참이면 장비 고르개를 둔다. 장비 목록은 `GET /api/v1/devices?device_type_code=`(device-registry.yaml)로 `device_types`마다 읽는다. */
            device_selector: boolean;
            device_types: components["schemas"]["DeviceTypeRef"][];
            disabled_reason: components["schemas"]["DisabledReason"];
            enabled: boolean;
            /**
             * 필터 알약이 될 수 있는 필드 (S11-IA)
             * @description 이 화면에서 알약이 될 수 있는 필드 전체(위젯 `interaction`의 `filter`·`exclude` 칸과 `peek` 개체 필드의 합집합, 이름 순).
             *     주소 `f=`에서 읽은 알약의 필드가 여기 없으면 버린다(SC2-N7). `type`은 알약 값을 IR 리터럴로 만들 때 쓴다.
             *     빠졌으면(S11-IA 이전 server) 화면은 알약을 만들지 않는다.
             *
             */
            filter_fields?: components["schemas"]["FilterField"][];
            id: components["schemas"]["ContentId"];
            /** @description 배치. `tabs`·`selector` 화면이면 **기본 보기(첫 보기)의 배치와 같다**(S11-IA — 보기를 모르는 화면을 위한 옛 칸).
             *      */
            layout: components["schemas"]["Layout"];
            menu: components["schemas"]["Menu"] | null;
            pack_version: components["schemas"]["PackVersion"];
            params: components["schemas"]["BoardParam"][];
            /** @description 빠졌으면 `page`(S11-IA 이전 server). */
            presentation?: components["schemas"]["Presentation"];
            refresh_s: components["schemas"]["RefreshSeconds"];
            spec_ref: string | null;
            time: {
                default_range: components["schemas"]["RelativeRange"];
                max_range: components["schemas"]["RelativeRange"] | null;
                /** @description 빈 배열이면 화면 기본 목록. */
                ranges: components["schemas"]["RelativeRange"][];
            };
            title: string;
            /**
             * 보기 (S11-IA)
             * @description `tabs`·`selector` 화면의 보기, `order` 순. 첫 보기가 통합 보기(기본 — 주소에 `tab`·`view`가 없거나 숨은 보기를 가리킬 때).
             *     `page`·`drawer` 화면과 S11-IA 이전 server에서는 빠진다. 숨은 보기(`enabled: false`)도 준다 — "＋ 다른 장비 유형" 목록을 그리려고.
             *
             */
            views?: components["schemas"]["BoardView"][];
            /** @description 배치(모든 보기)와 머리 숫자(보기 `badge`·보드 `badge`)에 쓰인 위젯. 키 = 위젯 ID. S11-IA에서 상한을 32 → 128로 올렸다(보기 여럿). */
            widgets: {
                [key: string]: components["schemas"]["Widget"];
            };
        };
        BoardListResponse: {
            items: components["schemas"]["BoardSummary"][];
            pack_version: components["schemas"]["PackVersion"];
        };
        BoardParam: {
            fields: components["schemas"]["FieldName"][];
            label: string;
            name: string;
            required: boolean;
            /**
             * @description IR 리터럴 타입(spec/ir/common.schema.json `LiteralType`).
             * @enum {string}
             */
            type: "string" | "int64" | "double" | "bool" | "ip" | "country" | "timestamp";
        };
        BoardSummary: {
            description: string | null;
            /** @description 빈 배열이면 장비 유형을 가리지 않는다(Dashboard). */
            device_types: components["schemas"]["DeviceTypeRef"][];
            disabled_reason: components["schemas"]["DisabledReason"];
            enabled: boolean;
            id: components["schemas"]["ContentId"];
            /** @description `null`이면 메뉴에 없고 드릴다운으로만 연다(SC-D7). */
            menu: components["schemas"]["Menu"] | null;
            /** @description 화면 모양(S11-IA). 빠졌으면 `page`(S11-IA 이전 server). */
            presentation?: components["schemas"]["Presentation"];
            title: string;
        };
        /** 보기 하나(펼친 것, S11-IA) */
        BoardView: {
            /** @description 보기 머리 상태 숫자. 없으면 `null`. */
            badge: components["schemas"]["ViewBadge"] | null;
            /** @description 장비 유형 보기의 유형(코드로 푼 것). `global`이 아닌 자리의 위젯 질의에 `device_type in (코드…)`를 더하고(spec/content/README.md §4.2 7번),
             *     장비 고르개 목록을 이 유형으로 좁힌다. 통합 보기는 빈 배열(고르개 목록 = 화면 `device_types`, 없으면 전체).
             *      */
            device_types: components["schemas"]["DeviceTypeRef"][];
            disabled_reason: components["schemas"]["DisabledReason"];
            /** @description 장비 유형 보기: 테넌트에 이 유형의 등록(삭제되지 않은) 장비가 있으면 참. 통합 보기: 화면 `enabled`와 같다.
             *     거짓이면 화면은 그 보기를 탭·고르개에 그리지 않고 "＋ 다른 장비 유형" 목록에 등록 안내와 함께 둔다(SC2-D16). 질의·상태 숫자도 보내지 않는다.
             *      */
            enabled: boolean;
            /** @enum {string} */
            group: "integrated" | "device_type";
            /** @description 주소 `tab=`(탭)·`view=`(고르개)의 값. */
            id: string;
            label: string;
            layout: components["schemas"]["Layout"];
            order: number;
            /** @description 이 보기 자리들의 기본 새로고침(보기 값 → 화면 값). 실제 값은 자리마다 `LayoutItem.refresh_s`. */
            refresh_s: components["schemas"]["RefreshSeconds"];
        };
        /**
         * @description 조건 상태(엔진). `active` 진행 중 / `cleared` 해소됨(연속 2번 평가에서 사라짐 — AL-D7, 또는 `clear_filter` — AL-D24).
         * @enum {string}
         */
        ConditionState: "active" | "cleared";
        /**
         * 화면·위젯 ID
         * @description spec/content/common.schema.json `BoardId`·`WidgetId`와 같은 규칙.
         */
        ContentId: string;
        /**
         * 장비 끊긴 시간 원천(펼친 것) — H39, RP-R10
         * @description `GET /api/v1/devices/outages`(device-registry.yaml `listDeviceOutages`)의 질의 인자. 화면 기간을 `from`·`to`로 더하고, 장비 유형
         *     보기의 `global`이 아닌 자리에서는 보기의 유형을 `device_type_code`로 넣는다(`device_status`와 같다). 결과 칸은 `DeviceOutage`의 속성이다.
         *
         */
        DeviceOutagesWidgetSource: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "device_outages";
            query: {
                limit: number;
            };
        };
        DeviceStatusWidgetSource: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "device_status";
            /** @description `GET /api/v1/devices/status`의 질의 인자. `device_type_code`는 콘텐츠에 적지 않는다 — 화면이 보기의 유형으로 넣는다(H37). */
            query: {
                /** @description 1~1000(device-registry.yaml 상한, spec/content/README.md §4.13 — 숫자 타일이 건수를 센다). 목록은 100 이하를 권한다. S11-IA에서 100 → 1000으로 콘텐츠 형식과 맞췄다(J14가 찾은 어긋남). */
                limit: number;
                /** @enum {string} */
                state?: "receiving" | "stale" | "never" | "unknown";
            };
        };
        /** 장비 유형(코드로 푼 것) */
        DeviceTypeRef: {
            code: number;
            display_name: string;
            name: string;
        };
        /**
         * @description `no_registered_device`: 이 화면의 장비 유형으로 등록된(삭제되지 않은) 장비가 테넌트에 없다(SC-D4). 장비 유형 탭 보드(`menu.tab` ≠ `overview`)면 화면은 흐리게가 아니라 탭을 숨긴다(spec/content/README.md §4.34).
         * @enum {string|null}
         */
        DisabledReason: "no_registered_device" | null;
        /** 개체 종류 하나 (S11-IA) */
        Entity: {
            /** @description 옆 패널 내용 화면(`presentation: drawer`). */
            drawer: components["schemas"]["ContentId"];
            fields: components["schemas"]["FieldName"][];
            kind: string;
            order: number;
            /** @description "전체 화면으로"·조사 화면이 여는 화면. 콘텐츠에 없으면 `drawer`와 같은 값. */
            page: components["schemas"]["ContentId"];
            title: string;
            /** @enum {string} */
            type: "string" | "int64" | "double" | "bool" | "ip" | "country" | "timestamp";
        };
        EntityListResponse: {
            items: components["schemas"]["Entity"][];
            pack_version: components["schemas"]["PackVersion"];
        };
        /**
         * 필드 이름
         * @description 공통 모델 필드 이름 (A 흐름, schema/model). 유효한 이름 집합은 스키마 레지스트리가
         *     소유한다. 여기서는 문자 규칙만 정한다 (spec/ir/common.schema.json과 같은 규칙).
         *
         */
        FieldName: string;
        /** 알약이 될 수 있는 필드 (S11-IA) */
        FilterField: {
            /** @description 개체 사전의 종류(옆 패널 ⓘ를 달 값). 개체가 아니면 `null`. */
            entity: string | null;
            field: components["schemas"]["FieldName"];
            /**
             * @description 알약 값의 IR 리터럴 타입(spec/ir/common.schema.json `LiteralType`). 목록 필드는 원소 타입이다.
             * @enum {string}
             */
            type: "string" | "int64" | "double" | "bool" | "ip" | "country" | "timestamp";
        };
        /**
         * @description 처리 상태(사람) — info.description "상태 모델".
         * @enum {string}
         */
        HandlingState: "new" | "acknowledged" | "assigned" | "resolved";
        Layout: {
            /** @constant */
            columns: 12;
            items: components["schemas"]["LayoutItem"][];
        };
        LayoutItem: {
            /** @description 필터 알약 중 **이 자리의 위젯에 붙일 수 있는 필드**(S11-IA, spec/content/README.md §4.20). `Board.filter_fields` 중 이 위젯 범위(V3)에서
             *     쓸 수 있는 것. 알약의 필드가 여기 없으면 그 알약을 이 자리에 붙이지 않고 "‹필드 라벨›로 거르지 않음"을 단다(상수 알약은 상수의 필드가 모두 있어야 붙는다).
             *     장비 상태 원천의 자리는 빈 배열. 빠졌으면(S11-IA 이전 server) 알약을 붙이지 않는다.
             *      */
            filter_fields?: components["schemas"]["FieldName"][];
            /** @description 참이면 장비 유형 보기에서도 보기의 `device_type in (…)`을 붙이지 않는다(늘 전체 — Dashboard 상태 띠, SC2-D17). 화면은 "전체" 표시를 단다.
             *     빠졌으면 거짓(S11-IA).
             *      */
            global?: boolean;
            h: number;
            /** @description S11: 보조 질의(`Widget.source.inputs[].id`)마다 이 자리에서 붙일 알약·인자 필드(spec/content/README.md §4.21). 계산은 원천의
             *     `filter_fields`·`param_fields`와 같고 범위만 그 질의의 `scope`다(`ignore_params`는 모든 질의에 같다). 보조 질의가 없으면 빠진다.
             *     빠졌으면(S11 이전 server) 화면은 보조 질의에 알약·인자를 붙이지 않는다(§4.2 5·7번 — 장비 한 대·보기 유형 — 은 붙인다).
             *      */
            input_fields?: {
                [key: string]: {
                    filter_fields: components["schemas"]["FieldName"][];
                    param_fields: {
                        [key: string]: components["schemas"]["FieldName"][];
                    };
                };
            };
            /** @description 화면 인자마다 **이 자리의 위젯에 실제로 붙일 필드**(S8, `spec/content/README.md` §4.10). 키 = 인자 이름(`params[].name`),
             *     값 = 그 인자의 `fields` 중 위젯 범위에서 쓸 수 있는 것(원래 순서). 빈 배열 = 이 자리에는 그 인자를 붙이지 않는다
             *     (`ignore_params`) — 화면은 "<인자 이름>로 거르지 않음" 표시를 단다. 화면은 이 값으로 §4.2의 6번 조건을 만든다
             *     (필드 하나면 `eq`, 여럿이면 `or` of `eq`). 장비 상태 원천의 자리와 화면에 인자가 없으면 빠진다.
             *     **빠졌으면** 화면은 인자의 `fields` 전체를 붙인다(S8 이전 server — 그때는 인자가 공통 필드만 썼다).
             *      */
            param_fields?: {
                [key: string]: components["schemas"]["FieldName"][];
            };
            /** @description 이 자리의 **실제** 새로고침(자리 값 → 위젯 값 → 화면 값 순으로 고른 것). */
            refresh_s: components["schemas"]["RefreshSeconds"];
            w: number;
            widget: components["schemas"]["ContentId"];
            x: number;
            y: number;
        };
        Menu: {
            /** @description 콘텐츠의 `menu.label`, 없으면 `title`. */
            label: string;
            order: number;
            section: components["schemas"]["MenuSection"];
            /** @description 탭 보드의 탭 키(J39, spec/content/README.md §4.34). `overview` = 통합 탭, 그 밖 = 장비 유형 탭(주소 `?tab=`).
             *     `null`이거나 빠졌으면 탭 보드가 아니다(빠짐 = J39 이전 server — 화면은 v1 메뉴 줄로 그린다).
             *      */
            tab?: string | null;
            /** @description 장비 유형 탭의 글자(콘텐츠 `menu.tab_label`). 통합 탭·탭 보드가 아니면 `null`(통합 탭 글자는 화면이 "통합"). */
            tab_label?: string | null;
        };
        /** @enum {string} */
        MenuSection: "dashboard" | "monitor" | "analysis" | "report";
        /**
         * 콘텐츠 팩 버전
         * @description 콘텐츠 팩 묶음(`schema/gen/json/content-pack.json`)의 다이제스트. 불투명 값이다 — 같으면 같은 콘텐츠.
         */
        PackVersion: string;
        /**
         * 화면 모양 (S11-IA)
         * @description spec/content/board.schema.json `presentation`. `page` = 배치 하나, `tabs` = Monitor 탭(`?tab=`), `selector` = Dashboard 보기
         *     고르개(`?view=`), `drawer` = 개체 옆 패널 내용(필수 인자 하나, 메뉴 없음).
         *
         * @enum {string}
         */
        Presentation: "page" | "tabs" | "selector" | "drawer";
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
        /** @description 화면 인자를 묶을 필드(spec/content/widget.schema.json `Bind` 항목 그대로). 없으면 빈 배열. */
        QueryBindList: {
            field: components["schemas"]["FieldName"];
            param: string;
        }[];
        /** @description 앞 결과의 값으로 더할 `in` 조건(spec/content/widget.schema.json `Then` 그대로). 없으면 빈 배열. */
        QueryThenList: Record<string, unknown>[];
        /** @description 질의 기간(spec/content/widget.schema.json `QueryTime` 그대로) — 기준 행(`anchor`, S11) 또는 되돌아보기(`lookback`, S12 — 화면이 [to − max(lookback, 화면 기간), to)로 푼다). 화면 기간이면 `null`. */
        QueryTimeOrNull: Record<string, unknown> | null;
        /** @description 0이면 사용자가 누를 때만, 그 밖에는 5~3600초. */
        RefreshSeconds: number;
        /** @description spec/content/common.schema.json `RelativeRange`. */
        RelativeRange: string;
        SearchWidgetSource: {
            /** @description S11. 빠졌으면 빈 배열과 같다. */
            bind?: components["schemas"]["QueryBindList"];
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "search";
            /**
             * 검색 IR 틀
             * @description `spec/ir/query.schema.json`에서 `time_range`·`page`가 빠진 객체(`version`·`source`·`filter`·`sort`·`limit`·`fields`).
             *     `source`는 `StatsWidgetSource.request`와 같다.
             *     `filter`를 만드는 규칙은 `StatsWidgetSource.request`와 같다. `POST /api/v1/logs/search`의 `ir`로 보낸다.
             *
             */
            request: Record<string, unknown>;
        };
        /**
         * @description spec/content alert-rule.schema.json `Severity`와 **같은 값**이다(spec/verify가 대조한다). OCSF `severity_id` 1~6의 이름(AL-D5).
         *
         * @enum {string}
         */
        Severity: "informational" | "low" | "medium" | "high" | "critical" | "fatal";
        StatsWidgetSource: {
            auto_interval: boolean;
            /** @description S11. 빠졌으면 빈 배열과 같다. */
            bind?: components["schemas"]["QueryBindList"];
            /** @enum {string} */
            compare: "none" | "previous_period";
            /** @description S11 보조 질의(spec/content/README.md §4.21). 빠졌으면 없음. */
            inputs?: components["schemas"]["WidgetInput"][];
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "stats";
            /**
             * 집계 IR 틀
             * @description `spec/ir/aggregation.schema.json`에서 `time_range`만 빠진 객체(`version`·`source`·`filter`·`aggregation`).
             *     위젯 `source.from`이 있으면 IR `source`로 옮긴다(S8, `attacks`면 공격 단위 행).
             *     `filter`는 화면 `device_types`·`filter` + 위젯 `scope`·`source.filter`를 상수까지 풀어 `and`로 합친 노드 하나이고,
             *     조건이 없으면 빠진다. 화면이 `time_range`와 동적 조건을 더해 `POST /api/v1/stats/query`의 `ir`로 보낸다.
             *
             */
            request: Record<string, unknown>;
            /** @description S11. 빠졌으면 빈 배열과 같다. */
            then?: components["schemas"]["QueryThenList"];
            /** @description S11. 빠졌으면 화면 기간. */
            time?: components["schemas"]["QueryTimeOrNull"];
        };
        /**
         * 보기 머리 상태 숫자 (S11-IA)
         * @description `widget`(`stat`, `widgets`에 든다)의 값을 탭 이름 옆에 그린다. 질의는 그 위젯의 `source.request` + 이 보기의 유형 조건 + 장비 고르개,
         *     기간은 `range`(없으면 화면 기간). 값이 없거나 0이면 숫자를 그리지 않는다. 위젯이 `unavailable`이면 그리지 않는다.
         *     `refresh_s`마다 다시 읽고, 숨은 보기는 읽지 않는다. 화면 동시 질의 상한(SC-N4 8개)에 함께 센다(SC2-N5).
         *
         */
        ViewBadge: {
            range: components["schemas"]["RelativeRange"] | null;
            refresh_s: number;
            /** @enum {string} */
            tone: "critical" | "warning" | "info";
            /**
             * @description S11: `nonzero` = 값이 0이 아니면 숫자. `outside_baseline` = 위젯(`viz.baseline`이 있는 `stat`) 값이 기준선 띠를 나쁜 쪽
             *     (`viz.delta_polarity`)으로 벗어나면 숫자 없이 "!"(spec/content/README.md §4.22). 빠졌으면 `nonzero`(S11 이전 server).
             *
             * @enum {string}
             */
            when?: "nonzero" | "outside_baseline";
            widget: components["schemas"]["ContentId"];
        };
        /** 위젯 하나(펼친 것) */
        Widget: {
            availability: components["schemas"]["WidgetAvailability"];
            /**
             * @description `raw`면 화면이 "원본" 표시를 단다(SC-N1). 장비 상태 원천은 `null`.
             * @enum {string|null}
             */
            basis: "rollup" | "raw" | null;
            device_types?: components["schemas"]["WidgetDeviceTypes"];
            /** @description 이동 동작(`open`·`search`)의 목적지(v1 드릴다운). S11-IA부터 누르기의 기본은 `interaction`이 정한다 —
             *     `interaction`을 아는 화면은 이 칸을 이동 동작을 고른 때만 쓴다.
             *      */
            drilldown: components["schemas"]["WidgetDrilldown"] | null;
            /**
             * @description 갈래 꼬리표(S11-IA, SC2-R10). 콘텐츠에 없으면 server가 `scope.device_type`으로 채운다(있으면 `device_type`, 없으면 `any`). 빠졌으면 S11-IA 이전 server.
             * @enum {string}
             */
            group?: "integrated" | "device_type" | "any";
            id: components["schemas"]["ContentId"];
            interaction?: components["schemas"]["WidgetInteraction"];
            question: string;
            source: components["schemas"]["WidgetSource"];
            spec_ref: string | null;
            title: string;
            /**
             * 그리는 법
             * @description 콘텐츠의 `viz`를 **그대로** 준다. 모양은 `spec/content/widget.schema.json#/$defs/Viz`가 정한다
             *     (두 곳에 적지 않는다 — data-query.yaml의 IR 자리와 같은 방식).
             *     두 곳만 바꾼다. (S10) `derive.columns[].numerator.where`·`denominator.where`(S11: `phase_compare.ratios[]`의 것도)의 상수 참조는
             *     그 상수(`eq`·`in` 노드 하나)를 `{"column": <필드>, "in": [<리터럴 값>…]}`로 풀어 준다. (S11) `score.model`을 `constants.json`
             *     `scores`에서 풀어 `score.max`(모델 상한)와 `score.factors[]`마다 `label`·`tiers` 또는 `per`·`max_points`·`min`을 넣고, 항목
             *     `device_types`의 유형이 테넌트에 하나도 없으면 그 항목을 뺀다(spec/content/README.md §4.23). 화면은 상수 파일을 모른다.
             *     계산·기준선·`row_count`·S11 그림의 뜻은 spec/content/README.md §4.12~§4.14·§4.21~§4.28.
             *
             */
            viz: Record<string, unknown>;
        };
        /**
         * 동작 하나(펼친 것)
         * @description | `kind` | 하는 일 | 쓰는 칸 |
         *     |---|---|---|
         *     | `filter` · `exclude` | 누른 값으로 알약(`=` / `≠`)을 더한다. 지금 보기에 붙고 📌로 모든 보기에(SC2-D20) | `columns`(알약이 될 결과 칸), 타일이면 `conditions` |
         *     | `peek` | 옆 패널(`drawer` 화면 + 인자 하나 = 누른 값). 주소 `peek=<entity>:<값>` | `column`(없으면 누른 칸), `entity`, `drawer` |
         *     | `search` | Search를 연다: 지금 알약 중 이 자리에 붙는 것 + 기간 + 누른 행(대상이 `search`면 `drilldown.pass`·`filter`, 아니면 `columns`의 값) | `columns` |
         *     | `open` | `drilldown`(`routes` 포함)의 대상으로 간다 | – |
         *     | `time_zoom` | 누른 버킷 `[bucket_start, + interval)`으로 화면 기간을 바꾼다(되돌리기) | – |
         *     | `expand` | 검색 행을 제자리에서 펼친다 | – |
         *
         *     이동하는 동작(`search`·`open`·옆 패널의 "전체 화면")은 `Ctrl`/가운데 누르기·메뉴 "새 탭에서 열기"로 새 탭에서도 연다 — 새 탭은 동작 종류가 아니다.
         *
         */
        WidgetAction: {
            /** @description `peek`: 개체 값이 있는 결과 칸. `null`이면 누른 칸. 그 밖은 `null`. */
            column: string | null;
            /** @description `filter`·`exclude`·`search`: 알약·조건이 될 수 있는 결과 칸(= 필드 이름). 그 밖은 빈 배열. */
            columns: string[];
            /** @description 숫자 타일의 `filter`: 더할 알약. 상수 알약은 `const_ref`(주소 `f=@<이름>`)·`title`과 풀린 IR 노드를, 필드 알약은 `const_ref: null`과
             *     `eq`·`in` 노드를 담는다. 그 밖은 빈 배열.
             *      */
            conditions: {
                const_ref: string | null;
                filter: Record<string, unknown>;
                title: string | null;
            }[];
            /** @description `peek`이고 `entity`가 정해졌으면 그 옆 패널 화면 ID. 그 밖은 `null`(칸마다 정해지면 `GET /api/v1/content/entities`로). */
            drawer: components["schemas"]["ContentId"] | null;
            /** @description `peek`: 개체 종류. 누른 칸에 따라 정해지면(`column`이 `null`) 칸마다 `Board.filter_fields[].entity`를 본다. 그 밖은 `null`. */
            entity: string | null;
            /** @enum {string} */
            kind: "filter" | "exclude" | "peek" | "search" | "open" | "time_zoom" | "expand";
            /** @description 콘텐츠의 메뉴 글자. 없으면 `null`(화면 기본 문구). */
            label: string | null;
        };
        /** @description S11부터 원천과 보조 질의(`source.inputs`) **모두**를 본다 — 어느 하나라도 실행할 수 없으면 `unavailable`(이유 `detail`에 질의 `id`, spec/content/README.md §4.21). */
        WidgetAvailability: {
            reasons: {
                /** @enum {string} */
                code: "capability_missing" | "field_missing";
                /** @description 사람이 읽는 설명(예 "IR 지표 max를 지금 엔진이 실행하지 못한다"). 화면은 ⓘ로 보인다. */
                detail: string;
            }[];
            /** @enum {string} */
            state: "available" | "unavailable";
        };
        /**
         * 카드 장비 유형 칩 (S11, spec/content/README.md §4.27)
         * @description 이 위젯이 쓰는 장비 유형. 화면은 `group: integrated` 카드 머리에 `registered`인 것만 칩으로 그린다(짝 문서 §1.5). 질의 조건이 아니다.
         *     `source`: `declared` = 콘텐츠 위젯 `device_types`, `query` = 질의의 `scope.device_type`·`device_type` 조건, `category` = 질의 카테고리를 매핑한
         *     장비 유형(레지스트리), `none` = 알 수 없음(빈 목록 — 칩 없음). 빠졌으면(S11 이전 server) 칩을 그리지 않는다.
         *
         */
        WidgetDeviceTypes: {
            items: {
                code: number;
                display_name: string;
                name: string;
                /** @description 테넌트에 이 유형의 등록(삭제되지 않은) 장비가 있다. */
                registered: boolean;
            }[];
            /** @enum {string} */
            source: "declared" | "query" | "category" | "none";
        };
        WidgetDrilldown: {
            /**
             * 함께 들고 갈 조건(펼친 것)
             * @description 대상이 `search`일 때 상수까지 풀어 `and`로 합친 IR 필터 노드. 없으면 `null`.
             */
            filter: Record<string, unknown> | null;
            pass: {
                column: string;
                to: string;
            }[];
            /** @description 값별 대상(S10, spec/content/README.md §4.14). 누른 행의 `column` 값이 처음 맞는 `cases[]`의 대상으로 가고,
             *     맞는 것이 없으면 위의 `target`·`pass`·`filter`(기본 대상)로 간다. `column`이 `device_type`이면 `in`의 값은
             *     장비 유형 **코드**(server가 이름을 푼 것)다. 콘텐츠에 값별 대상이 없거나 S10 이전 server면 빠진다 — 화면은 기본 대상만 쓴다.
             *      */
            routes?: {
                cases: {
                    /** @description 대상이 `search`일 때 상수까지 풀어 `and`로 합친 IR 필터 노드. 없으면 `null`. */
                    filter: Record<string, unknown> | null;
                    /** @description 맞는 값들(콘텐츠의 `equals`는 한 개짜리 `in`으로 준다). 비교 규칙은 `row_filter`와 같다. */
                    in: (string | number)[];
                    pass: {
                        column: string;
                        to: string;
                    }[];
                    target: {
                        board: components["schemas"]["ContentId"];
                        view?: string;
                    } | {
                        /** @enum {string} */
                        screen: "search" | "log_detail" | "monitor.devices" | "alerts";
                    };
                }[];
                column: string;
            };
            target: {
                board: components["schemas"]["ContentId"];
                /** @description `tabs`·`selector` 화면의 보기 ID(S11-IA). 빠졌으면 기본 보기. */
                view?: string;
            } | {
                /** @enum {string} */
                screen: "search" | "log_detail" | "monitor.devices" | "alerts";
            };
            /** @enum {string} */
            time: "board" | "clicked_bucket";
        };
        /**
         * 보조 질의(펼친 것, S11)
         * @description 위젯의 `source.inputs[]` 하나를 원천과 같은 규칙으로 펼친 것(spec/content/README.md §4.21). `request`는 그 질의의 `scope`(없으면 위젯 `scope`)와
         *     `filter`로 §4.2 1~4번을 합친 IR 틀이다. 화면은 `then`·`bind`·`time`과 §4.2 5~8번(6·8번은 `LayoutItem.input_fields[id]`)을 더해
         *     `kind`에 맞는 API(`stats` → `POST /api/v1/stats/query`, `search` → `POST /api/v1/logs/search`)로 보낸다. 결과는 위젯 `viz`가 `id`로 가리킨다.
         *
         */
        WidgetInput: {
            auto_interval: boolean;
            bind: components["schemas"]["QueryBindList"];
            id: string;
            /** @enum {string} */
            kind: "stats" | "search";
            /** @description `stats`면 `spec/ir/aggregation.schema.json`, `search`면 `spec/ir/query.schema.json`에서 `time_range`(·`page`)를 뺀 틀. */
            request: Record<string, unknown>;
            then: components["schemas"]["QueryThenList"];
            time: components["schemas"]["QueryTimeOrNull"];
        };
        /**
         * 누르기 (S11-IA, spec/content/README.md §4.18)
         * @description server가 콘텐츠의 `drilldown.default`·`actions`(없으면 묵시 동작 + 옛 `target`)를 풀어 준다. 화면은 이것만 보고 누르기를 그린다 —
         *     필드 이름·개체 종류·장비 유형을 화면 코드가 알 필요가 없다(ADR-0009). 빠졌으면(S11-IA 이전 server) 화면은 v1처럼 `drilldown`으로 이동한다.
         *
         */
        WidgetInteraction: {
            /** @description 메뉴에 보이는 동작, 이 순서대로. 종류마다 하나까지. */
            actions: components["schemas"]["WidgetAction"][];
            /**
             * 누르는 곳마다 기본 동작
             * @description `value` = 표 칸·막대·조각·범례 항목, `bucket` = 시계열 버킷(끌기 포함), `tile` = 숫자 타일, `row` = 검색 원천 행.
             *     값은 `actions`에 있는 종류이거나 `null`(그냥 누르면 아무것도 하지 않고 메뉴만).
             *
             */
            defaults: {
                bucket: components["schemas"]["ActionKindOrNull"];
                row: components["schemas"]["ActionKindOrNull"];
                tile: components["schemas"]["ActionKindOrNull"];
                value: components["schemas"]["ActionKindOrNull"];
            };
        };
        /** 데이터 원천(펼친 것) */
        WidgetSource: components["schemas"]["StatsWidgetSource"] | components["schemas"]["SearchWidgetSource"] | components["schemas"]["DeviceStatusWidgetSource"] | components["schemas"]["AlertsWidgetSource"] | components["schemas"]["DeviceOutagesWidgetSource"] | components["schemas"]["AlertSummaryWidgetSource"];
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
        /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
        IfNoneMatch: string;
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
    };
    requestBodies: never;
    headers: {
        /** @description 콘텐츠 팩 버전 + 테넌트의 등록 장비 유형 집합에서 나온 불투명 값 (RFC 9110 §8.8.3).
         *      */
        ETag: string;
        /** @description 요청 추적 ID. 요청에 있으면 그대로, 없으면 서버가 만들어 돌려준다. */
        XRequestId: string;
    };
    pathItems: never;
}
export type $defs = Record<string, never>;
export interface operations {
    listContentBoards: {
        parameters: {
            query?: {
                menu?: components["schemas"]["MenuSection"];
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
            /** @description 화면 목록 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["BoardListResponse"];
                };
            };
            304: components["responses"]["NotModified"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    getContentBoard: {
        parameters: {
            query?: never;
            header?: {
                /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
                "If-None-Match"?: components["parameters"]["IfNoneMatch"];
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                boardId: components["schemas"]["ContentId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 화면 하나 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Board"];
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
    listContentEntities: {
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
            /** @description 개체 종류 목록 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["EntityListResponse"];
                };
            };
            304: components["responses"]["NotModified"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
}
