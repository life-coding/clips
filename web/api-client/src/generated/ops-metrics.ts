/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/ops-metrics.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/ops/listeners": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 수신 리스너 목록과 상태
         * @description **저장된 리스너**(PostgreSQL `data.listener`) 전부에 ingest가 알려 준 실제 상태를 붙여 돌려준다(S5).
         *     ingest 설정 파일의 씨앗 리스너는 DB가 비었을 때 한 번 DB에 들어가므로(IC-D10) 따로 보이지 않는다.
         *
         *     `503`: server가 PostgreSQL을 읽을 수 없다. ingest 상태를 아직 받지 못했으면 `200`에 행의 `status: pending`이다.
         *
         */
        get: operations["listListeners"];
        put?: never;
        /**
         * 수신 리스너 추가 (저장한다)
         * @description 리스너를 **PostgreSQL에 저장하고 설정 리비전을 올린다**(S5, IC-R2). ingest는 다음 설정 스냅샷을 받아 소켓을 연다
         *     (ingest-config.yaml `GET /internal/config/snapshot`). 재기동해도 저장된 리스너가 그대로 열린다.
         *
         *     **비동기다.** `201`은 "저장했다"는 뜻이고 "열었다"는 뜻이 아니다. 응답의 `status`는 보통 `pending`이고,
         *     ingest가 적용하면 목록·단건 조회에서 `listening`(또는 열지 못하면 `error`와 이유)으로 바뀐다. 반영 지연 목표는 5초다(IC-N8).
         *
         *     | 경우 | 응답 |
         *     |---|---|
         *     | 본문이 `ListenerSpec`과 다르다(포트 범위, 이름 길이 등) | `400 common.bad-request` |
         *     | 같은 `target_instance` 범위에 같은 `protocol`·`bind`·`port` 리스너가 이미 있다(`target_instance`가 `null`인 리스너는 모든 ingest와 겹친다) | `409 data.ops.listener-port-in-use` |
         *     | 리스너 수 상한(32, `data.ingest.listeners.max`)을 넘는다, `protocol`이 `tls`인데 `tls_profile`이 없다 | `422 data.ingest.listener-rejected`. `detail`에 이유 |
         *     | 본문 상한(64 KiB) 초과 | `413 common.payload-too-large` |
         *
         *     특권 포트·없는 바인드 주소·모르는 `tls_profile`처럼 **ingest 호스트에서만 알 수 있는 실패**는 여기서 거절하지 않는다 —
         *     저장한 뒤 ingest가 열지 못하면 그 리스너의 `status`가 `error`가 되고 `error`에 이유가 담긴다(다른 리스너 적용은 막지 않는다).
         *
         *     `id`는 server가 정한다. 권고 형식은 `<protocol>-<port>`(예: `udp-5514`)이고 겹치면 뒤에 `-2`처럼 붙인다. `name`을 생략하면 `id`와 같다.
         *     본문의 `device_type`·`format_version`(S4까지의 칸)은 무시한다(info.description "S5 리스너 변경과 호환 방침").
         *     변경은 감사 이벤트(ADR-0006, 변경 전후)로 남긴다(IC-N6).
         *
         */
        post: operations["createListener"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ops/listeners/{listenerId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        /**
         * 리스너 하나의 설정과 상태
         * @description 저장된 리스너 하나와 ingest별 실제 상태(`instances[]`)다. 저장되지 않은 `listenerId`는 `404`다.
         *
         *     `503`: server가 PostgreSQL을 읽을 수 없다. 이때 "없다"(`404`)로 답하지 않는다 — 있는 리스너를 없다고 말하게 된다(S4 규칙 그대로).
         *
         */
        get: operations["getListener"];
        /**
         * 리스너 수정·중지 (저장한다, S5)
         * @description 본문 전체로 **바꿔 쓴다**(빠진 선택 칸은 기본값이 된다). 중지는 `enabled: false`, 다시 켜기는 `enabled: true`다.
         *     저장하고 설정 리비전을 올리며, ingest는 스냅샷 차이를 보고 그 리스너만 닫고 다시 연다(같은 포트를 다시 여는 짧은 빈틈의
         *     UDP 버림은 `udp_dropped_total`로 센다, IC-N2). 오류 규칙은 `POST /api/v1/ops/listeners`와 같다.
         *     `404`는 저장되지 않은 `listenerId`다(PUT으로 새로 만들지 않는다).
         *
         */
        put: operations["updateListener"];
        post?: never;
        /**
         * 수신 리스너 삭제 (저장된 설정에서 뺀다)
         * @description 저장된 설정에서 리스너를 지우고 설정 리비전을 올린다. ingest는 스냅샷을 받아 소켓을 닫고, 이미 읽은 줄은 Journal로 넘긴다.
         *     이미 Journal에 들어간 레코드는 그대로 남는다. **멱등이다.** 없는 리스너를 지우면 `204`다.
         *     잠시 멈추려면 지우지 말고 `PUT`으로 `enabled: false`를 둔다.
         *
         */
        delete: operations["deleteListener"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ops/listeners/{listenerId}/test-logs": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 리스너로 테스트 로그 보내기 (S5, IC-R16)
         * @description server가 샘플 로그를 만들어 **이 리스너 하나로만** 보낸다. 부하 생성 도구(loadgen)를 대신하는 제품 기능이다
         *     (J10 결정 2a). 보낼 곳(호스트·포트)은 요청으로 받지 않는다 — server가 저장된 리스너에서 정한다.
         *
         *     | 규칙 | 내용 |
         *     |---|---|
         *     | 상한 | `count` 1~1,000, `eps` 1~100. **server가 강제한다**(화면 검사를 믿지 않는다, docs/coding-rules.md §3.3). 넘으면 `400` |
         *     | 동시 실행 | 리스너 하나에 하나. 진행 중이면 `409 data.ops.test-logs-busy` |
         *     | 대상 | 리스너의 `port`. 주소는 그 리스너를 연 ingest 호스트(`bind`가 모든 인터페이스면 루프백). `target_instance`가 `null`이고 ingest가 여럿이면 server가 수집하는 첫 ingest 하나로만 보낸다 |
         *     | 프로토콜 | `udp`·`tcp`만. `tls`·`http`는 `422 data.ops.test-logs-rejected`(TLS는 서버 인증서 신뢰, HTTP는 장비 토큰이 필요하다) |
         *     | 리스너 상태 | `enabled`가 아니거나 어느 ingest에서도 `listening`이 아니면 `422 data.ops.test-logs-rejected` |
         *     | 로그 모양 | `device_type_code`의 기본 로그 유형 예시(콘텐츠 `schema/log-schema.json`의 `example`)로 만든다. 생략하면 syslog 봉투만 있는 짧은 줄이다 |
         *     | 출발지 | server 호스트다. 등록 장비의 출발지가 아니면 이 로그는 **미등록 출발지**로 저장·집계된다(IC-R5) — 화면이 알린다 |
         *
         *     `202`는 "보내기 시작했다"는 뜻이다. 보낸 결과는 리스너 카운터(`counters.received_events_total`)로 본다.
         *     실행은 감사 이벤트로 남긴다.
         *
         */
        post: operations["sendListenerTestLogs"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ops/loadgen": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 부하 생성 상태
         * @description loggen(흐름 B)의 현재 상태를 돌려준다. **PoC 전용**이다. 단계 2에서 제거한다.
         *
         *     개발 빌드 전용. 제품 기본 설정(app.visibility.ops.loadgen.enabled=false)에서는 경로가 없어 404.
         *
         */
        get: operations["getLoadgenState"];
        /**
         * 부하 생성 시작·정지·EPS 변경
         * @description 개발 빌드 전용. 제품 기본 설정(app.visibility.ops.loadgen.enabled=false)에서는 경로가 없어 404.
         *
         *     **PoC 전용.** 부하를 걸고 바로 옆 화면에서 결과를 보는 것이 PoC 콘솔의 핵심
         *     사용 방식이다 (J1).
         *
         *     | `action` | 뜻 |
         *     |---|---|
         *     | `start` | 시작한다. 이미 돌고 있으면 설정을 바꾼다(= `update`) |
         *     | `update` | 돌고 있는 생성기의 `target_eps`·`modules`를 바꾼다. 멈춰 있으면 400 |
         *     | `stop` | 정지한다. 멈춰 있으면 그대로 200 (멱등) |
         *
         *     응답은 명령 적용 **후의** 상태다. `start`는 즉시 돌아오고, 실제 EPS는
         *     `actual_eps`로 확인한다.
         *
         */
        put: operations["setLoadgenState"];
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ops/pipeline": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 파이프라인 현재 스냅샷
         * @description clips-server가 링버퍼에 가진 **가장 최근 스냅샷**을 돌려준다.
         *     화면을 처음 열 때 쓰고, 이후는 `/stream`으로 받는다.
         *
         */
        get: operations["getPipelineSnapshot"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ops/pipeline/stream": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 파이프라인 스냅샷 스트림 (SSE, 1초 주기)
         * @description `text/event-stream`으로 스냅샷을 1초마다 내려보낸다.
         *
         *     이벤트 형식:
         *
         *     ```
         *     event: snapshot
         *     id: 1764547200000
         *     data: {"collected_at":"2026-12-01T00:00:00Z", ...}
         *
         *     : keep-alive
         *     ```
         *
         *     | 항목 | 규칙 |
         *     |---|---|
         *     | `event` | `snapshot` 하나다. 종류가 늘어나면 이름을 추가한다(추가만) |
         *     | `data` | `PipelineSnapshot` JSON 한 줄 |
         *     | `id` | `collected_at`의 epoch 밀리초. 재연결 시 `Last-Event-ID`로 쓴다 |
         *     | keep-alive | 데이터가 없어도 15초마다 주석 줄(`:`)을 보낸다 |
         *     | 재연결 | 클라이언트가 자동 재연결한다. 서버는 밀린 스냅샷을 몰아서 보내지 않는다(최신 것만) |
         *     | 끊김 | 스트림이 끊기면 화면은 **"데이터 없음"을 표시**한다. 마지막 값을 계속 그리지 않는다 |
         *
         */
        get: operations["streamPipelineSnapshots"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ops/storage/daily": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 일별 저장 사용량 (ST-K6, H39)
         * @description Monitor › System의 "일별 저장 사용량"(최근 30일 막대 + 하루 평균·최대). 지금 사용량·남은 일수(`IoMetrics`)만으로는
         *     "하루에 얼마씩 쌓이는가"의 이력을 모른다 — 그 이력이다.
         *
         *     값 = 원본 테이블의 **일 파티션 크기 합**(ClickHouse `system.parts` 활성 part의 `bytes_on_disk`, 파티션 = `event_time`의 UTC
         *     날). 그 날 발생한 로그가 **지금** 차지하는 디스크다(압축·병합 뒤). 롤업·상태 표(연 단위 파티션)는 날로 나눌 수 없어
         *     `rollup_bytes`로 따로 준다. 보관 기간·디스크 상한으로 지운 날은 0이다.
         *
         *     평균·최대는 창 안의 **끝난 날**(오늘 UTC 제외)만으로 낸다 — 오늘은 아직 쌓이는 중이다. 저장소가 ClickHouse가 아니면 503.
         *
         */
        get: operations["getStorageDailyUsage"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/listeners": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * ingest 프로세스가 지금 연 리스너 목록 (ingest가 직접 노출, 조회만)
         * @description **ingest 프로세스**(D·E)가 `/internal/metrics`와 **같은 내부 포트**에서 연다. server는 이 목록으로 리스너별 실제 상태
         *     (`Listener.instances[]`)를 채운다.
         *
         *     | 항목 | 규칙 |
         *     |---|---|
         *     | 노출 범위 | `/internal/metrics`와 같다. **외부 노출 금지**, 루프백 바인드 (ADR-0008) |
         *     | 인증 | 내부 토큰(`internalToken`, common.yaml §5). 없거나 틀리면 `401` |
         *     | 대상 | ingest가 **지금 적용한 설정**(설정 스냅샷, 또는 스냅샷이 없을 때 설정 파일의 첫 기동 씨앗)으로 연 리스너 |
         *     | 조회만 (S5) | 추가·삭제 경로는 없다. 리스너는 server API가 PostgreSQL에 저장하고 설정 스냅샷(ingest-config.yaml)으로만 바뀐다 (ingest-config.md §4.5) |
         *     | `X-Request-Id` | server가 받은 값을 그대로 전달한다 |
         *
         *     목록의 `status`는 생략하거나 `ok`다(ingest 자신의 목록이므로 수집 실패가 없다).
         *     `collected_at`은 응답을 만든 시각이다. 행의 `instances[]`는 생략한다(이 프로세스 하나의 상태가 행 자체다).
         *
         */
        get: operations["listIngestListeners"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/listeners/{listenerId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        /** ingest 리스너 하나 (조회만) */
        get: operations["getIngestListener"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/metrics": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 프로세스 자신의 지표 (프로세스가 직접 노출)
         * @description **clips-server가 아니라 데이터 경로의 각 프로세스**(clips-ingest, journal,
         *     store-clickhouse, store-lucene, realtime, forwarder)가 자기 포트에서 노출한다.
         *     clips-server가 1초 주기로 pull 해서 링버퍼에 쌓는다.
         *
         *     | 항목 | 규칙 |
         *     |---|---|
         *     | 노출 범위 | **외부 노출 금지.** 루프백 바인드 (ADR-0008) |
         *     | 인증 | 걸지 않는다 — 조회만이고 카운터·상태뿐이다(로그 원문·비밀 값이 없다). 설치의 건강 확인과 측정 도구가 토큰 없이 본다. 같은 포트의 다른 `/internal/...`은 내부 토큰을 요구한다(common.yaml §5) |
         *     | 형식 | JSON. Prometheus 텍스트 형식은 v0에서 쓰지 않는다 (미결정 O3) |
         *     | 비용 | pull 한 번이 1초 주기로 들어온다. 값은 미리 계산해 두고 응답에서 계산하지 않는다 |
         *     | 모르는 값 | 0으로 채우지 않고 `null`로 둔다 |
         *
         *     구현은 각 흐름(C, D, E, F, G)이 자기 프로세스에서 한다.
         *
         *     **큰 표는 요청할 때만 담는다(S5, IC-R11).** 장비별 수신(최대 10,000행), 미등록 출발지(최대 65,536행),
         *     처음 보는 로그 종류 후보(최대 1,000행)는 1초마다 보내기엔 크다. 기본 응답에는 개수·상한·버린 수만 담고,
         *     표 자체는 `include`로 고른 것만 담는다. server 권고 주기: 기본 지표 1초, `include=devices` 5초,
         *     `include=unregistered,candidates` 10초. 표에 없는 항목은 "모른다"가 아니라 "이 응답에 담지 않았다"다.
         *
         *     **바뀐 장비만(S24, alerting.md §4.2.4 #3·§4.9 #3).** 로그 끊김 알람은 5초 안에 나야 하므로(AL-N5) server 상태 평가기는
         *     장비별 마지막 수신 시각을 **1초마다** 본다. 표 전체(최대 10,000행)를 1초마다 받지 않도록 `include=devices&devices_since=<커서>`를 주면
         *     ingest는 **그 커서 뒤로 `last_received_at`이 바뀐 장비만** `by_device[]`에 담고(`by_device_mode: changed`), 다음 커서를
         *     `by_device_cursor`로 준다. 행에 없는 장비는 "그 뒤로 받은 적 없다"는 뜻이다 — server는 앞서 받은 표에 바뀐 행을 덮어 써 표를 유지한다.
         *
         *     | 경우 | ingest 응답 |
         *     |---|---|
         *     | `devices_since` 없음 | 표 전체, `by_device_mode: full`, `by_device_cursor` 있음 |
         *     | 커서가 이 프로세스 것이고 아직 유효하다 | 바뀐 장비만, `by_device_mode: changed` |
         *     | 모르는 커서(ingest 재시작·다른 instance·너무 오래됨) | 표 전체, `by_device_mode: full` — server는 표를 통째로 바꾼다 |
         *
         *     커서는 **불투명**하다(ingest 안의 증가 번호 + 기동 식별자 — server가 해석하지 않는다). `last_received_at`은 초 단위로 내림해서 비교한다 —
         *     같은 초 안에 여러 번 받은 장비가 매번 "바뀐" 행이 되지 않게. 권고 주기: `devices_since`로 1초, 전체 표는 기동 때와 모르는 커서일 때만.
         *
         */
        get: operations["getProcessMetrics"];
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
        /**
         * 알람 처리·통지 지표
         * @description **알람 발동 → 첫 채널 넘김 지연**(AL-N5·AL-D25)의 server 몫을 잰다. 지표 이름은 README §3.7(`data.alerting.*`).
         *
         *     | 구간 | 정의 |
         *     |---|---|
         *     | 시작 | server가 발동을 **받은 순간**(realtime의 `POST /internal/alerting/firings`, 상태 평가기·주기 룰의 판정) |
         *     | 끝 | 그 통지가 **처음으로** 어느 채널에 넘어간 순간 — 화면 = WebSocket 송신, Webhook = 2xx, 메일 = SMTP `250`(AL-D25) |
         *
         *     수신 → 판정(realtime·Journal) 구간은 여기 없다 — 끝에서 끝(`recv_time` → 첫 채널)은 bench가 잰다(alerting.md §4.2.1 "재는 법", 작업 후보 #11).
         *     통지하지 않은 알람(묶기·억제·유지보수 창)은 세지 않는다. 누적값은 프로세스 시작부터다 — 재시작하면 0부터 다시 센다(`started_at`).
         *     분위수는 아래 히스토그램 칸으로 어림한 값이다(그 분위가 든 칸의 위 경계 — 칸 경계 밖으로는 정확하지 않다).
         *
         */
        AlertingMetrics: {
            /** @description 새로 연 알람 수(누적 — 묶기·억제로 기존 알람에 더한 것은 빼고, 다시 연 것은 넣는다). */
            alerts_opened_total?: components["schemas"]["Count"];
            /** @description 채널에 넘긴 시도 가운데 성공한 수(누적, 재시도 포함). */
            deliveries_total?: components["schemas"]["Count"];
            /** @description 실패한 시도 수(누적, 재시도 포함). 끝내 실패하면 `sys.notify_failure` 알람이 난다(AL-R14). */
            delivery_failures_total?: components["schemas"]["Count"];
            /** @description server가 받은 발동 수(누적, 묶음 안의 발동 하나하나). */
            firings_received_total?: components["schemas"]["Count"];
            /** @description 지연 히스토그램(누적). 칸은 `le_ms` 오름차순이고 **각 칸은 그 칸에 든 수**다(Prometheus처럼 누적합이 아니다). 마지막 칸은 `le_ms: null`(그 위 전부).
             *     경계는 구현이 정하되 5초 주변을 촘촘히 둔다(권고: 50·100·250·500·1000·2000·3000·5000·10000·30000).
             *      */
            first_handover_buckets?: components["schemas"]["LatencyBucket"][];
            /** @description 프로세스 시작 뒤 가장 긴 지연. */
            first_handover_max_ms?: components["schemas"]["Millis"];
            /** @description 히스토그램으로 어림한 p50. */
            first_handover_p50_ms?: components["schemas"]["Millis"];
            /** @description 히스토그램으로 어림한 p95. AL-N5 목표(5초) 가운데 server 몫(예산 §4.2.2 5·6단계 1.3초)과 견준다. */
            first_handover_p95_ms?: components["schemas"]["Millis"];
            /** @description 그 지연의 합(ms, 누적). 평균 = 합 ÷ 수. */
            first_handover_sum_ms?: components["schemas"]["Count"];
            /** @description 첫 채널 넘김을 잰 통지 수(누적) — 아래 히스토그램의 합과 같다. */
            first_handover_total?: components["schemas"]["Count"];
        };
        /** @description 바이트. 모르면 `null`. */
        Bytes: number | null;
        /** 후보 하나 (ingest 쪽 카운터) */
        CandidateCounter: {
            /** @description 후보 키에서 **결정적으로** 만든 ID다. ingest가 여럿이어도, 재기동해도 같은 키면 같은 ID다 — server가 합칠 때와
             *     격리 디렉터리 이름에 쓴다. 만드는 법: `SHA-256(UTF-8("<tenant_id>\n<device_id>\n<log_type_id>\n<module_value>"))`의
             *     앞 16바이트를 소문자 16진수 32자로. `module_value`가 없으면 빈 문자열이다.
             *      */
            candidate_id: string;
            /** Format: int64 */
            device_id: number;
            events_total: components["schemas"]["Count"];
            first_seen: components["schemas"]["Timestamp"];
            /** @description (H13) 본문 형식 추정. ingest가 **후보가 생길 때 첫 줄 하나로 한 번** 정한다 — 줄마다 감지하지 않는다(데이터 경로 규칙).
             *     규칙은 log-onboarding.yaml `MappingSuggestion.detected_format`과 같다. 생략하면 server는 `unknown`으로 본다.
             *      */
            format?: components["schemas"]["LogFormat"];
            /** @description (H13) `format`의 확신도. 생략하면 0. */
            format_confidence?: number;
            last_seen: components["schemas"]["Timestamp"];
            /** @description 마지막으로 받은 리스너. */
            listener_id?: string | null;
            /** @description 그 줄을 거절한 로그 유형(장비 → 장비 유형 기본 순으로 고른 것). (S33) 장비가 로그 유형 목록을 가지면 그 줄이 들어간 **형식 칸의 주인**
             *     로그 유형이다(ingest-config.md §4.12 R2) — 기본 제공 묶음 하나뿐인 장비는 지금과 같은 값이라 후보 ID가 바뀌지 않는다.
             *      */
            log_type_id: string;
            /** @description 모듈을 가르는 칸(파서 정의 `select`)에서 읽은 값. 원본에서 온 값이라 **적대적 입력**이다 — 256바이트에서 자르고
             *     화면은 글자로만 보인다. 칸을 읽지 못했으면 `null`.
             *      */
            module_value?: string | null;
            quarantined_bytes?: components["schemas"]["Bytes"];
            /** @description 이 후보의 격리 원본 중 지금 남아 있는 줄 수. */
            quarantined_lines?: components["schemas"]["Count"];
            /** @description (H13) 송신지 수. ingest는 후보 하나에 송신지를 **최대 1,024개까지만** 기억한다(상한에 닿으면 그 뒤 새 송신지는 세지 않는다).
             *     server는 ingest들의 값을 더한다 — 같은 IP가 두 ingest에 있으면 두 번 세므로 근사값이다.
             *      */
            sender_count?: components["schemas"]["Count"];
            /** @description (H13) 송신지와 건수, 많이 보낸 순으로 최대 16개. server는 ingest 여럿의 것을 IP로 더해 다시 고른다.
             *      */
            senders?: components["schemas"]["CandidateSender"][];
            /** @description (H13) 첫 줄의 헤더 패턴(log-onboarding.yaml `Candidate.signature`와 같은 규칙). 원본에서 온 값이라 **적대적 입력**이다.
             *      */
            signature?: string;
        };
        /** 후보의 송신지 하나 (H13) */
        CandidateSender: {
            events_total: components["schemas"]["Count"];
            ip: string;
        };
        /**
         * 처음 보는 로그 종류 후보 표 (S5)
         * @description 등록 장비가 보냈지만 그 장비의 로그 유형에서 맞는 모듈이 없었던(`unknown_module`) 줄의 묶음(IC-R9).
         *     후보 키는 **(장비, 로그 유형, 모듈 칸 값)**이다(ingest-config.md §4.4). 상한 1,000개. 넘으면 가장 오래 안 보인
         *     후보를 표에서 지우고 `evicted_total`로 센다(그 후보의 격리 원본은 기간·용량 규칙대로 남는다).
         *
         */
        CandidateTable: {
            evicted_total?: components["schemas"]["Count"];
            /** @description `include=candidates`일 때만 담는다. */
            items?: components["schemas"]["CandidateCounter"][];
            /** @description 표 상한. 기본 1,000. */
            limit: components["schemas"]["Count"];
            since?: components["schemas"]["Timestamp"] | null;
            tracked: components["schemas"]["Count"];
        };
        /**
         * 지표 수집 상태
         * @description | 값 | 뜻 | 그 프로세스의 지표 값 |
         *     |---|---|---|
         *     | `ok` | 방금 받았다 | 유효하다 |
         *     | `stale` | 받았지만 오래되었다 (`age_ms` 참고) | `null`이다 |
         *     | `unreachable` | 연결하지 못했다 | `null`이다 |
         *     | `error` | 응답이 왔지만 해석할 수 없었다 | `null`이다 |
         *     | `not_configured` | 그 프로세스를 쓰지 않는 구성이다 (예: lucene을 안 띄웠다) | `null`이다 |
         *
         *     **`null`과 0을 섞지 않는다.** 0은 "값이 0이다", `null`은 "값을 모른다"다.
         *
         * @enum {string}
         */
        CollectStatus: "ok" | "stale" | "unreachable" | "error" | "not_configured";
        /**
         * 설정 스냅샷 적용 상태
         * @description ingest 하나가 지금 어느 설정 리비전으로 돌고 있는지(IC-R15). 리비전 규칙은 ingest-config.yaml info.description "리비전".
         *
         */
        ConfigApplyState: {
            /** @description 그 리비전을 적용한 시각. */
            applied_at?: components["schemas"]["Timestamp"] | null;
            /**
             * Format: int64
             * @description 지금 활성인 스냅샷의 리비전. 스냅샷을 한 번도 적용하지 못했으면(씨앗만으로 기동) 콘텐츠 `schema_version`이다.
             */
            applied_revision: number;
            /**
             * Format: int64
             * @description 마지막으로 적용을 시도한 리비전. 실패했으면 `applied_revision`보다 크다.
             */
            last_attempted_revision?: number | null;
            /** @description 실패 이유 요약(사람이 읽는 한 줄). 상세 목록은 `POST /internal/config/applied`의 `problems[]`에 있다. */
            last_error?: string | null;
            /**
             * @description 마지막 시도 결과. 시도한 적 없으면 `null`.
             * @enum {string|null}
             */
            last_result?: "applied" | "failed" | null;
            /** @description 마지막 long-poll이 server에 닿았는가. 닿지 못해도 수신은 계속한다(IC-N7). */
            server_reachable?: components["schemas"]["Flag"];
            /**
             * @description 활성 설정이 어디서 왔나. `server` 최신 스냅샷 / `local` server에 닿지 못해 로컬에 남긴 마지막 스냅샷 /
             *     `seed` 스냅샷이 하나도 없어 설정 파일의 씨앗 리스너만 / `none` 아직 아무것도 적용하지 않았다(기동 중)
             *
             * @enum {string}
             */
            source: "server" | "local" | "seed" | "none";
        };
        /** 설정 리비전 요약 */
        ConfigRevisionSummary: {
            ingests: {
                applied?: components["schemas"]["ConfigApplyState"];
                instance?: string;
                process: components["schemas"]["ProcessName"];
                state: components["schemas"]["ConfigSyncState"];
            }[];
            /**
             * Format: int64
             * @description server(PostgreSQL)의 최신 설정 리비전. PostgreSQL을 읽을 수 없으면 `null`.
             */
            server_revision: number | null;
        };
        /**
         * ingest 하나의 설정 동기 상태
         * @description | 값 | 뜻 |
         *     |---|---|
         *     | `in_sync` | 적용 리비전 = server 리비전 |
         *     | `applying` | server 리비전이 더 크고 마지막 시도가 실패가 아니다(반영 중, 목표 5초 IC-N8) |
         *     | `failed` | 마지막 시도가 실패해 앞 리비전으로 돌고 있다(IC-N9). `applied.last_error`에 이유 |
         *     | `unknown` | 그 ingest의 보고·지표를 받지 못했다 |
         *
         * @enum {string}
         */
        ConfigSyncState: "in_sync" | "applying" | "failed" | "unknown";
        /**
         * 소비자 적체
         * @description F4 §3-1의 "적체" 묶음. **레코드 수와 시간 둘 다** 준다.
         */
        ConsumerLag: {
            committed_next_offset?: components["schemas"]["Count"];
            /** @description 소비자 이름 (`store`, `archive`, `realtime`, `forward-<대상>`). 규칙은 spec/journal/streams.md §2. */
            consumer: string;
            head_next_offset?: components["schemas"]["Count"];
            /** @description 원천 프로세스의 `instance`(S4). 같은 역할이 하나면 생략한다. */
            instance?: string;
            /** @description `head_next_offset - committed_next_offset`. */
            lag_records?: components["schemas"]["Count"];
            /** @description 마지막으로 커밋한 레코드의 `event_time`과 지금의 차이(초). */
            lag_seconds?: number | null;
            /** @description 이 행을 낸 프로세스(S4). 그 Journal을 가진 프로세스이지 소비자 자신이 아니다. `/internal/metrics`에서는 생략해도 된다. `PipelineSnapshot`에서는 server가 채운다. */
            process?: components["schemas"]["ProcessName"];
            /** @description 필수 소비자인가 (세그먼트 삭제 조건에 들어가는가). */
            required?: components["schemas"]["Flag"];
            status?: components["schemas"]["CollectStatus"];
            /** @enum {string} */
            stream: "received" | "event";
        };
        /** @description 누적 또는 현재 개수. 모르면 `null` (0이 아니다). */
        Count: number | null;
        /**
         * 데이터베이스 상태
         * @description server가 쓰는 DB의 연결 상태(S5, IC-R11 "DB 상태"). server가 직접 검사한다(가벼운 질의 한 번, 권고 10초 주기).
         *     복제·백업 상태는 범위 밖이다(단계 2).
         *
         */
        DatabaseStatus: {
            checked_at?: components["schemas"]["Timestamp"] | null;
            /** @description server 연결 풀에서 쓰고 있는 연결 수. */
            connections_in_use?: components["schemas"]["Count"];
            connections_max?: components["schemas"]["Count"];
            /** @description `ok`가 아닐 때의 이유(사람이 읽는 한 줄). 접속 문자열·비밀번호를 담지 않는다. */
            error?: string | null;
            /**
             * @description `postgresql` 설정 메타데이터(ADR-0010) / `clickhouse` 로그 저장소
             * @enum {string}
             */
            kind: "postgresql" | "clickhouse";
            /** @description 검사 질의의 왕복 시간. */
            latency_ms?: components["schemas"]["Millis"];
            /**
             * @description `ok` 응답했다 / `unreachable` 연결하지 못했다 / `error` 연결은 됐지만 검사 질의가 실패했다 /
             *     `not_configured` 이 구성에서 쓰지 않는다
             *
             * @enum {string}
             */
            status: "ok" | "unreachable" | "error" | "not_configured";
        };
        /**
         * 장비별 수신 (S5)
         * @description 등록 장비 하나의 수신. 화면의 "수신 중·끊김"은 server가 이 값과 ClickHouse 일 요약으로 판단한다
         *     (device-registry.yaml `GET /api/v1/devices/status`, IC-D8).
         *
         */
        DeviceCounter: {
            /** Format: int64 */
            device_id: number;
            eps?: components["schemas"]["Rate"];
            /** @description 이 프로세스가 기동한 뒤 이 장비로 식별한 누적 줄 수. */
            events_total?: components["schemas"]["Count"];
            /** @description 이 장비로 식별한 마지막 줄을 받은 시각(수신 시각). 기동 뒤 받은 적 없으면 `null`. */
            last_received_at?: components["schemas"]["Timestamp"] | null;
            /** @description (S33) 이 장비의 줄 중 파싱 실패(`FLAG_PARSE_FAILED`) 누적 수 — 장비 패널 "로그 확인"의 "읽지 못한 줄"(ingest-config.md IC-R28).
             *     **선택 항목** — S33 전의 ingest는 내놓지 않는다. 읽는 쪽은 없으면 "모름"으로 본다(0이 아니다).
             *      */
            parse_failed_total?: components["schemas"]["Count"];
            /** @description (S33) 이 장비의 줄 중 일부만 매핑한(`FLAG_PARSE_PARTIAL`) 누적 수. **선택 항목**. */
            parse_partial_total?: components["schemas"]["Count"];
        };
        /** 장비 종류별 수신 */
        DeviceTypeCounter: {
            /** @description 장비 종류 코드. 값 사전은 A 흐름(schema/)이 소유한다. */
            device_type: number;
            eps?: components["schemas"]["Rate"];
            events_total?: components["schemas"]["Count"];
            /** @description 사람이 읽는 이름. 코드값 사전에서 온다. 없으면 `null`. */
            label?: string | null;
        };
        /** @description 참·거짓. 모르면 `null`. */
        Flag: boolean | null;
        /**
         * 로그 전송 지표 (forwarder)
         * @description forwarder 하나의 전송 규칙별 지표. 지표 이름은 README §3.6(`data.forwarding.*`, 라벨 `rule_id`). 규칙 이름·대상 주소는 담지 않는다 —
         *     server가 규칙 표에서 붙인다(지표에 설정을 두 번 싣지 않는다).
         *
         */
        ForwarderMetrics: {
            /**
             * Format: int64
             * @description 지금 적용한 전송 설정 리비전(forwarding.yaml `ForwardingSnapshot.revision`). 아직 없으면 `null`.
             */
            applied_revision: number | null;
            rules: components["schemas"]["ForwardRuleMetrics"][];
        };
        /** 전송 규칙 하나의 지표 */
        ForwardRuleMetrics: {
            bytes_per_sec?: components["schemas"]["Rate"];
            /** @description 지금 끊긴 상태라면 끊긴 시각(기본 알람 "전송 대상 끊김 60초" — FW-D11의 입력). 연결돼 있으면 `null`. UDP는 늘 `null`. */
            disconnected_since?: components["schemas"]["Timestamp"] | null;
            /** @description 수신 → 송신 지연 p95(FW-N6, 목표 5초). */
            e2e_latency_p95_ms?: components["schemas"]["Millis"];
            eps?: components["schemas"]["Rate"];
            /** @description 범위 밖이라 보내지 않은 수(`FLAG_SKIP_FORWARD` 포함 — FW-R16). */
            filtered_records_total?: components["schemas"]["Count"];
            /** @description 잃은 구간, 최근 20개(최근 순). */
            gaps?: components["schemas"]["JournalGap"][];
            /** @description 잃은 구간 수(누적). 기본 알람 "전송 구간 유실"(FW-D11)의 입력이다. */
            gaps_total?: components["schemas"]["Count"];
            /** @description 보류 한도 사용률(시간·크기 중 큰 쪽, 0~1 — FW-D1). 1이면 한도에 닿아 가장 오래된 보류분부터 지워진다(잃은 구간). 기본 알람 "전송 적체 경고"는 0.8 이상(FW-D11). */
            hold_ratio?: components["schemas"]["Ratio"];
            /** @description 적체(건). `consumers[]`의 `forward-<rule_id>` 행과 같은 정의(`data.journal.consumer.lag_*`). */
            lag_records?: components["schemas"]["Count"];
            lag_seconds?: number | null;
            /** @description 마지막 실패의 분류와 한 줄(forwarding.yaml `ForwardTestResult.category`와 같은 값 공간). 비밀 값·대상 응답을 담지 않는다. */
            last_error?: string | null;
            last_error_at?: components["schemas"]["Timestamp"] | null;
            /**
             * Format: int64
             * @description 전송 규칙 번호(forwarding.yaml `ForwardRuleId`). Journal 소비자 이름은 `forward-<rule_id>`다.
             */
            rule_id: number;
            /** @description LF 구분에서 원본 안의 CR·LF를 공백으로 바꾼 수(forwarding.md §4.8). */
            sanitized_records_total?: components["schemas"]["Count"];
            send_errors_total?: components["schemas"]["Count"];
            sent_bytes_total?: components["schemas"]["Count"];
            sent_records_total?: components["schemas"]["Count"];
            state: components["schemas"]["ForwardRuleState"];
            /** @description `max_message_bytes`에서 잘라 보낸 수(FW-N8). */
            truncated_records_total?: components["schemas"]["Count"];
        };
        /**
         * 전송 규칙 상태
         * @description forwarding.md §4.12: `sending` 전송 중 / `catching_up` 따라잡는 중(적체를 상한 속도로 줄이는 중) / `reconnecting` 다시 연결 중(대상 끊김) /
         *     `paused` 꺼 둠(위치는 지킨다 — FW-R13) / `error` 설정 오류(그 규칙만 앞 판 유지 또는 멈춤). 값 추가는 같은 메이저 버전에서 허용한다.
         *
         * @enum {string}
         */
        ForwardRuleState: "sending" | "catching_up" | "reconnecting" | "paused" | "error";
        /** 보류 해제 횟수 (소비자·이유별) */
        HoldRelease: {
            consumer: string;
            /**
             * @description `hold_max_age`(시간 한도) / `hold_max_bytes`(크기 한도) / `forced`(강제 삭제) — streams.md §3.4.
             * @enum {string}
             */
            reason: "hold_max_age" | "hold_max_bytes" | "forced";
            total: components["schemas"]["Count"];
        };
        /**
         * 호스트 자원
         * @description 코어당 eps를 계산할 때 `cpu_cores`가 필요하다 (docs/architecture.md §13.2 언어 스파이크).
         */
        HostMetrics: {
            cpu_cores?: components["schemas"]["Count"];
            /** @description 호스트 전체 CPU 사용률(0~100 × 코어 수가 아니라 0~100 정규화). */
            cpu_percent?: number | null;
            load_avg_1m?: number | null;
            mem_available_bytes?: components["schemas"]["Bytes"];
            mem_total_bytes?: components["schemas"]["Bytes"];
        };
        /**
         * 수신
         * @description F4 §3-1의 "수신" 묶음.
         */
        IngestMetrics: {
            /** @description 장비별 수신(S5, IC-R10·R11). **`include=devices`일 때만 담는다**(`GET /internal/metrics`). 상위 N개가 아니라
             *     이 프로세스가 받은 등록 장비 전부다(상한 10,000 = 장비 수 상한). 미등록 송신(`device_id` 0)은 담지 않는다 — `unregistered`가 맡는다.
             *      */
            by_device?: components["schemas"]["DeviceCounter"][];
            /** @description (S24) 다음 요청의 `devices_since`에 줄 불투명 커서. `include=devices`일 때만 담는다. */
            by_device_cursor?: string;
            /**
             * @description (S24) `by_device[]`가 표 전체(`full`)인지, `devices_since` 커서 뒤로 `last_received_at`이 바뀐 장비만(`changed`)인지.
             *     `include=devices`일 때만 담는다.
             *
             * @enum {string}
             */
            by_device_mode?: "full" | "changed";
            /** @description 장비 종류별 분포 (상위 N개). **지표 이름을 장비별로 만들지 않고 라벨 차원으로 둔다** (ADR-0009).
             *      */
            by_device_type?: components["schemas"]["DeviceTypeCounter"][];
            /** @description 로그 종류(모듈)별 분포 (상위 N개). **모듈 목록은 적용한 설정 스냅샷을 따른다**(S5, IC-R11) — 실행 중 등록한
             *     로그 유형의 모듈도 적용한 다음 창부터 여기에 나온다(D3 남은 문제 4). 모듈별 파싱 실패·부분 파싱은 행의
             *     `parse_failed_total`·`parse_partial_total`이다.
             *      */
            by_module?: components["schemas"]["ModuleCounter"][];
            /** @description 처음 보는 로그 종류 후보 표(S5, IC-R9·IC-D5). */
            candidates?: components["schemas"]["CandidateTable"];
            /** @description (FX2) 장비가 보낸 발생 시각이 수신 시각에서 너무 벗어나(`data.ingest.event_time.max_past`보다 이전,
             *     `max_future`보다 이후) **수신 시각으로 바꿔 저장한** 누적 줄 수(spec/journal/README.md §2.2). 그 줄의 레코드는
             *     `FLAG_PARSE_PARTIAL`이 서고 원래 값은 `raw.<시각 칸>`에 있으며 `parse_partial_total`에도 센다(둘 다 줄마다 한 번).
             *     **선택 항목** — 이 규칙 전의 ingest는 내놓지 않는다. 읽는 쪽은 없으면 0으로 본다.
             *      */
            event_time_out_of_range_total?: components["schemas"]["Count"];
            /** @description 리스너별 수신 건수·바이트. 리스너 설정은 `Listener`와 같은 `id`를 쓴다. */
            listeners?: components["schemas"]["ListenerCounters"][];
            /** @description 파싱 실패 누적 건수 (`FLAG_PARSE_FAILED`). */
            parse_failed_total?: components["schemas"]["Count"];
            /** @description 일부만 매핑한 누적 건수 (`FLAG_PARSE_PARTIAL`). */
            parse_partial_total?: components["schemas"]["Count"];
            /** @description 처음 보는 로그 종류 원본의 격리 보관 사용량(S5, IC-R11, ingest-config.md §4.10). */
            quarantine?: components["schemas"]["QuarantineUsage"];
            /** @description **처음 보는 로그 종류**(등록 장비가 보냈지만 그 장비의 로그 유형에서 `unknown_module`로 거절된 줄)라서
             *     원본을 **격리 보관한** 누적 줄 수(S5에서 뜻을 고쳤다, ingest-config.md §4.10·IC-D1). 미등록 장비의 줄은
             *     격리하지 않고 저장하므로 여기에 세지 않는다(IC-R5). 격리 쓰기가 밀려 버린 줄은 `quarantine.dropped_total`이다.
             *      */
            quarantined_events_total?: components["schemas"]["Count"];
            /** @description 형식 묶음(ingest-config.md §4.3.1, S16)에서 어떤 정의의 줄 모양 조건에도 맞지 않고 기본 정의도 없어 거절한 누적 줄 수
             *     (거절 이유 `shape_unmatched`). 이 줄은 `parse_failed_total`에도 센다. 격리하지 않는다. **선택 항목** — 형식 묶음을 모르는
             *     ingest(S16 전)는 내놓지 않는다. 읽는 쪽은 없으면 0으로 본다.
             *      */
            shape_unmatched_total?: components["schemas"]["Count"];
            /** @description `by_device_type`·`by_module`에 담은 상위 개수. 분포가 잘렸는지 알기 위해 함께 준다. */
            top_n_limit?: components["schemas"]["Count"];
            /** @description 미등록 출발지 표(S5, IC-R5·IC-D5). ingest가 상한 있는 표로 세고 server가 ingest 여럿을 합친다. */
            unregistered?: components["schemas"]["UnregisteredTable"];
            /** @description 미등록 출발지 수 (출발지 IP 기준 서로 다른 개수). `unregistered.tracked`와 같다. */
            unregistered_devices?: components["schemas"]["Count"];
        };
        /**
         * IO와 디스크
         * @description F4 §3-1의 "IO" 묶음 + §13.2 디스크 분류.
         */
        IoMetrics: {
            /** @description 이벤트 하나가 디스크에 차지하는 바이트 (압축 후, 저장소 기준). §13.2 "이벤트당 바이트". */
            bytes_per_event?: number | null;
            /** @description 현재 속도로 하루를 돌릴 때의 예상 사용량. §13.2 "일 사용량". */
            daily_bytes_estimate?: components["schemas"]["Bytes"];
            /** @description 지금 속도로 저장소 볼륨이 찰 때까지 남은 날 수(S5) = `store_disk_free_bytes` ÷ `daily_bytes_estimate`.
             *     이 값이 `retention_days`보다 작으면 보관 기간을 다 채우기 전에 디스크가 찬다. 일 사용량을 모르면 `null`.
             *      */
            days_until_disk_full?: number | null;
            disk_total_bytes?: components["schemas"]["Bytes"];
            /** @description Journal이 쓰는 디스크(spill 위치) 사용량. */
            disk_used_bytes?: components["schemas"]["Bytes"];
            journal_fsync_p99_ms?: components["schemas"]["Millis"];
            journal_write_bytes_per_sec?: components["schemas"]["Rate"];
            journal_write_iops?: components["schemas"]["Rate"];
            /** @description 저장소에 남아 있는 가장 오래된 레코드의 발생 시각(S5). 지금 실제로 몇 일치가 남았는지 본다. */
            oldest_event_time?: components["schemas"]["Timestamp"] | null;
            /** @description 저장소에 설정된 보관 기간(일, S5 IC-R11 "남은 보관 기간"). 보관 정책이 없으면 `null`. */
            retention_days?: components["schemas"]["Count"];
            /** @description 보관 기간 삭제가 돌고 있으면 `true`. §13.2 "보관 삭제 영향". */
            retention_delete_active?: components["schemas"]["Flag"];
            retention_deleted_bytes_total?: components["schemas"]["Bytes"];
            /** @description **spill 발생 여부.** tmpfs 상한(70%)을 넘어 디스크로 옮기는 중이면 `true`
             *     (spec/journal/segment-format.md §2.1). 화면에 눈에 띄게 표시한다.
             *      */
            spill_active?: components["schemas"]["Flag"];
            spill_bytes_total?: components["schemas"]["Bytes"];
            /** @description 누적 spill 발생 횟수. */
            spill_events_total?: components["schemas"]["Count"];
            /** @description 저장소 볼륨의 남은 공간(S5). */
            store_disk_free_bytes?: components["schemas"]["Bytes"];
            /** @description 저장소가 쓰는 볼륨의 전체 크기(S5). */
            store_disk_total_bytes?: components["schemas"]["Bytes"];
            /** @description 저장소(ClickHouse 또는 Lucene 인덱스)가 쓰는 디스크 사용량. */
            store_disk_used_bytes?: components["schemas"]["Bytes"];
            /** @description 근실시간 저장소(Lucene)가 검색기를 마지막으로 **성공해서** 새로 고친 뒤 지난 초(S18). 새로 고침 주기(기본 1초)보다 계속
             *     크면 새로 넣은 문서가 검색에 보이지 않는다 — 검색 가능 지연 분위수보다 먼저 본다. 새로 고침이 없는 저장소(ClickHouse)는 `null`.
             *      */
            store_last_refresh_age_seconds?: number | null;
            /** @description 진행 중인 병합이 다루는 바이트. */
            store_merge_bytes?: components["schemas"]["Bytes"];
            /** @description 진행 중인 병합 수. §13.2 "병합 중 응답 변동"을 볼 때 쓴다. */
            store_merges_running?: components["schemas"]["Count"];
            /** @description 근실시간 저장소의 검색기 새로 고침이 실패한 누적 횟수(S18). 늘고 있으면 검색 결과가 멈춰 있을 수 있다. 해당 없으면 `null`. */
            store_refresh_failures_total?: components["schemas"]["Count"];
            /** @description 디스크 상한(`data.store.clickhouse.disk_max_used_ratio`)이 **보관 기간 안의** 날을 지운 횟수(일 파티션 수, 누적, 이 프로세스 기동 뒤 —
             *     FX11, system.yaml §7). 상한은 가장 오래된 날을 모든 원본 표에서 함께 지운다 — 그 날이 어느 표의 보관 기간(표 TTL) 안이고 그 표에
             *     행이 있었으면 센다. 보관 기간이 이미 지난 날(삭제가 병합을 기다리던 것)은 세지 않는다. 늘었으면 고객이 아는 보관 기간보다 데이터가
             *     일찍 사라졌다 — 디스크를 늘리거나 보관 기간을 줄인다. 디스크 상한을 쓰지 않는 저장소는 `null`이다.
             *     판정 `store.retention_early_delete`의 입력이다.
             *      */
            store_retention_early_deleted_days_total?: components["schemas"]["Count"];
            /** @description 롤업(Materialized View)이 오류를 내 **롤업에 반영되지 않은** 원본 INSERT 수(누적, 이 프로세스 기동 뒤 — H39 PA-4).
             *     원본 저장은 멈추지 않는다: 저장 소비자는 `materialized_views_ignore_errors=1`로 INSERT하고 원본은 그대로 들어간다.
             *     ClickHouse `system.query_views_log`에서 이 DB의 오류 행을 센다(1분마다). 늘었으면 그 시각 무렵의 롤업 숫자가 모자라다 —
             *     `clips-ctl rollup recompute`로 원본에서 다시 만든다. 기동 직후 첫 확인 전이거나 그 표를 읽을 수 없으면(롤업이 없는
             *     저장소 포함) `null`이다. 판정 `store.rollup_error`의 입력이다.
             *      */
            store_rollup_errors_total?: components["schemas"]["Count"];
            /** @description 마지막으로 오류를 낸 롤업 MV 이름(예 `mv_stats_1m_traffic`, 알람 상세용). 오류가 없었거나 모르면 `null`. */
            store_rollup_last_error_view?: string | null;
            store_write_bytes_per_sec?: components["schemas"]["Rate"];
            tmpfs_total_bytes?: components["schemas"]["Bytes"];
            tmpfs_used_bytes?: components["schemas"]["Bytes"];
            tmpfs_used_ratio?: components["schemas"]["Ratio"];
        };
        /**
         * 잃은 구간 (FW-D2, spec/journal/streams.md §3.5)
         * @description 소비자가 따라잡기 전에 지워진 구간. `forward-*`·`realtime`만 남은 가장 오래된 위치로 건너뛰며 받는다(streams.md §3.5 "잃은 구간 알림"을 그대로 옮긴다).
         *     건수는 offset 차이라 "못 보낸·평가 못 한 건수"로는 **상한**이다(범위 밖 레코드도 섞여 있다 — 화면은 "약 N건"). 같은 구간을 다시 받으면
         *     `(generation, from_offset)`으로 합친다(큰 `to_offset`).
         *
         */
        JournalGap: {
            detected_at: components["schemas"]["Timestamp"];
            /**
             * Format: int64
             * @description 잃은 첫 offset(포함).
             */
            from_offset: number;
            /** @description 잃은 구간의 시작 시각 — **장비 발생 시각(`event_time`) 기준 근사**(streams.md §3.5 `from_time_us`). 모르면 `null`. */
            from_time?: components["schemas"]["Timestamp"] | null;
            /** @description 세대 ID(spec/journal/segment-format.md §8.1) — 16바이트 무작위 값을 소문자 16진수 32자로 쓴다. 모르면 `null`. */
            generation?: string | null;
            /** Format: int64 */
            records: number;
            /**
             * Format: int64
             * @description 잃은 끝 offset(제외) — 건너뛰어 다시 읽기 시작한 곳.
             */
            to_offset: number;
            to_time?: components["schemas"]["Timestamp"] | null;
        };
        /** Journal 상태 */
        JournalMetrics: {
            streams?: components["schemas"]["JournalStream"][];
        };
        /** 스트림 하나의 상태 */
        JournalStream: {
            bytes_used?: components["schemas"]["Bytes"];
            /** @description 현존하는 가장 오래된 레코드 offset. */
            earliest_offset?: components["schemas"]["Count"];
            /** @description writer가 공개한 다음 레코드 offset (`head` 파일). */
            head_next_offset?: components["schemas"]["Count"];
            /** @description 마지막 보관 때 보류 소비자(`forward-*`) 때문에만 남은 바이트. 지표 `data.journal.hold.bytes`. */
            hold_bytes?: components["schemas"]["Bytes"];
            /** @description 보류 크기 한도(`hold_max_bytes`). 0이면 크기 한도를 모른다(시간 한도만 쓴다). 지표 `data.journal.hold.limit_bytes`. */
            hold_limit_bytes?: components["schemas"]["Bytes"];
            /** @description 보류 해제(보류 소비자가 아직 지나가지 않은 세그먼트를 지움)한 세그먼트 수(누적), 소비자·이유별. 지표 `data.journal.hold.released_total`. */
            hold_released?: components["schemas"]["HoldRelease"][];
            /** @description 원천 프로세스의 `instance`(S4). 같은 역할이 하나면 생략한다. */
            instance?: string;
            /** @description 이 행의 원천 프로세스(S4). `/internal/metrics`에서는 생략해도 된다. `PipelineSnapshot`에서는 server가 채운다. */
            process?: components["schemas"]["ProcessName"];
            /** @description 필수 소비자(`store` 등)가 지나가지 않은 채 강제 삭제한 **레코드 수**(누적, G2). **0이 아니면 저장되지 않은 로그를 잃었다**
             *     (spec/journal/streams.md §3.2). 지표 `data.journal.records.force_deleted_unconsumed_total`.
             *      */
            records_force_deleted_unconsumed_total?: components["schemas"]["Count"];
            /** @description 현존하는 세그먼트 수. */
            segments?: components["schemas"]["Count"];
            /** @description 지운 `.seg`+`.idx` 바이트(누적, G2). 지표 `data.journal.segments.deleted_bytes_total`. */
            segments_deleted_bytes_total?: components["schemas"]["Bytes"];
            /** @description 누적 삭제 세그먼트 수. 보관 삭제 영향을 볼 때 쓴다. */
            segments_deleted_total?: components["schemas"]["Count"];
            /** @description 그 가운데 강제 삭제로 지운 바이트(누적). 지표 `data.journal.segments.force_deleted_bytes_total`. */
            segments_force_deleted_bytes_total?: components["schemas"]["Bytes"];
            /** @description 강제 삭제(소비자를 기다리지 않고 지운) 누적 수. **0이 아니면 유실이 있었다는 뜻이다**
             *     (spec/journal/streams.md §3.2).
             *      */
            segments_force_deleted_total?: components["schemas"]["Count"];
            /**
             * @description 스트림 이름 (spec/journal/streams.md).
             * @enum {string}
             */
            stream: "received" | "event";
        };
        /** 지연 히스토그램 칸 */
        LatencyBucket: {
            /** Format: int64 */
            count: number;
            /** @description 칸의 위 경계(ms, 이하). 마지막 칸은 `null`(무한). */
            le_ms: number | null;
        };
        /**
         * 지연과 유실
         * @description F4 §3-1의 "지연" 묶음 + §13.2의 처리 지연·유실률.
         */
        LatencyMetrics: {
            /** @description 유실률. `생성(또는 수신 시도) - 저장` ÷ `생성`. 원천을 알 수 없으면 `null`이다.
             *     부하 생성(loggen) 중에는 `LoadgenState.generated_events`가 분모의 기준이 된다.
             *      */
            event_loss_ratio?: components["schemas"]["Ratio"];
            journal_append_p99_ms?: components["schemas"]["Millis"];
            parse_p99_ms?: components["schemas"]["Millis"];
            /** @description 수신 단계 지연 p99(S5, IC-R11): 소켓·HTTP 본문에서 줄을 읽은 시각부터 파싱 단계에 넘긴 시각까지.
             *     수신 큐가 밀리면 여기서 먼저 커진다.
             *      */
            recv_p99_ms?: components["schemas"]["Millis"];
            /** @description 수신 → 검색 가능까지 p50. §13.2 "수신 후 검색 가능해질 때까지 지연".
             *     검색기가 새로 고쳐지지 않는 동안에는 과거 표본만 남아 작은 값을 낼 수 있다 — 그래서 아직 검색에 보이지 않는 가장 오래된
             *     문서의 대기 시간보다 작게 내지 않는다(S18, p95도 같다). 함께 `io.store_last_refresh_age_seconds`를 본다.
             *      */
            recv_to_searchable_p50_ms?: components["schemas"]["Millis"];
            recv_to_searchable_p95_ms?: components["schemas"]["Millis"];
            store_insert_p99_ms?: components["schemas"]["Millis"];
        };
        /**
         * 리스너
         * @description 저장된 `ListenerSpec`에 서버가 아는 상태를 더한 것이다. `ListenerSpec`의 칸은 `allOf`로 평가되므로 닫힌 잎
         *     (`unevaluatedProperties: false`)에서도 응답에 담을 수 있다.
         *
         *     ingest가 여럿이면 실제 상태는 `instances[]`에 ingest마다 있고, 최상위 `status`·`error`·`counters`는 그것을 합친 값이다
         *     (하나라도 `error`면 `error`, 모두 `listening`이면 `listening`, 아직 적용 전이면 `pending`). ingest가 하나면 `instances[]`를
         *     생략해도 된다. 최상위 `process`·`instance`는 S4 호환용이다 — 리스너를 연 ingest가 하나일 때만 채운다.
         *
         */
        Listener: components["schemas"]["ListenerSpec"] & {
            counters?: components["schemas"]["ListenerCounters"];
            error?: string | null;
            id: string;
            /** @description 리스너를 가진 프로세스의 `instance`(S4). 요청 본문에 넣지 않는다. */
            instance?: string;
            /** @description ingest별 실제 상태(S5). 요청 본문에 넣지 않는다. */
            instances?: components["schemas"]["ListenerInstanceState"][];
            /** @description 리스너를 가진 프로세스(S4). 요청 본문에 넣지 않는다. */
            process?: components["schemas"]["ProcessName"];
            /**
             * Format: int64
             * @description 이 리스너를 마지막으로 바꾼 설정 리비전(S5). ingest 내부 목록에서는 생략한다.
             */
            revision?: number | null;
            since?: components["schemas"]["Timestamp"] | null;
            status: components["schemas"]["ListenerStatus"];
        };
        /** 리스너별 수신 수치 */
        ListenerCounters: {
            bytes_per_sec?: components["schemas"]["Rate"];
            /** @description TCP·TLS의 현재 연결 수. UDP는 `null`. */
            connections?: components["schemas"]["Count"];
            eps?: components["schemas"]["Rate"];
            id: string;
            /** @description 원천 프로세스의 `instance`(S4). 같은 역할이 하나면 생략한다. */
            instance?: string;
            port?: number | null;
            /** @description 이 행의 원천 프로세스(S4). `/internal/metrics`에서는 생략해도 된다. `PipelineSnapshot`에서는 server가 채운다. */
            process?: components["schemas"]["ProcessName"];
            protocol?: components["schemas"]["ListenerProtocol"];
            received_bytes_total?: components["schemas"]["Bytes"];
            received_events_total?: components["schemas"]["Count"];
            /** @description 커널 또는 소켓 버퍼에서 버려진 UDP 패킷 누적 수. UDP가 아닌 리스너는 `null`이다
             *     (해당 없음. 수집 실패와 구분은 `processes[].status`로 한다).
             *      */
            udp_dropped_total?: components["schemas"]["Count"];
        };
        /** ingest 하나에서의 리스너 상태 */
        ListenerInstanceState: {
            counters?: components["schemas"]["ListenerCounters"];
            error?: string | null;
            instance?: string;
            process: components["schemas"]["ProcessName"];
            since?: components["schemas"]["Timestamp"] | null;
            status: components["schemas"]["ListenerStatus"];
        };
        /** 리스너 목록 응답 */
        ListenerListResponse: {
            collected_at?: components["schemas"]["Timestamp"];
            listeners: components["schemas"]["Listener"][];
            /**
             * Format: int64
             * @description 이 목록을 읽은 설정 리비전(S5). ingest 내부 목록에서는 그 ingest가 적용한 리비전이다.
             */
            revision?: number | null;
            /** @description ingest 상태를 받아왔는지. `ok`가 아니면 행의 `status`·`counters`가 오래되었거나 `pending`이다.
             *     S5부터 목록 자체(행의 설정 칸)는 PostgreSQL에서 오므로 ingest에 닿지 못해도 비지 않는다.
             *      */
            status?: components["schemas"]["CollectStatus"];
        };
        /**
         * 수신 프로토콜
         * @description docs/architecture.md §4.1의 수신 방식.
         *     `udp`·`tcp`·`tls`는 Syslog, `http`는 OCSF JSON/NDJSON 수집 API다.
         *
         * @enum {string}
         */
        ListenerProtocol: "udp" | "tcp" | "tls" | "http";
        /**
         * 리스너 설정
         * @description 리스너를 만들거나 바꿀 때 보내는 값이다. 리스너는 **프로토콜·바인드·포트·TLS 프로필·수신 버퍼만** 가진다(S5, IC-R1).
         *     장비 유형·로그 포맷 버전을 갖지 않는다 — 한 리스너로 여러 장비 유형이 섞여 들어와도 되고, 파서는 장비가 고른다
         *     (device-registry.yaml, ingest-config.md §4.3).
         *
         *     S4까지 있던 `device_type`·`format_version`은 S5에서 뺐다. 옛 본문에 있어도 거절하지 않고 **무시한다**
         *     (info.description "S5 리스너 변경과 호환 방침").
         *
         *     `Listener`가 `allOf`로 더 쓰므로 **일부러 열어 둔다** — 가지 안에서 닫으면 형제 가지가 더한 속성(`id`, `status` 등)을
         *     거절해 만족 불가능한 스키마가 된다. 닫는 일은 잎 스키마가 맡는다(`unevaluatedProperties: false`).
         *
         */
        ListenerSpec: {
            /**
             * @description 바인드 주소. 생략하면 모든 인터페이스.
             * @default 0.0.0.0
             */
            bind?: string;
            /**
             * @description `false`면 저장은 하되 열지 않는다(중지).
             * @default true
             */
            enabled?: boolean;
            /** @description 사람이 붙이는 이름. 생략하면 서버가 만든다. */
            name?: string;
            port: number;
            protocol: components["schemas"]["ListenerProtocol"];
            /** @description UDP의 `SO_RCVBUF`. 생략하면 프로세스 기본값 (docs/architecture.md §4.1). */
            recv_buffer_bytes?: number | null;
            /** @description 이 리스너를 열 ingest의 `instance`(S5, 데이터 모델 `data.listener.instance`). `null`이거나 생략하면 **모든 ingest**가 연다.
             *     ingest가 하나인 어플라이언스는 생략한다.
             *      */
            target_instance?: string | null;
            /** @description `protocol`이 `tls`일 때 쓰는 인증서 프로필 이름. 인증서 자체는 ingest 설정에 둔다(비밀정보를 API로 보내지 않는다).
             *     화면에서 인증서를 관리하는 일은 단계 2다(IC-D9).
             *      */
            tls_profile?: string | null;
        };
        /**
         * 리스너 상태
         * @description | 값 | 뜻 |
         *     |---|---|
         *     | `pending` | 저장했지만 ingest가 아직 그 리비전을 적용하지 않았다(S5) |
         *     | `listening` | 받고 있다 |
         *     | `starting` | 여는 중이다 |
         *     | `stopped` | 멈췄다(`enabled: false` 포함) |
         *     | `error` | 열지 못했다. `error`에 이유가 있다 |
         *
         * @enum {string}
         */
        ListenerStatus: "pending" | "listening" | "starting" | "stopped" | "error";
        /** 부하 생성 명령 */
        LoadgenCommand: {
            /** @enum {string} */
            action: "start" | "update" | "stop";
            /** @description 이 시간이 지나면 스스로 멈춘다. 생략하면 `stop`까지 계속한다. */
            duration_seconds?: number | null;
            /** @description 생성할 모듈 구성. `start`에서 생략하면 직전 구성을 쓴다. */
            modules?: components["schemas"]["LoadgenModule"][];
            target?: components["schemas"]["LoadgenTarget"];
            /** @description 목표 EPS. `start`·`update`에 필요하다. 0이면 생성만 준비하고 보내지 않는다. */
            target_eps?: number;
        };
        /** 생성할 모듈과 비율 */
        LoadgenModule: {
            /** @description 장비 종류 코드. 같은 모듈을 여러 장비 종류로 만들 때 쓴다. */
            device_type?: number | null;
            /** @description 로그 종류 코드 (A 흐름의 PoC 대상 10개 모듈 중 하나). */
            module_id: number;
            /** @description 상대 비율. 전체 합으로 나눠서 쓴다(합이 1이 아니어도 된다). */
            weight: number;
        };
        /** 부하 생성 상태 */
        LoadgenState: {
            /** @description 실제로 보내고 있는 EPS. 목표에 못 미치면 생성기가 한계다. */
            actual_eps?: components["schemas"]["Rate"];
            duration_seconds?: number | null;
            elapsed_seconds?: number | null;
            error?: string | null;
            generated_bytes_total?: components["schemas"]["Bytes"];
            /** @description 이번 실행에서 보낸 누적 건수. 유실률 계산의 분모다. */
            generated_events_total?: components["schemas"]["Count"];
            modules?: components["schemas"]["LoadgenModule"][];
            send_errors_total?: components["schemas"]["Count"];
            started_at?: components["schemas"]["Timestamp"] | null;
            /**
             * @description | 값 | 뜻 |
             *     |---|---|
             *     | `stopped` | 멈춰 있다 |
             *     | `running` | 생성 중이다 |
             *     | `finishing` | `duration_seconds`가 끝나 마무리 중이다 |
             *     | `error` | 실패했다. `error`에 이유가 있다 |
             *     | `unavailable` | 생성기에 닿을 수 없다 |
             *
             * @enum {string}
             */
            state: "stopped" | "running" | "finishing" | "error" | "unavailable";
            target?: components["schemas"]["LoadgenTarget"] | null;
            target_eps?: components["schemas"]["Count"];
        };
        /** 부하를 보낼 대상 */
        LoadgenTarget: {
            host: string;
            port: number;
            protocol: components["schemas"]["ListenerProtocol"];
        };
        /**
         * @description 감지·선언한 로그 **본문** 형식. `kv`는 `key=value` 나열이다. `unknown`은 나눌 수 없었다는 뜻이다.
         *     본문 앞의 syslog 헤더(봉투)는 `LogEnvelope`로 따로 고른다 — 어떤 본문과도 조합된다(작업 A10).
         *
         *     | 값 | 본문 |
         *     |---|---|
         *     | `csv` | 구분자 1바이트로 가른 칸. 선택으로 RFC 4180 따옴표(`csv_quote`) |
         *     | `leef` | LEEF 1.0·2.0. 2.0의 속성 구분자는 헤더가 정한다(문자 1개 또는 `x09`·`0x09`) |
         *     | `cef` | `CEF:Version\|Vendor\|Product\|Version\|SignatureID\|Name\|Severity\|` + 확장 `key=value`(이스케이프 `\=`·`\\`·`\n`·`\r`) |
         *     | `kv` | `key=value` 나열. 값은 맨값 또는 따옴표(`kv_quote`) |
         *     | `json` | 한 줄에 객체 하나. 중첩은 점 경로, 배열은 `json_arrays` |
         *
         * @enum {string}
         */
        LogFormat: "cef" | "leef" | "json" | "csv" | "kv" | "unknown";
        /** @description 밀리초. 모르면 `null`. */
        Millis: number | null;
        /** 모듈별 수신 */
        ModuleCounter: {
            eps?: components["schemas"]["Rate"];
            events_total?: components["schemas"]["Count"];
            label?: string | null;
            /** @description 이 모듈이 속한 로그 유형 ID(log-onboarding.yaml `LogTypeId`). 모르면 `null`. */
            log_type_id?: string | null;
            /** @description 로그 종류 코드. `schema/log-schema.json`의 moduleId에 대응한다. */
            module_id: number;
            /**
             * @description `content` 콘텐츠 팩(빌드 내장) / `user` 실행 중 등록한 로그 유형(S5)
             * @enum {string|null}
             */
            origin?: "content" | "user" | null;
            /** @description 이 모듈로 고른 뒤 파싱에 실패한 누적 줄 수(`FLAG_PARSE_FAILED`, S5 IC-R11). */
            parse_failed_total?: components["schemas"]["Count"];
            /** @description 이 모듈에서 일부만 매핑한 누적 줄 수(`FLAG_PARSE_PARTIAL`, S5 IC-R11). */
            parse_partial_total?: components["schemas"]["Count"];
        };
        /**
         * 파이프라인 스냅샷
         * @description clips-server가 모든 프로세스의 `/internal/metrics`를 합친 결과.
         *     화면의 `수신 → 파싱 → Journal → 저장` 단계도가 이 하나로 그려진다.
         *
         */
        PipelineSnapshot: {
            /** @description (S28) 알람 처리·통지 지표. `ProcessMetrics.alerting`과 같은 모양이다. */
            alerting?: components["schemas"]["AlertingMetrics"];
            /** @description 이 스냅샷을 만든 시각. */
            collected_at: components["schemas"]["Timestamp"];
            /** @description 설정 리비전 요약(S5, IC-R15): server 리비전과 ingest마다 적용한 리비전. 같은 내용을
             *     `GET /api/v1/ingest/config/revision`(ingest-config.yaml)이 자세히 준다.
             *      */
            config?: components["schemas"]["ConfigRevisionSummary"];
            /** @description Journal 소비자별 적체. */
            consumers: components["schemas"]["ConsumerLag"][];
            /** @description server가 쓰는 DB의 상태(S5). 행은 `kind`마다 하나다. */
            databases?: components["schemas"]["DatabaseStatus"][];
            host?: components["schemas"]["HostMetrics"];
            ingest?: components["schemas"]["IngestMetrics"];
            io?: components["schemas"]["IoMetrics"];
            journal?: components["schemas"]["JournalMetrics"];
            latency?: components["schemas"]["LatencyMetrics"];
            /** @description **프로세스별 수집 상태.** 화면은 여기를 먼저 보고 "데이터 없음"을 판단한다.
             *      */
            processes: components["schemas"]["ProcessStatus"][];
            query?: components["schemas"]["QueryMetrics"];
            /** @description 프로세스별 자원. */
            resources: components["schemas"]["ProcessResources"][];
            /** @description 단계별 처리율. `recv` → `parse` → `journal_append` → `store_insert` 순서로 담는다. */
            stages: components["schemas"]["StageMetrics"][];
            /** @description 비율 값을 계산한 창 길이(초). 기본 1. */
            window_seconds: number;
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
         * 프로세스 하나가 내려주는 지표
         * @description `GET /internal/metrics`의 응답. 프로세스는 **자기가 아는 묶음만** 담는다.
         *     예를 들어 journal은 `journal`과 `resources`를, ingest는 `ingest`·`stages`·`resources`를 담는다.
         *     모르는 묶음은 **생략**한다(빈 객체로 두지 않는다).
         *
         */
        ProcessMetrics: {
            /** @description (S28) 알람 처리·통지 지표(alerting.md §4.2.1 "끝(t1)", AL-D25). 알람 저장소·통지 발송기를 가진 프로세스(v0는 server)만 담는다.
             *     `query`처럼 server는 HTTP로 다시 긁지 않고 같은 모양으로 `PipelineSnapshot.alerting`에 넣어도 된다.
             *      */
            alerting?: components["schemas"]["AlertingMetrics"];
            collected_at: components["schemas"]["Timestamp"];
            /** @description 설정 스냅샷 적용 상태(S5, IC-R15). 설정 스냅샷을 받는 프로세스(ingest)만 담는다. 같은 내용을
             *     `POST /internal/config/applied`(ingest-config.yaml)로도 보고한다 — 지표는 server가 놓친 보고를 메우는 용도다.
             *      */
            config?: components["schemas"]["ConfigApplyState"];
            consumers?: components["schemas"]["ConsumerLag"][];
            /** @description (S24) 로그 전송 규칙별 지표(forwarding.md §4.12). forwarder만 담는다. server는 이것을 모아 `GET /api/v1/forwarding/status`(forwarding.yaml)로 낸다.
             *     규칙의 Journal 소비자 적체는 `consumers[]`의 `forward-<ruleId>` 행에도 있다(같은 값).
             *      */
            forwarding?: components["schemas"]["ForwarderMetrics"];
            ingest?: components["schemas"]["IngestMetrics"];
            /** @description 같은 역할의 프로세스가 여럿일 때 구분하는 이름. 하나면 생략한다. */
            instance?: string;
            io?: components["schemas"]["IoMetrics"];
            journal?: components["schemas"]["JournalMetrics"];
            /** @description 마지막 시작에서 정상 처리 시작까지 걸린 시간(ms). Journal 복구·스냅샷 복원 포함. */
            last_recovery_ms?: components["schemas"]["Millis"];
            latency?: components["schemas"]["LatencyMetrics"];
            process: components["schemas"]["ProcessName"];
            /** @description 검색·통계 실행 지표(S4). 질의를 실행하는 프로세스(v0는 server)만 담는다. server는 자기 지표를
             *     HTTP로 다시 긁지 않고 같은 모양으로 `PipelineSnapshot.query`에 넣어도 된다. 그래도 자리를 여기에 두는
             *     이유: 질의 실행이 별도 프로세스로 나뉘어도 같은 모양으로 노출하게 한다.
             *      */
            query?: components["schemas"]["QueryMetrics"];
            /** @description (S29) 실시간 룰 평가 지표(R1 할 일 5). realtime만 담는다. 소비자 지연은 `consumers[]`의 `realtime` 행이다(여기에 두 번 싣지 않는다).
             *      */
            realtime?: components["schemas"]["RealtimeMetrics"];
            resources?: components["schemas"]["ProcessResources"];
            /** @description 이 프로세스가 쓰고 있는 콘텐츠(스키마) 버전. */
            schema_version?: components["schemas"]["Count"];
            stages?: components["schemas"]["StageMetrics"][];
            /** @description 프로세스 시작 시각. 재시작 복구 시간 측정에 쓴다. */
            started_at?: components["schemas"]["Timestamp"] | null;
            /** @description EPS·MB/s 같은 비율 값을 계산한 창 길이(초). */
            window_seconds: number;
        };
        /**
         * 프로세스 이름
         * @description 지표의 원천 프로세스. 배포물 이름이 아니라 **역할 이름**을 쓴다
         *     (`clips-` 접두어를 붙이지 않는다, ADR-0008).
         *     이름 추가는 같은 메이저 버전에서 허용한다.
         *
         * @example ingest
         * @example journal
         * @example store-clickhouse
         * @example store-lucene
         * @example server
         * @example realtime
         * @example forwarder
         */
        ProcessName: string;
        /**
         * 프로세스 자원
         * @description F4 §3-1의 "자원" 묶음.
         *     JVM 전용 값(`jvm_*`)은 `runtime`이 `jvm`일 때만 의미가 있다. 그 밖에는 `null`이며
         *     이는 **해당 없음**이고 수집 실패가 아니다.
         *
         */
        ProcessResources: {
            /** @description 이 프로세스의 CPU 사용률. 코어 하나를 다 쓰면 100. */
            cpu_percent?: number | null;
            go_gc_pause_p99_ms?: components["schemas"]["Millis"];
            /** @description Go 런타임 heap. JVM에서는 `null`. */
            go_heap_bytes?: components["schemas"]["Bytes"];
            instance?: string;
            /** @description GC 멈춤 p99 (docs/architecture.md §13.2 언어 스파이크). */
            jvm_gc_pause_p99_ms?: components["schemas"]["Millis"];
            jvm_gc_pause_total_ms?: components["schemas"]["Millis"];
            jvm_heap_max_bytes?: components["schemas"]["Bytes"];
            jvm_heap_used_bytes?: components["schemas"]["Bytes"];
            /** @description JVM 밖에서 잡은 메모리 (direct buffer, mmap). Go에서는 `null`. */
            off_heap_bytes?: components["schemas"]["Bytes"];
            open_fds?: components["schemas"]["Count"];
            process: components["schemas"]["ProcessName"];
            rss_bytes?: components["schemas"]["Bytes"];
            runtime?: components["schemas"]["Runtime"];
            threads?: components["schemas"]["Count"];
            virtual_bytes?: components["schemas"]["Bytes"];
        };
        /** 프로세스 수집 상태 */
        ProcessStatus: {
            /** @description 받은 지 지난 시간(ms). `stale` 판단 근거다. */
            age_ms?: components["schemas"]["Millis"];
            /** @description 그 프로세스에서 지표를 받은 시각. 못 받았으면 `null`. */
            collected_at?: components["schemas"]["Timestamp"] | null;
            instance?: string;
            /** @description 마지막 시작에서 정상 처리 시작까지 걸린 시간(ms). */
            last_recovery_ms?: components["schemas"]["Millis"];
            process: components["schemas"]["ProcessName"];
            runtime?: components["schemas"]["Runtime"];
            /** @description `status`가 `ok`가 아닐 때의 이유. 사람이 읽는 한 줄. */
            scrape_error?: string | null;
            started_at?: components["schemas"]["Timestamp"] | null;
            status: components["schemas"]["CollectStatus"];
            /** @description 프로세스 빌드 버전. */
            version?: string | null;
        };
        /**
         * 격리 보관 사용량 (S5)
         * @description 처음 보는 로그 종류 원본의 격리 보관(ingest-config.md §4.10). ingest 로컬 디스크의 격리 디렉터리 하나의 값이다.
         *     기간 7일, 용량 1 GiB(ingest 하나당)를 넘으면 오래된 파일부터 지운다.
         *
         */
        QuarantineUsage: {
            /** @description 용량 상한. 기본 1 GiB(`data.ingest.quarantine.max_bytes`). */
            bytes_limit?: components["schemas"]["Bytes"];
            bytes_used?: components["schemas"]["Bytes"];
            deleted_bytes_total?: components["schemas"]["Bytes"];
            /** @description 기간·용량 규칙으로 지운 누적 줄 수(재처리로 지운 것은 세지 않는다). IC-N13 "지운 건수". */
            deleted_lines_total?: components["schemas"]["Count"];
            /** @description 격리 쓰기가 밀려 **버린** 누적 줄 수(`quarantine_dropped`). 수신 경로를 막지 않으려고 버린다. */
            dropped_total?: components["schemas"]["Count"];
            files?: components["schemas"]["Count"];
            /** @description 지금 남아 있는 줄 수. */
            lines?: components["schemas"]["Count"];
            /** @description 남아 있는 가장 오래된 줄의 수신 시각. 비었으면 `null`. */
            oldest_received_at?: components["schemas"]["Timestamp"] | null;
            /** @description 재처리(IC-R18)로 다시 읽어 Journal에 쓴 누적 줄 수. */
            reprocessed_lines_total?: components["schemas"]["Count"];
            /** @description 보관 기간. 기본 7일 = 604800(`data.ingest.quarantine.retention`). */
            retention_seconds?: components["schemas"]["Count"];
            /** @description 격리에 쓴 누적 줄 수. `ingest.quarantined_events_total`과 같다. */
            written_lines_total?: components["schemas"]["Count"];
        };
        /** 엔진별 검색 실행 */
        QueryEngineMetrics: {
            available?: components["schemas"]["Flag"];
            /** @description 엔진 이름 (`clickhouse`, `lucene`). data-query.yaml의 `EngineName`과 같은 값 공간이다. */
            engine: string;
            qps?: components["schemas"]["Rate"];
            /** @description 이 엔진으로 실행하다 첫 바이트 뒤에 끊은 응답의 누적 수(S4). `QueryMetrics.stream_aborted_total`의 엔진별 몫이다. */
            stream_aborted_total?: components["schemas"]["Count"];
            took_p50_ms?: components["schemas"]["Millis"];
            took_p95_ms?: components["schemas"]["Millis"];
        };
        /**
         * 검색·통계 실행
         * @description 부하 상태에서 검색이 어떻게 되는지 보기 위한 서버 쪽 지표다.
         *     Q1~Q12의 분위수는 **이 API가 아니라** bench(I)가 `data-query.yaml`의
         *     `meta.took_ms`를 모아 낸다.
         *
         */
        QueryMetrics: {
            by_engine?: components["schemas"]["QueryEngineMetrics"][];
            /** @description 지금 실행 중인 질의 수. */
            in_flight?: components["schemas"]["Count"];
            qps?: components["schemas"]["Rate"];
            /** @description 상한·미지원으로 거절한 누적 수. */
            rejected_total?: components["schemas"]["Count"];
            /** @description **`200`과 첫 바이트를 보낸 뒤** 실패해 연결을 끊은 응답의 누적 수(S4, data-query.yaml `searchLogs`
             *     "스트리밍 중 오류"). 클라이언트가 먼저 끊은 경우(읽기 중단, 시간 초과)는 세지 않는다 — 서버 쪽
             *     실패만 센다. 첫 바이트 전 거절은 `rejected_total`에 센다. 두 값은 겹치지 않는다.
             *      */
            stream_aborted_total?: components["schemas"]["Count"];
            took_p50_ms?: components["schemas"]["Millis"];
            took_p95_ms?: components["schemas"]["Millis"];
        };
        /** @description 초당 값. 모르면 `null`. */
        Rate: number | null;
        /** @description 0~1 비율. 모르면 `null`. */
        Ratio: number | null;
        /**
         * 실시간 룰 평가 지표
         * @description realtime이 로그를 평가하는 시간과 발동 수. 지표 이름은 README §3.8(`data.realtime.*`). 누적값은 프로세스 시작부터다 — 재시작하면 0부터 다시 센다(`started_at`).
         *     `handover`는 realtime이 판정한 순간부터 server가 `POST /internal/alerting/firings`에 200으로 답한 순간까지다
         *     (`AlertingMetrics.first_handover_*`는 server가 받은 뒤 채널까지라 구간이 겹치지 않는다).
         *
         */
        RealtimeMetrics: {
            /** @description 묶음 하나를 평가하는 데 걸린 평균 시간(ms, 프로세스 시작부터). */
            batch_ms_avg?: components["schemas"]["Millis"];
            /** @description 가장 오래 걸린 묶음의 평가 시간(ms). */
            batch_ms_max?: components["schemas"]["Millis"];
            /** @description server가 거절해 보내지 못한 발동 묶음 수(누적, 영구 거절). */
            batches_rejected_total?: components["schemas"]["Count"];
            /** @description 평가한 묶음 수(누적). */
            batches_total?: components["schemas"]["Count"];
            /** @description 조건 해소(`clear_filter`) 발동 수(누적). */
            clears_total?: components["schemas"]["Count"];
            /** @description 새 발동 수(누적). */
            fires_total?: components["schemas"]["Count"];
            /** @description 마지막 넘김의 지연(ms). */
            handover_ms_last?: components["schemas"]["Millis"];
            /** @description 가장 긴 넘김 지연(ms). */
            handover_ms_max?: components["schemas"]["Millis"];
            /** @description server가 받은(200) 발동 수(누적). */
            handover_total?: components["schemas"]["Count"];
            /** @description 묶음 키 상한(메모리 예산)에 닿아 버린 키 수(누적). */
            keys_dropped_total?: components["schemas"]["Count"];
            /** @description 평가한 레코드 수(누적). */
            records_evaluated_total?: components["schemas"]["Count"];
            /** @description 깨져서 건너뛴 레코드 수(누적). */
            records_skipped_total?: components["schemas"]["Count"];
            /** @description 마지막으로 평가한 레코드의 수신 시각과 그때 벽시계의 차(ms). 모르면 생략한다. 5초 예산(AL-N5)에서 판정 앞 단계의 입력이다. */
            recv_lag_ms?: components["schemas"]["Millis"];
            /** @description 발동 전송 실패 수(누적). */
            send_failures_total?: components["schemas"]["Count"];
            /** @description 전송 대기 중 버린 갱신(UPDATE) 발동 수(누적, 큐가 차거나 server가 막힌 동안 — 새 발동·해소는 버리지 않는다). */
            updates_dropped_total?: components["schemas"]["Count"];
            /** @description 열린 알람에 더한 갱신 발동 수(누적). */
            updates_total?: components["schemas"]["Count"];
        };
        /**
         * 프로세스 런타임
         * @description JVM 전용 지표(heap, GC)가 의미 있는지 구분한다. 수집 실패와 다른 개념이다.
         * @enum {string}
         */
        Runtime: "go" | "jvm" | "other";
        /**
         * 단계별 처리율
         * @description F4 §3-1의 "처리율" 묶음. 화면의 `수신 → 파싱 → Journal → 저장` 단계도가 이 배열을 그린다.
         *     **어느 단계에서 막히는지**가 `queue_depth`와 `backpressure`로 드러나야 한다.
         *
         */
        StageMetrics: {
            /** @description 역압이 걸려 있으면 `true` (docs/architecture.md §4.1). */
            backpressure?: components["schemas"]["Flag"];
            /** @description 배치 단위로 처리하는 단계의 평균 배치 크기. 해당 없으면 `null`. */
            batch_size_avg?: number | null;
            bytes_per_sec?: components["schemas"]["Rate"];
            bytes_total?: components["schemas"]["Bytes"];
            /** @description 이 단계에서 버린 누적 건수. 유실률 계산에 쓴다. */
            dropped_total?: components["schemas"]["Count"];
            eps?: components["schemas"]["Rate"];
            errors_total?: components["schemas"]["Count"];
            events_total?: components["schemas"]["Count"];
            /** @description 원천 프로세스의 `instance`(S4). 같은 역할이 하나면 생략한다. */
            instance?: string;
            /** @description 이 단계 하나의 처리 지연 p99. */
            p99_ms?: components["schemas"]["Millis"];
            process?: components["schemas"]["ProcessName"];
            queue_capacity?: components["schemas"]["Count"];
            /** @description 이 단계 앞에 쌓인 항목 수. 큐가 없는 단계는 `null`. */
            queue_depth?: components["schemas"]["Count"];
            /**
             * @description | 값 | 단계 |
             *     |---|---|
             *     | `recv` | 소켓에서 읽기 |
             *     | `parse` | 파싱·정규화 |
             *     | `journal_append` | Journal 블록 append |
             *     | `store_insert` | 저장소 배치 insert |
             *
             *     **세는 단위(펼치기, spec/journal/expand.md §5).** `recv`·`parse`의 `events_total`·`eps`는 **받은 줄** 수이고,
             *     `journal_append`·`store_insert`는 **Journal 레코드** 수다. 카운터 로그는 줄 하나가 레코드 여러 개(최대 64)로 펼쳐지므로
             *     `journal_append`가 `parse`보다 클 수 있다 — 유실·증폭을 볼 때 두 단위를 섞어 나누지 않는다.
             *     펼치기가 없는 줄은 레코드 하나라 두 수가 같다.
             *
             * @enum {string}
             */
            stage: "recv" | "parse" | "journal_append" | "store_insert";
        };
        /** 일별 저장 사용량 (ST-K6) */
        StorageDailyUsage: {
            /** @description 끝난 날(오늘 제외)의 평균. 끝난 날이 없으면 `null`. */
            average_bytes: number | null;
            /** @description 창의 날마다 한 줄, 오래된 날부터. 데이터가 없는 날도 0으로 담는다(막대 자리를 비우지 않는다). */
            days: {
                /** @description 그 날 원본 일 파티션 크기 합(디스크 바이트). */
                bytes: number;
                /**
                 * Format: date
                 * @description UTC 날짜(`YYYY-MM-DD`).
                 */
                day: string;
                /** @description 그 날 원본 행 수. */
                rows: number;
            }[];
            /** @description 끝난 날 중 최대. 없으면 `null`. */
            max_bytes: number | null;
            /**
             * Format: date
             * @description 최대인 날. 없으면 `null`.
             */
            max_day: string | null;
            measured_at: components["schemas"]["Timestamp"];
            /** @description 롤업·상태 표(날로 나눌 수 없는 연 단위 파티션)의 지금 크기 합. */
            rollup_bytes: number;
        };
        /** 테스트 로그 시작 */
        TestLogsAccepted: {
            count: number;
            eps: number;
            /** @description 다 보내기까지 걸릴 예상 시간(`count` ÷ `eps`, 올림). */
            estimated_seconds: number;
            listener_id: string;
            started_at: components["schemas"]["Timestamp"];
        };
        /** 테스트 로그 요청 (S5, IC-R16) */
        TestLogsRequest: {
            /**
             * @description 보낼 줄 수. **1~1,000**, server가 강제한다.
             * @default 100
             */
            count?: number;
            /** @description 로그 모양을 고를 장비 유형 코드(device-registry.yaml `DeviceTypeCode`). 그 장비 유형의 기본 로그 유형 예시로 줄을 만든다.
             *     생략하면 syslog 봉투만 있는 짧은 줄이다. 모르는 코드면 `422 data.ops.test-logs-rejected`.
             *      */
            device_type_code?: number;
            /**
             * @description 초당 보낼 줄 수. **1~100**, server가 강제한다.
             * @default 10
             */
            eps?: number;
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        /** 미등록 출발지 하나 */
        UnregisteredSourceCounter: {
            events_total: components["schemas"]["Count"];
            first_seen: components["schemas"]["Timestamp"];
            /** @description 로그 헤더의 장비 ID. 미등록 출발지는 봉투만 읽으므로(IC-D3) 지금은 늘 `null`이다. 파서 정의에 "장비 ID 칸"
             *     형식(PN 문서)이 생긴 뒤 채울 자리다.
             *      */
            header_device_id?: string | null;
            /** @description 마지막으로 본 syslog 봉투의 HOSTNAME. 송신자가 정한 값이라 **적대적 입력**이다. 없으면 `null`. */
            hostname?: string | null;
            last_seen: components["schemas"]["Timestamp"];
            /** @description 마지막으로 받은 리스너. */
            listener_id?: string | null;
            /** @description 출발지 IP(IPv4 점 표기 또는 IPv6 RFC 5952 표기). HTTP 수집은 토큰이 없으면 거절하므로 여기에 오지 않는다. */
            source_ip: string;
        };
        /**
         * 미등록 출발지 표 (S5)
         * @description 등록된 어느 장비와도 맞지 않은 출발지(IC-R5). 줄은 `device_id = 0`으로 **저장**하고 여기서 센다.
         *     상한 65,536개(`tracked` 기준). 넘으면 가장 오래 안 보인 출발지를 지우고 `evicted_total`로 센다 —
         *     위조한 출발지 주소로 표를 불려 메모리를 쓰게 하는 공격을 막는다.
         *
         */
        UnregisteredTable: {
            evicted_total?: components["schemas"]["Count"];
            /** @description 표 상한. 기본 65,536. */
            limit: components["schemas"]["Count"];
            /** @description 표를 세기 시작한 시각(프로세스 기동). 그 전 수는 모른다. */
            since?: components["schemas"]["Timestamp"] | null;
            /** @description `include=unregistered`일 때만 담는다. 순서는 정하지 않는다(server가 합쳐 정렬한다). */
            sources?: components["schemas"]["UnregisteredSourceCounter"][];
            /** @description 지금 표에 있는 출발지 수. */
            tracked: components["schemas"]["Count"];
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
    listListeners: {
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
            /** @description 리스너 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ListenerListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createListener: {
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
                "application/json": components["schemas"]["ListenerSpec"];
            };
        };
        responses: {
            /** @description 저장했다 (ingest 반영은 비동기) */
            201: {
                headers: {
                    /** @description 만들어진 리스너의 경로 */
                    Location?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Listener"];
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
    getListener: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 리스너 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Listener"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    updateListener: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["ListenerSpec"];
            };
        };
        responses: {
            /** @description 저장했다 (ingest 반영은 비동기) */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Listener"];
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
    deleteListener: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지웠다 (또는 이미 없었다) */
            204: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content?: never;
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    sendListenerTestLogs: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["TestLogsRequest"];
            };
        };
        responses: {
            /** @description 보내기 시작했다 */
            202: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["TestLogsAccepted"];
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
    getLoadgenState: {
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
            /** @description 상태 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["LoadgenState"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    setLoadgenState: {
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
                "application/json": components["schemas"]["LoadgenCommand"];
            };
        };
        responses: {
            /** @description 적용 후 상태 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["LoadgenState"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getPipelineSnapshot: {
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
            /** @description 스냅샷 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["PipelineSnapshot"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    streamPipelineSnapshots: {
        parameters: {
            query?: never;
            header?: {
                /** @description 재연결 위치. 서버는 참고만 하고 최신 스냅샷부터 보낸다. */
                "Last-Event-ID"?: string;
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 스냅샷 스트림 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "text/event-stream": string;
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getStorageDailyUsage: {
        parameters: {
            query?: {
                /** @description 창 길이(일, 오늘 포함). 기본 30. */
                days?: number;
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
            /** @description 일별 사용량 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["StorageDailyUsage"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listIngestListeners: {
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
            /** @description 리스너 목록 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ListenerListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            500: components["responses"]["InternalError"];
        };
    };
    getIngestListener: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                listenerId: string;
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 리스너 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Listener"];
                };
            };
            401: components["responses"]["Unauthorized"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    getProcessMetrics: {
        parameters: {
            query?: {
                /** @description (S24) 앞 응답의 `ingest.by_device_cursor`. `include=devices`와 함께만 뜻이 있다 — 바뀐 장비만 담는다(위 "바뀐 장비만").
                 *     다른 프로세스는 무시한다.
                 *      */
                devices_since?: string;
                /** @description 함께 담을 큰 표(쉼표로 여럿). ingest만 뜻이 있고 다른 프로세스는 무시한다.
                 *     `devices` → `ingest.by_device[]`, `unregistered` → `ingest.unregistered.sources[]`,
                 *     `candidates` → `ingest.candidates.items[]`. 모르는 값은 무시한다.
                 *      */
                include?: ("devices" | "unregistered" | "candidates")[];
            };
            header?: never;
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 이 프로세스가 아는 지표 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ProcessMetrics"];
                };
            };
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
