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
         * 기준선 띠 (S11, BL1·BL2, SC2-D2)
         * @description "같은 요일·같은 시각의 평소"를 띠로 그린다. 화면이 원천 요청을 **1시간 간격 시계열**로 바꿔 지난 `weeks`주를 한 번 읽고, 버킷(또는 타일 기간)마다 지난 주들의 같은 시각 값의 가운데값 ± `k` × (MAD × 1.4826)를 계산한다(README §4.22). `last_week`면 7일 앞의 같은 구간을 한 번 더 읽어 흐린 선(시계열) 또는 변화 배지의 비교 값(타일)으로 쓴다. 쌓인 데이터가 1주 미만이면 띠를 그리지 않고 "기준선 쌓는 중(N일)".
         */
        Baseline: {
            /**
             * @description 띠 반폭 = k × MAD × 1.4826(기본 3).
             * @default 3
             */
            k?: number;
            /**
             * @description 지난주 같은 구간(7일 앞) 질의를 하나 더 보낸다(기본 참). 원천 `compare: previous_period`와 함께 쓰지 않는다(V28).
             * @default true
             */
            last_week?: boolean;
            /** @description 띠를 그릴 값(`measures[].column` 또는 타일 `value.column`). 생략하면 첫 값. 다른 값을 고르면 띠를 숨긴다. */
            measure?: components["schemas"]["Column"];
            /** @description 반폭의 아래 한계 = max(`abs`, 가운데값 × `rel`). 늘 0인 칸에서 1건만 와도 벗어남으로 뜨는 잡음을 막는다(기본 1건·10%). */
            min_width?: {
                /** @default 1 */
                abs?: number;
                /** @default 0.1 */
                rel?: number;
            };
            /**
             * @description 지난 몇 주(기본 4, SC2-D2).
             * @default 4
             */
            weeks?: number;
            /** @description 계열이 여럿인 시계열에서 띠를 그릴 행(예: `action = deny`). 맞는 행의 값을 버킷마다 더해 **한 줄**의 띠를 만든다. 생략하면 모든 행의 합. `mirror_area`는 위·아래(`split`)마다 띠 하나씩. */
            where?: components["schemas"]["RowConditions"];
        };
        ChainStage: {
            /** @description 건수 칸. 고른 행의 합이 1 이상이면 그 단계가 있다. */
            count: components["schemas"]["Column"];
            /** @description 처음 시각 칸(`min(event_time)`). */
            first: components["schemas"]["Column"];
            id: components["schemas"]["QueryId"];
            /** @default main */
            input?: components["schemas"]["QueryId"];
            label: components["schemas"]["Title"];
            /** @description 마지막 시각 칸(`max(event_time)`). */
            last: components["schemas"]["Column"];
            /**
             * @description 거짓이면 키와 무관한 공통 단계(행에 `key` 칸이 없다 — 예: 출발지 하나의 정찰은 표적마다 나뉘지 않는다). 기본 참.
             * @default true
             */
            per_key?: boolean;
            where?: components["schemas"]["RowConditions"];
        };
        /**
         * 단계 잇기 (S11, CO1·CO2, SC2-R6)
         * @description 단계(2~4)마다 질의 결과의 행을 고르고(`where`), 키(`key`)마다 단계의 처음·마지막 시각과 건수를 모은 뒤 **순서대로 이어지는지**를 화면이 본다(README §4.24). `tolerance_s` = 장비 사이 시각 어긋남 허용(기본 ±60초). 키가 하나면 단계 칸 셋(짝 문서 §11), 여럿이면 키마다 한 줄(`rows`개).
         */
        ChainViz: {
            /** @description 단계를 잇는 개체 칸(예: 표적 `dst_ip`, 여러 출발지면 `src_ip`). 생략하면 모든 행이 한 키(화면 인자로 이미 개체 하나를 골랐을 때). */
            key?: components["schemas"]["Column"];
            /** @constant */
            kind: "chain";
            /**
             * @description 키가 여럿일 때 그릴 줄 수(이은 단계 수 큰 순, 같으면 첫 시각 이른 순).
             * @default 10
             */
            rows?: number;
            stages: components["schemas"]["ChainStage"][];
            /** @default 60 */
            tolerance_s?: number;
            /** @description 첫 단계에서 마지막 단계까지 허용하는 길이. 생략하면 화면 기간. 7일 이하. */
            window?: components["schemas"]["RelativeRange"];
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
         * 늘면 좋은가 나쁜가 (S11, SC2-R2)
         * @description 변화 배지·기준선 벗어남의 색과 탭 머리 "!"의 방향(README §4.22). `up_bad` = 늘면 나쁨(차단·탐지·고위험 — 늘 때 위험 상태색, 띠 **위**로 벗어나면 경보). `up_good` = 늘면 좋음 = **줄면 나쁨**(정상 통과 트래픽·정상 유지율 — 띠 **아래**로 벗어나면 경보). `neutral` = 방향 없음(보조 글자색, 띠 양쪽 모두 "평소와 다름"). 없으면 `neutral`.
         * @enum {unknown}
         */
        DeltaPolarity: "up_bad" | "up_good" | "neutral";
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
        /** @description 장비 유형 **이름**(schema/dictionaries/device-type.json의 `name`, 예: `NGFW`). 코드가 아니라 이름을 쓰는 이유: 콘텐츠는 사람이 읽고 고치는 파일이고, 코드로 바꾸는 일은 생성기·server가 한다(검색 프리셋과 같다). */
        DeviceTypeName: string;
        /**
         * 사건 띠 (S12, EN1)
         * @description 개체 하나(IP·존·장비 …)의 **장비를 가로지른 시간축**. 줄(`lane` 칸 값, 보통 `device_type`) 하나에 버킷마다 점(크기 3단계 = 값의 세 구간), 같은 x축에 공격 구간 막대(`spans`). 원천은 `time_series` + `group_by`에 `lane`(V31). README §4.31.
         */
        EventStripViz: {
            /** @constant */
            kind: "event_strip";
            lane: components["schemas"]["Column"];
            /** @description 구간 막대 줄. `input`(검색 보조 질의, 보통 `from: attacks`)의 행마다 [`start`, `end` 또는 지금) 막대를 `lane_label` 줄에 그린다. `label` 칸 값을 막대 위 작은 글자로. */
            spans?: {
                end: components["schemas"]["Column"];
                input: components["schemas"]["QueryId"];
                label?: components["schemas"]["Column"];
                lane_label: components["schemas"]["Title"];
                open_when?: {
                    column: components["schemas"]["Column"];
                    equals: string | number;
                };
                start: components["schemas"]["Column"];
            };
            value: components["schemas"]["Measure"];
            where?: components["schemas"]["RowConditions"];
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
        /**
         * 요일 × 시간 히트맵 (S11, VA1)
         * @description 7행(요일) × 24열(시). 원천은 `time_series` 간격 `1h`(`auto_interval` 거짓). 버킷 시작을 **보는 사람 브라우저 시간대**(SC2-D10)의 요일·시로 접고, 기간 안에 그 칸이 나온 횟수로 나눈다(`fold: avg`, 기본) 또는 더한다(`sum`). 빈 버킷은 0, 기간 밖 칸(7일 미만)은 "없음" 무늬. 색 = 계열 1 한 색 5단계(짝 문서 §7.2). README §4.26.
         */
        HeatmapWeekViz: {
            /**
             * @default avg
             * @enum {unknown}
             */
            fold?: "avg" | "sum";
            /** @constant */
            kind: "heatmap_week";
            value: components["schemas"]["Measure"];
            /**
             * @default mon
             * @enum {unknown}
             */
            week_start?: "mon" | "sun";
            /** @description 계열이 여럿이면 더할 행. 생략하면 모든 행의 합. */
            where?: components["schemas"]["RowConditions"];
        };
        Layer: {
            /** @description 그 층의 그림. `line`·`stacked_bar`·`mirror_area` 모양 그대로(`baseline`은 두지 않는다 — 질의 예산, V25). */
            chart: components["schemas"]["LineViz"] | components["schemas"]["StackedBarViz"] | components["schemas"]["MirrorAreaViz"];
            /** @default main */
            input?: components["schemas"]["QueryId"];
            label?: components["schemas"]["Title"];
            /**
             * @description 높이 비율(1~3, 기본 1).
             * @default 1
             */
            weight?: number;
        };
        /**
         * 위아래로 쌓은 그림 — 보조축 없음 (S11, DH1·DL1)
         * @description 층(2~3)마다 작은 시계열 그림 하나를 위아래로 쌓고 x축(시간)·십자선을 함께 쓴다. **축은 층마다 하나** — 한 그림에 단위가 다른 두 축을 두지 않는다(짝 문서 §11). 층의 원천은 `time_series` 질의(원천 또는 보조)이고 위젯 안에서 같은 간격이다. `shade` = 기간 음영(공격 구간). README §4.25.
         */
        LayersViz: {
            /** @constant */
            kind: "layers";
            layers: components["schemas"]["Layer"][];
            shade?: components["schemas"]["Shade"];
        };
        /** 선 시계열 */
        LineViz: {
            baseline?: components["schemas"]["Baseline"];
            delta_polarity?: components["schemas"]["DeltaPolarity"];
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
            tags?: components["schemas"]["Tags"];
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
            baseline?: components["schemas"]["Baseline"];
            delta_polarity?: components["schemas"]["DeltaPolarity"];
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
        /**
         * 공격 전·중·후 비교 (S11, DL1·DL4, SC2-R7)
         * @description 원천 = `time_series` + `time.anchor`(`part: span`). 버킷을 시작 시각(`bucket_start`)으로 전(< 시작)·중(시작 ≤ · < 끝)·후(≥ 끝) 세 구간에 나눠 줄마다 모은다(README §4.25). 진행 중이면 후 구간은 "진행 중". 구간 경계는 버킷 단위라 간격만큼 어긋날 수 있다(카드 발에 적는다).
         */
        PhaseCompareViz: {
            /** @constant */
            kind: "phase_compare";
            /** @description 구간마다 계산하는 비율 줄(차단 비율). 뜻은 `derive` `ratio`와 같다(분모 0이면 "–"). */
            ratios?: {
                delta_polarity?: components["schemas"]["DeltaPolarity"];
                denominator: components["schemas"]["DeriveTerm"];
                label: components["schemas"]["Title"];
                numerator: components["schemas"]["DeriveTerm"];
                /** @default 100 */
                scale?: number;
                /** @default percent */
                unit?: components["schemas"]["Unit"];
            }[];
            rows: components["schemas"]["PhaseRow"][];
        };
        PhaseRow: {
            column: components["schemas"]["Column"];
            delta_polarity?: components["schemas"]["DeltaPolarity"];
            label: components["schemas"]["Title"];
            /** @default 1 */
            multiplier?: number;
            /**
             * @description `sum` = 구간 합, `avg_rate` = 구간 합 ÷ 구간 초 × `multiplier`(평균 bps), `max_rate` = 가장 큰 버킷의 초당 값(최고 bps), `max` = 가장 큰 버킷 값.
             * @enum {unknown}
             */
            reduce: "sum" | "avg_rate" | "max_rate" | "max";
            unit?: components["schemas"]["Unit"];
            /**
             * @description 참이면 "공격 전 대비" 칸 = 중 ÷ 전 × 100(DL4 정상 유지율 — 통과 트래픽이면 100%에 가까울수록 좋다). 전이 0이면 "–".
             * @default false
             */
            vs_pre?: boolean;
            where?: components["schemas"]["RowConditions"];
        };
        /**
         * 위젯 안 질의 이름 (S11)
         * @description 한 위젯의 질의를 가리키는 이름. `main` = 위젯의 원천(`source`) 자체, 그 밖은 보조 질의 `source.inputs[].id`(README §4.21). 위젯 안에서 겹치지 않는다. 보조 질의 ID로 `main`은 쓸 수 없다(생성기 V21).
         */
        QueryId: string;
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
         * 상대 기간
         * @description `<양수><단위>`, 단위 m(분)·h(시)·d(일). 화면이 지금 시각에서 풀어 IR의 절대 `time_range`로 바꾼다(IR 미결정 I2와 같은 방식).
         */
        RelativeRange: string;
        /**
         * 행 조건 목록 (S11)
         * @description 모두 참(and)인 `RowFilter` 목록. 받은 행 가운데 고를 행을 정한다(기준선 `where`, 점수 칸 `where`, 단계 `where`, 전중후 줄 `where`). 비교 규칙은 README §4.9.
         */
        RowConditions: components["schemas"]["RowFilter"][];
        /**
         * 받은 행 거르기
         * @description 화면이 원천에서 받은 행 가운데 `column` 값이 `equals`와 같거나 `in`의 값 하나와 같은 행만 그린다. **질의는 바꾸지 않는다** — 집계 뒤 조건(SQL `HAVING`)이 IR에 없어(README §9 CT-Q1 (b)) 쓰는 칸이다. 원천 `limit`에 잘린 행은 거를 수 없으므로 원천 `limit`을 넉넉히 둔다. 비교: 수는 수로(1 = 1.0), 문자열은 글자 그대로, 값이 `null`이거나 칸이 없으면 남기지 않는다. `hide_when_empty`(list)는 거른 뒤의 행 수로 판단한다. README §4.8.
         */
        RowFilter: {
            column: components["schemas"]["Column"];
            equals?: string | number;
            /** @description S11: 수 비교(칸 값 > 이 값). 칸 값이 수가 아니거나 `null`이면 거짓. */
            gt?: number;
            /** @description S11: 칸 값 ≥ 이 값. */
            gte?: number;
            in?: (string | number)[];
            /** @description S11: 칸 값 < 이 값. */
            lt?: number;
            /** @description S11: 칸 값 ≤ 이 값. */
            lte?: number;
            /**
             * @description S12: 칸 값(시각)이 **화면 기간** [from, to) 안이다. 되돌아보기 기간(`time.lookback`)으로 읽은 처음 본 시각에서 '이 기간에 처음 본 것'만 남긴다(NW1·NW4, README §4.29). 칸 값이 시각이 아니거나 `null`이면 거짓.
             * @constant
             */
            within_range?: true;
        } & (unknown | unknown | unknown | unknown | unknown | unknown | unknown);
        /**
         * 행 추이 스파크라인 (S11, VA4)
         * @description 순위 표의 행마다 작은 추이를 "추이" 칸(폭 96px)에 그린다. `input` = `time_series` 보조 질의(`group_by`에 `key`, `then`으로 원천의 `key` 값만). 행의 키와 같은 계열의 `column`을 버킷마다 그린다. 빈 버킷은 0. README §4.26.
         */
        RowTrend: {
            column: components["schemas"]["Column"];
            input: components["schemas"]["QueryId"];
            key: components["schemas"]["Column"];
            label?: components["schemas"]["Title"];
        };
        /**
         * 위험 점수 (S11, RK1·RK2, SC2-D3·R5)
         * @description 원천(후보)과 보조 질의의 행을 `key`로 이어 키마다 점수 0~100과 **항목별 기여(이유 칩)**를 계산해 `name`·`reasons` 칸을 표에 더한다(README §4.23). 가중치는 `constants.json` `scores.<model>`에 있고 server가 펼칠 때 항목마다 풀어 준다 — 화면은 상수 파일을 모른다. 기계 학습이 아니다.
         */
        Score: {
            /** @description 키마다 이은 칸. `input`(기본 `main`)의 행 중 키(`key` 칸, 기본 `score.key`)가 같고 `where`에 맞는 행의 `column`을 `agg`(기본 `sum`)로 모은다. 맞는 행이 없으면 0(`sum`) 또는 `null`(`max`). `where`의 `within_range`는 화면 기간으로 읽는다(S14, README §4.23). */
            columns: {
                /**
                 * @default sum
                 * @enum {unknown}
                 */
                agg?: "sum" | "max";
                column: components["schemas"]["Column"];
                /** @default main */
                input?: components["schemas"]["QueryId"];
                /** @description S14: 이 입력 행에서 키 값을 읽을 칸(기본 `score.key`). 보조 질의가 같은 개체를 다른 칸 이름으로 돌려줄 때 — 원천 `entities`의 `entity_ip`를 `src_ip` 키에 잇는다. 값은 같은 타입으로 비교한다(IP는 정규 표기). */
                key?: components["schemas"]["Column"];
                name: components["schemas"]["Column"];
                where?: components["schemas"]["RowConditions"];
            }[];
            /** @description 점수 항목. 값 = 이은 칸 하나(`column`), 여럿 중 큰 것(`max`), 두 칸의 비(`ratio` — 분모 0·`null`이면 항목 0점). 점수 규칙(구간·단위 점수)은 모델 상수에 있다. */
            factors: components["schemas"]["ScoreFactor"][];
            /** @description 개체 칸(예: `src_ip`). 원천 결과 칸이다. 키 = 원천 행의 값(후보). 보조 질의 행은 그 질의의 키 칸(`columns[].key`, 기본 이 이름) 값이 같으면 잇는다. 보조 질의에만 있는 키는 버린다. */
            key: components["schemas"]["Column"];
            /**
             * @description 이 점수보다 작은 키는 그리지 않는다(기본 1 — 0점은 "먼저 볼 것"이 아니다).
             * @default 1
             */
            min_score?: number;
            /** @description `constants.json` `scores`의 이름. */
            model: components["schemas"]["ConstantName"];
            /** @description 점수 칸 이름(정수 0~100). */
            name: components["schemas"]["Column"];
            /** @description 이유 칸 이름. 값 = 0점보다 큰 항목 목록(라벨·값·점수, 점수 큰 순). 화면은 칩으로 그린다. */
            reasons: components["schemas"]["Column"];
            /**
             * @description 그릴 행 수(점수 큰 순, 같으면 원천 순서). 기본 10.
             * @default 10
             */
            top?: number;
        };
        ScoreFactor: {
            column?: components["schemas"]["Column"];
            /** @description 이 항목이 뜻을 갖는 장비 유형 이름. 테넌트에 이 유형의 등록 장비가 하나도 없으면 server가 항목을 뺀다(§4.13 "DDoS 장비가 없으면 DDoS 관여는 빠진다"). */
            device_types?: components["schemas"]["DeviceTypeName"][];
            /** @description 모델 상수의 항목 이름. */
            factor: components["schemas"]["ConstantName"];
            max?: components["schemas"]["Column"][];
            /** @description [분자 칸, 분모 칸]. */
            ratio?: components["schemas"]["Column"][];
        } & (unknown | unknown | unknown);
        /**
         * 기간 음영
         * @description `input`(검색 원천 질의, 보통 `from: attacks`)의 행마다 [`start`, `end`)를 모든 층 뒤에 상태 "위험" 색 6~8%로 칠한다(짝 문서 §7.2). `end`가 `null`이거나 `open_when`이 맞으면 지금까지. 화면 기간 밖은 자른다. 행은 앞에서 50개까지.
         */
        Shade: {
            end: components["schemas"]["Column"];
            input: components["schemas"]["QueryId"];
            label?: components["schemas"]["Column"];
            open_when?: {
                column: components["schemas"]["Column"];
                equals: string | number;
            };
            start: components["schemas"]["Column"];
        };
        /** 누적 막대 시계열 */
        StackedBarViz: {
            /** @constant */
            kind: "stacked_bar";
            measures: components["schemas"]["Measures"];
            series?: components["schemas"]["Column"];
        };
        /** 숫자 타일 */
        StatViz: {
            baseline?: components["schemas"]["Baseline"];
            delta_polarity?: components["schemas"]["DeltaPolarity"];
            derive?: components["schemas"]["Derive"];
            /** @constant */
            kind: "stat";
            /**
             * @description S11: 원천이 `time_series`일 때 타일 값을 버킷에서 만드는 법(README §4.22). `sum` = 버킷 합(건수·합계는 기간 전체 값과 같다), `max` = 가장 큰 버킷, `last` = 마지막 버킷. 시계열 원천의 `stat`에는 필수, 그 밖에는 두지 않는다(V22). `distinct_count`는 버킷 합이 기간 값과 다르므로 `sum`을 쓰지 않는다(V22).
             * @enum {unknown}
             */
            reduce?: "sum" | "max" | "last";
            /** @description 장비 상태·알람 원천(`row_count`)에만(V10). 받은 행 가운데 맞는 행만 센다(README §4.13·§4.35). 뜻은 `RowFilter`와 같다. */
            row_filter?: components["schemas"]["RowFilter"];
            /**
             * @description S11: 타일 아래 작은 추이(짝 문서 §6). 시계열 원천(`reduce`)의 버킷을 그대로 그린다 — 질의를 더하지 않는다.
             * @default false
             */
            spark?: boolean;
            /**
             * @description `warn_when_nonzero`: 0이 아니면 경고색(D3 고위험, D11 끊긴 장비 수).
             * @default neutral
             * @enum {unknown}
             */
            tone?: "neutral" | "warn_when_nonzero";
            /** @description `column`은 원천 결과 칸, `derive`가 있으면 계산한 칸(README §4.12), 장비 상태·알람 원천이면 `row_count`(받은 행 수, README §4.13·§4.35). */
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
        /**
         * 행 꼬리표 (S12)
         * @description 행마다 조건으로 붙이는 꼬리표 칸(예: BH1 '포트 스캔'·'훑기'). `rules`를 차례로 보고 **처음 맞는 규칙의 `value`**가 그 행의 `name` 칸 값이 된다(없으면 `null`). 표 `columns`가 `name`을 가리키면 그 칸에 `label` 칩(`tone` 색 + 글자)을 그리고, `row_filter`도 `name`을 볼 수 있다(꼬리표 → 행 거르기 순서). 질의는 바꾸지 않는다. README §4.32.
         */
        Tags: {
            label?: components["schemas"]["Title"];
            name: components["schemas"]["Column"];
            rules: {
                label: components["schemas"]["Title"];
                /**
                 * @default neutral
                 * @enum {unknown}
                 */
                tone?: "neutral" | "info" | "warning" | "critical";
                value: string;
                when: components["schemas"]["RowConditions"];
            }[];
        };
        /** @description 기본 문구. 번역은 화면 쪽이 한다(security-content.md §4.6 규칙 5). */
        Title: string;
        /** 순위 표 */
        TopTableViz: {
            columns: components["schemas"]["TableColumn"][];
            /** @constant */
            kind: "top_table";
            /**
             * @description S11(VA4): 행마다 지난 기간 대비 순위 변화(↑3 · ↓2 · 신규 · =)를 "변화" 칸으로 그린다. 원천의 `compare: previous_period` 질의를 쓴다 — 원천에 그것이 있어야 한다(V26). README §4.26.
             * @default false
             */
            rank_change?: boolean;
            row_filter?: components["schemas"]["RowFilter"];
            row_trend?: components["schemas"]["RowTrend"];
            score?: components["schemas"]["Score"];
            tags?: components["schemas"]["Tags"];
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
            kind: "stat" | "line" | "stacked_bar" | "mirror_area" | "gantt" | "top_table" | "matrix" | "bar" | "list" | "heatmap_week" | "chain" | "phase_compare" | "layers" | "event_strip";
        } & (components["schemas"]["StatViz"] | components["schemas"]["LineViz"] | components["schemas"]["StackedBarViz"] | components["schemas"]["MirrorAreaViz"] | components["schemas"]["GanttViz"] | components["schemas"]["TopTableViz"] | components["schemas"]["MatrixViz"] | components["schemas"]["BarViz"] | components["schemas"]["ListViz"] | components["schemas"]["HeatmapWeekViz"] | components["schemas"]["ChainViz"] | components["schemas"]["PhaseCompareViz"] | components["schemas"]["LayersViz"] | components["schemas"]["EventStripViz"]);
    };
    responses: never;
    parameters: never;
    requestBodies: never;
    headers: never;
    pathItems: never;
}
export type $defs = Record<string, never>;
export type operations = Record<string, never>;
