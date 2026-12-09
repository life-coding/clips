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
}
export type webhooks = Record<string, never>;
export interface components {
    schemas: {
        /** 화면 하나(펼친 것) */
        Board: {
            description: string | null;
            /** @description 참이면 장비 고르개를 둔다. 장비 목록은 `GET /api/v1/devices?device_type_code=`(device-registry.yaml)로 `device_types`마다 읽는다. */
            device_selector: boolean;
            device_types: components["schemas"]["DeviceTypeRef"][];
            disabled_reason: components["schemas"]["DisabledReason"];
            enabled: boolean;
            id: components["schemas"]["ContentId"];
            layout: {
                /** @constant */
                columns: 12;
                items: components["schemas"]["LayoutItem"][];
            };
            menu: components["schemas"]["Menu"] | null;
            pack_version: components["schemas"]["PackVersion"];
            params: components["schemas"]["BoardParam"][];
            refresh_s: components["schemas"]["RefreshSeconds"];
            spec_ref: string | null;
            time: {
                default_range: components["schemas"]["RelativeRange"];
                max_range: components["schemas"]["RelativeRange"] | null;
                /** @description 빈 배열이면 화면 기본 목록. */
                ranges: components["schemas"]["RelativeRange"][];
            };
            title: string;
            /** @description 배치에 쓰인 위젯. 키 = 위젯 ID. */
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
            title: string;
        };
        /**
         * 화면·위젯 ID
         * @description spec/content/common.schema.json `BoardId`·`WidgetId`와 같은 규칙.
         */
        ContentId: string;
        DeviceStatusWidgetSource: {
            /**
             * @description discriminator enum property added by openapi-typescript
             * @enum {string}
             */
            kind: "device_status";
            /** @description `GET /api/v1/devices/status`의 질의 인자. */
            query: {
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
         * @description `no_registered_device`: 이 화면의 장비 유형으로 등록된(삭제되지 않은) 장비가 테넌트에 없다(SC-D4).
         * @enum {string|null}
         */
        DisabledReason: "no_registered_device" | null;
        /**
         * 필드 이름
         * @description 공통 모델 필드 이름 (A 흐름, schema/model). 유효한 이름 집합은 스키마 레지스트리가
         *     소유한다. 여기서는 문자 규칙만 정한다 (spec/ir/common.schema.json과 같은 규칙).
         *
         */
        FieldName: string;
        LayoutItem: {
            h: number;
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
        };
        /** @enum {string} */
        MenuSection: "dashboard" | "monitor" | "analysis" | "report";
        /**
         * 콘텐츠 팩 버전
         * @description 콘텐츠 팩 묶음(`schema/gen/json/content-pack.json`)의 다이제스트. 불투명 값이다 — 같으면 같은 콘텐츠.
         */
        PackVersion: string;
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
        /** @description 0이면 사용자가 누를 때만, 그 밖에는 5~3600초. */
        RefreshSeconds: number;
        /** @description spec/content/common.schema.json `RelativeRange`. */
        RelativeRange: string;
        SearchWidgetSource: {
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
        StatsWidgetSource: {
            auto_interval: boolean;
            /** @enum {string} */
            compare: "none" | "previous_period";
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
        };
        /** 위젯 하나(펼친 것) */
        Widget: {
            availability: components["schemas"]["WidgetAvailability"];
            /**
             * @description `raw`면 화면이 "원본" 표시를 단다(SC-N1). 장비 상태 원천은 `null`.
             * @enum {string|null}
             */
            basis: "rollup" | "raw" | null;
            drilldown: components["schemas"]["WidgetDrilldown"] | null;
            id: components["schemas"]["ContentId"];
            question: string;
            source: components["schemas"]["WidgetSource"];
            spec_ref: string | null;
            title: string;
            /**
             * 그리는 법
             * @description 콘텐츠의 `viz`를 **그대로** 준다. 모양은 `spec/content/widget.schema.json#/$defs/Viz`가 정한다
             *     (두 곳에 적지 않는다 — data-query.yaml의 IR 자리와 같은 방식).
             *     하나만 바꾼다(S10): `derive.columns[].numerator.where`·`denominator.where`의 상수 참조는 그 상수(`eq`·`in` 노드 하나)를
             *     `{"column": <필드>, "in": [<리터럴 값>…]}`로 풀어 준다 — 화면은 상수 파일을 모른다. 계산·기준선·`row_count`의 뜻은
             *     spec/content/README.md §4.12~§4.14.
             *
             */
            viz: Record<string, unknown>;
        };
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
                    } | {
                        /** @enum {string} */
                        screen: "search" | "log_detail" | "monitor.devices";
                    };
                }[];
                column: string;
            };
            target: {
                board: components["schemas"]["ContentId"];
            } | {
                /** @enum {string} */
                screen: "search" | "log_detail" | "monitor.devices";
            };
            /** @enum {string} */
            time: "board" | "clicked_bucket";
        };
        /** 데이터 원천(펼친 것) */
        WidgetSource: components["schemas"]["StatsWidgetSource"] | components["schemas"]["SearchWidgetSource"] | components["schemas"]["DeviceStatusWidgetSource"];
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
}
