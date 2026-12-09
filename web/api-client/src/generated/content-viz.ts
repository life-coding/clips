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
        /** 상수 이름 */
        ConstantName: string;
        /**
         * 상수 참조
         * @description constants.json의 이름 있는 조건 하나를 그 자리에 넣는다(SC-D9 고위험 등). server가 펼친 뒤에는 IR 필터 노드가 된다.
         */
        ConstRef: {
            const_ref: components["schemas"]["ConstantName"];
        };
        /**
         * 받은 행으로 계산한 칸 (S10)
         * @description 화면이 원천에서 받은 행으로 새 칸을 계산한다(M-FW2 차단 비율, M-IPS2 차단율, M-DD7 차단 비율 선). **질의는 바꾸지 않는다.** 행을 `per` 칸 값으로 묶고, 묶음마다 `columns[]`를 계산해 행 하나를 만든다. `derive`가 있으면 그리는 법의 칸(`value`·`measures`·`series`)과 드릴다운 `pass`는 이 계산 결과(`per` 칸 + 계산한 칸)를 가리킨다. README §4.12.
         */
        Derive: {
            columns: components["schemas"]["DerivedColumn"][];
            /** @description 묶는 칸. 생략하면 시계열 원천은 `["bucket_start"]`, 그 밖에는 `[]`(행 전체가 묶음 하나). 시계열이면 `bucket_start`를 넣어야 한다(V13). */
            per?: components["schemas"]["Column"][];
        };
        /**
         * 계산한 칸 하나
         * @description `ratio`: 묶음 안에서 (`numerator.where`에 맞는 행의 `numerator.column` 합) ÷ (`denominator.where`에 맞는 행의 `denominator.column` 합) × `scale`. 분모 합이 0이거나 맞는 행이 없으면 `null`(타일은 "–", 선은 끊김) — 0이나 무한대로 그리지 않는다. 분자에 맞는 행이 없으면 분자는 0이다. 값이 `null`·수가 아닌 칸은 합에서 뺀다. 백분율은 `scale: 100` + `unit: percent`. README §4.12.
         */
        DerivedColumn: {
            denominator: components["schemas"]["DeriveTerm"];
            /** @description 계산한 칸 이름. 원천 결과 칸·`per`와 겹치지 않는다(V13). */
            name: components["schemas"]["Column"];
            numerator: components["schemas"]["DeriveTerm"];
            /**
             * @description 지금은 `ratio` 하나. 같은 버전에서 값을 **추가**할 수 있다(README §8).
             * @enum {unknown}
             */
            op: "ratio";
            /**
             * @description 결과에 곱하는 수. 백분율은 100.
             * @default 1
             */
            scale?: number;
        };
        /** @description 합할 칸(`column`, 원천 결과의 수 칸)과 합에 넣을 행(`where`, 생략하면 묶음의 모든 행). `where`가 상수 참조면 그 상수는 `eq`·`in` 노드 하나여야 하고 그 필드가 원천 결과 칸이어야 한다 — server가 펼칠 때 `{column, in}`으로 바꿔 준다(V13, README §4.12). */
        DeriveTerm: {
            column: components["schemas"]["Column"];
            where?: components["schemas"]["RowFilter"] | components["schemas"]["ConstRef"];
        };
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
            derive?: components["schemas"]["Derive"];
            /** @constant */
            kind: "line";
            measures: components["schemas"]["Measures"];
            ref_lines?: components["schemas"]["RefLines"];
            /** @description 계열을 가르는 칸(`time_series.group_by`의 필드). 없으면 계열 하나. `derive`가 있으면 `derive.per`에 있어야 한다. */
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
        /** @description 첫 값이 기본이고 나머지는 화면의 전환 단추로 고른다(bps ↔ pps). 상한 4는 S10에서 유지했다(README §4.15) — 더 그릴 값이 있으면 위젯을 하나 더 둔다. */
        Measures: components["schemas"]["Measure"][];
        /**
         * 위·아래 거울 영역 시계열
         * @description `split.column` 값이 `up`이면 위, `down`이면 아래로 그린다(M-DD5: 위 = inbound, 아래 = outbound). 색은 `series`.
         */
        MirrorAreaViz: {
            /** @constant */
            kind: "mirror_area";
            measures: components["schemas"]["Measures"];
            ref_lines?: components["schemas"]["RefLines"];
            series?: components["schemas"]["Column"];
            split: {
                column: components["schemas"]["Column"];
                down: string;
                up: string;
            };
        };
        /** @description `value`: 고정 값 — 그리는 값과 같은 단위(`rate`·`scale`을 거친 뒤의 단위, 백분율은 0~100). `column`: 같은 질의의 결과 칸 — 버킷마다 그 칸의 **가장 큰 값**(계열을 가리지 않는다)을 계단선으로, 값이 없는 버킷은 끊는다. `rate`를 적용하지 않는다. `measure`가 있으면 그 값(`measures[].column`)을 고를 때만 보인다. `side`는 `mirror_area`에만 — 생략하면 위·아래 둘 다. */
        RefLine: {
            column?: components["schemas"]["Column"];
            label: components["schemas"]["Title"];
            measure?: components["schemas"]["Column"];
            /** @enum {unknown} */
            side?: "up" | "down";
            value?: number;
        } & (unknown | unknown);
        /**
         * 기준선 (S10)
         * @description 시계열 위에 겹쳐 그리는 가로선(M-DD8 임계값, 자원 80%). README §4.14.
         */
        RefLines: components["schemas"]["RefLine"][];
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
            derive?: components["schemas"]["Derive"];
            /** @constant */
            kind: "stat";
            /** @description 장비 상태 원천(`row_count`)에만(V10). 받은 행 가운데 맞는 행만 센다(README §4.13). 뜻은 `RowFilter`와 같다. */
            row_filter?: components["schemas"]["RowFilter"];
            /**
             * @description `warn_when_nonzero`: 0이 아니면 경고색(D3 고위험, D11 끊긴 장비 수).
             * @default neutral
             * @enum {unknown}
             */
            tone?: "neutral" | "warn_when_nonzero";
            /** @description `column`은 원천 결과 칸, `derive`가 있으면 계산한 칸(README §4.12), 장비 상태 원천이면 `row_count`(받은 행 수, README §4.13). */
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
