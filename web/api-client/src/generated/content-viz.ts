/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/content/widget.schema.json#/$defs/Viz (+ common.schema.json)
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export type paths = Record<string, never>;
export type webhooks = Record<string, never>;
export interface components {
    schemas: {
        /** 막대(분포) */
        BarViz: {
            category: components["schemas"]["Column"];
            /** @constant */
            kind: "bar";
            /**
             * @description `dictionary`: 그 칸의 사전 순서(위험도 낮음→높음 고정, security-content.md §4.7). `value_desc`: 값 큰 순.
             * @default value_desc
             * @enum {unknown}
             */
            order?: "value_desc" | "dictionary";
            /**
             * @default horizontal
             * @enum {unknown}
             */
            orientation?: "horizontal" | "vertical";
            series?: components["schemas"]["Column"];
            value: components["schemas"]["Measure"];
        };
        /**
         * 결과 칸 이름
         * @description 데이터 원천이 돌려주는 표의 칸 이름. 통계는 spec/ir/README.md §5 규칙(차원 = 필드 이름, `bucket_start`, 지표 = alias 또는 기본 이름), 검색은 필드 이름, 장비 상태는 `DeviceReceiveStatus`의 속성 이름이다(README §5 V5).
         */
        Column: string;
        /**
         * 간트형 가로 막대
         * @description 행 = `row`, 막대 하나 = `bar` 값 하나, 막대 길이 = `start`~`end`. `end` 칸이 `null`이거나 없으면 **진행 중**(오른쪽 끝을 열어 둔다, M-DD1).
         */
        GanttViz: {
            bar: components["schemas"]["Column"];
            end: components["schemas"]["Column"];
            /** @constant */
            kind: "gantt";
            label?: components["schemas"]["Column"];
            /**
             * 진행 중 판정
             * @description 행의 `column` 값이 `equals`와 같으면 `end`를 무시하고 진행 중으로 그린다. 예(M-DD1): `group_by(attack_id, zone)` + `distinct_count(attack_phase)`가 1이면 시작만 있고 끝이 없다. README §4.8.
             */
            open_when?: {
                column: components["schemas"]["Column"];
                equals: string | number;
            };
            row: components["schemas"]["Column"];
            start: components["schemas"]["Column"];
        };
        /** 선 시계열 */
        LineViz: {
            /** @constant */
            kind: "line";
            measures: components["schemas"]["Measures"];
            /** @description 계열을 가르는 칸(`time_series.group_by`의 필드). 없으면 계열 하나. */
            series?: components["schemas"]["Column"];
        };
        /**
         * 목록
         * @description 행을 그대로 나열한다(M-IPS6 최신 고위험 탐지, D11 끊긴 장비, D12 진행 중 공격 띠).
         */
        ListViz: {
            columns: components["schemas"]["TableColumn"][];
            /**
             * @description 행이 없으면 위젯 자리를 비운다(D12 경고 띠는 공격이 있을 때만).
             * @default false
             */
            hide_when_empty?: boolean;
            /**
             * @description 새로고침 때 새로 나타난 행을 강조한다.
             * @default false
             */
            highlight_new?: boolean;
            /** @constant */
            kind: "list";
            row_filter?: components["schemas"]["RowFilter"];
            /**
             * @default neutral
             * @enum {unknown}
             */
            tone?: "neutral" | "alert";
        };
        /**
         * 행렬(히트맵)
         * @description `x` × `y` 칸의 색 = `value`(M-FW6 출발 존 × 도착 존).
         */
        MatrixViz: {
            /** @constant */
            kind: "matrix";
            value: components["schemas"]["Measure"];
            x: components["schemas"]["Column"];
            y: components["schemas"]["Column"];
        };
        /** 그릴 값 하나 */
        Measure: {
            column: components["schemas"]["Column"];
            label?: components["schemas"]["Title"];
            /**
             * 초당 값으로 바꾸기
             * @description 값 × `multiplier` ÷ 구간 초. 구간 = 시계열이면 버킷 길이(`interval`), 아니면 화면 기간 길이. 바이트 합 → bps는 `multiplier: 8`. 장비가 보낸 구간 길이(`interval_ms`)에 기대지 않는다(security-content.md §5.3).
             */
            rate?: {
                multiplier: number;
            };
            /** @default count */
            unit?: components["schemas"]["Unit"];
        };
        /** @description 첫 값이 기본이고 나머지는 화면의 전환 단추로 고른다(bps ↔ pps). */
        Measures: components["schemas"]["Measure"][];
        /**
         * 위·아래 거울 영역 시계열
         * @description `split.column` 값이 `up`이면 위, `down`이면 아래로 그린다(M-DD5: 위 = inbound, 아래 = outbound). 색은 `series`.
         */
        MirrorAreaViz: {
            /** @constant */
            kind: "mirror_area";
            measures: components["schemas"]["Measures"];
            series?: components["schemas"]["Column"];
            split: {
                column: components["schemas"]["Column"];
                down: string;
                up: string;
            };
        };
        /**
         * 받은 행 거르기
         * @description 화면이 원천에서 받은 행 가운데 `column` 값이 `equals`와 같거나 `in`의 값 하나와 같은 행만 그린다. **질의는 바꾸지 않는다** — 집계 뒤 조건(SQL `HAVING`)이 IR에 없어(README §9 CT-Q1 (b)) 쓰는 칸이다. 원천 `limit`에 잘린 행은 거를 수 없으므로 원천 `limit`을 넉넉히 둔다. 비교: 수는 수로(1 = 1.0), 문자열은 글자 그대로, 값이 `null`이거나 칸이 없으면 남기지 않는다. `hide_when_empty`(list)는 거른 뒤의 행 수로 판단한다. README §4.8.
         */
        RowFilter: {
            column: components["schemas"]["Column"];
            equals?: string | number;
            in?: (string | number)[];
        } & (unknown | unknown);
        /** 누적 막대 시계열 */
        StackedBarViz: {
            /** @constant */
            kind: "stacked_bar";
            measures: components["schemas"]["Measures"];
            series?: components["schemas"]["Column"];
        };
        /** 숫자 타일 */
        StatViz: {
            /** @constant */
            kind: "stat";
            /**
             * @description `warn_when_nonzero`: 0이 아니면 경고색(D3 고위험).
             * @default neutral
             * @enum {unknown}
             */
            tone?: "neutral" | "warn_when_nonzero";
            value: components["schemas"]["Measure"];
        };
        /** 표의 칸 하나 */
        TableColumn: {
            /**
             * @description 칸 안에 값 크기만큼 막대를 그린다(순위 표의 건수).
             * @default false
             */
            bar?: boolean;
            column: components["schemas"]["Column"];
            label?: components["schemas"]["Title"];
            unit?: components["schemas"]["Unit"];
        };
        /** @description 기본 문구. 번역은 화면 쪽이 한다(security-content.md §4.6 규칙 5). */
        Title: string;
        /** 순위 표 */
        TopTableViz: {
            columns: components["schemas"]["TableColumn"][];
            /** @constant */
            kind: "top_table";
            row_filter?: components["schemas"]["RowFilter"];
        };
        /**
         * 값의 단위
         * @description 숫자를 어떻게 적을지. `bps`·`pps`·`eps`는 보통 `rate`와 함께 쓴다.
         * @enum {unknown}
         */
        Unit: "count" | "eps" | "bytes" | "bps" | "pkts" | "pps" | "percent" | "ms" | "seconds" | "timestamp" | "text";
        /**
         * 그리는 법
         * @description `kind`는 공통 부품 이름이다(J14). 목록 밖의 부품은 형식 버전을 올리지 않고 **추가만** 할 수 있다(README §8).
         */
        Viz: {
            /** @enum {unknown} */
            kind: "stat" | "line" | "stacked_bar" | "mirror_area" | "gantt" | "top_table" | "matrix" | "bar" | "list";
        } & (components["schemas"]["StatViz"] | components["schemas"]["LineViz"] | components["schemas"]["StackedBarViz"] | components["schemas"]["MirrorAreaViz"] | components["schemas"]["GanttViz"] | components["schemas"]["TopTableViz"] | components["schemas"]["MatrixViz"] | components["schemas"]["BarViz"] | components["schemas"]["ListViz"]);
    };
    responses: never;
    parameters: never;
    requestBodies: never;
    headers: never;
    pathItems: never;
}
export type $defs = Record<string, never>;
export type operations = Record<string, never>;
