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
        /** 수신 리스너 목록과 상태 */
        get: operations["listListeners"];
        put?: never;
        /**
         * 수신 리스너 추가
         * @description clips-ingest에 리스너를 추가한다. server가 ingest 내부 API `POST /internal/listeners`로 전달한다(S4).
         *     본문은 그대로 넘기고, ingest의 응답(`201`과 본문, 또는 problem의 `status`·`type`)을 그대로 돌려준다.
         *     server는 응답의 `Listener`에 `process`·`instance`를 채운다.
         *
         *     PoC 범위의 운영 보조다. 단계 2에서 수신 설정 화면과 합쳐지면 경로가 바뀔 수 있다.
         *     같은 `protocol`·`port` 조합이 이미 있으면 `urn:problem:data.ops.listener-port-in-use`로 거절한다.
         *
         *     **대상 ingest 고르기:** server가 수집하는 ingest가 하나면 그것이다. 둘 이상이면(언어 스파이크)
         *     `instance` 질의 인자로 고른다. 생략했는데 대상이 하나가 아니면 `400`이다.
         *
         *     | server 응답 | 경우 |
         *     |---|---|
         *     | `503 common.service-unavailable` | ingest에 닿을 수 없다, 또는 그 ingest가 관리 API를 열지 않았다(내부 경로가 `404`·`405`) |
         *     | ingest의 `400`·`409`·`413`·`422` | 그대로 전달한다 |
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
         * 리스너 하나의 상태
         * @description ingest가 둘 이상이고 같은 `listenerId`가 여러 ingest에 있으면 `instance`로 고른다. 생략했는데
         *     여럿이 걸리면 `400`이다.
         *
         *     `503`(S4): server가 아직 ingest에서 목록을 한 번도 받지 못했다(기동 직후 첫 수집 전), 또는 지금 받을 수 없다.
         *     이때 "없다"(`404`)로 답하지 않는다 — 있는 리스너를 없다고 말하게 된다. 목록 조회의 `503`과 같은 뜻이다.
         *
         */
        get: operations["getListener"];
        put?: never;
        post?: never;
        /**
         * 수신 리스너 중지
         * @description 리스너를 중지하고 목록에서 뺀다. 이미 수신해 Journal에 들어간 레코드는 그대로 남는다.
         *     **멱등이다.** 없는 리스너를 지우면 204를 돌려준다.
         *
         *     server가 ingest 내부 API `DELETE /internal/listeners/{listenerId}`로 전달한다(S4). 대상 ingest를
         *     고르는 규칙과 `503`의 뜻은 `POST /api/v1/ops/listeners`와 같다.
         *
         */
        delete: operations["deleteListener"];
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
         */
        get: operations["getLoadgenState"];
        /**
         * 부하 생성 시작·정지·EPS 변경
         * @description **PoC 전용.** 부하를 걸고 바로 옆 화면에서 결과를 보는 것이 PoC 콘솔의 핵심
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
    "/internal/listeners": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * ingest 프로세스가 연 리스너 목록 (ingest가 직접 노출, S4)
         * @description **ingest 프로세스**(D1·E1)가 `/internal/metrics`와 **같은 내부 포트**에서 연다. clips-server의
         *     `/api/v1/ops/listeners*`가 이 경로로 **그대로 위임**한다 — server는 본문을 바꾸지 않고 `process`·`instance`만
         *     채운다. 그래서 요청·응답 모양이 공개 API와 같다(`ListenerSpec`, `Listener`, `ListenerListResponse`).
         *
         *     | 항목 | 규칙 |
         *     |---|---|
         *     | 노출 범위 | `/internal/metrics`와 같다. **외부 노출 금지**, 루프백(v0) 또는 mTLS·Unix socket (ADR-0008) |
         *     | 인증 | 전송 계층에서 한다. 이 경로에는 인증 스킴을 걸지 않는다 |
         *     | 대상 | 설정 파일로 연 리스너와 이 API로 연 리스너 **모두** |
         *     | 지속성 | **v0는 API로 연 리스너를 저장하지 않는다.** 프로세스를 다시 띄우면 설정 파일의 리스너만 돌아온다. 설정 파일을 고치지 않는다 |
         *     | 동시성 | 추가·중지는 프로세스 안에서 한 번에 하나씩 처리한다(같은 포트를 두 요청이 동시에 열지 않게) |
         *     | `X-Request-Id` | server가 받은 값을 그대로 전달한다. ingest 로그가 server 요청과 이어지게 한다 |
         *
         *     목록의 `status`는 생략하거나 `ok`다(ingest 자신의 목록이므로 수집 실패가 없다).
         *     `collected_at`은 응답을 만든 시각이다.
         *
         */
        get: operations["listIngestListeners"];
        put?: never;
        /**
         * ingest에 리스너를 열어 추가한다 (S4)
         * @description **동기적으로 연다.** 소켓 바인드가 끝난 뒤에 `201`을 돌려주고, 그때 `status`는 `listening`이다.
         *     열지 못하면 추가하지 않는다(목록에 `error` 상태로 남기지 않는다) — 실패한 요청이 프로세스에 흔적을
         *     남기면 같은 요청을 다시 보낼 때 `409`가 된다.
         *
         *     | 경우 | 응답 |
         *     |---|---|
         *     | 본문이 `ListenerSpec`과 다르다 | `400 common.bad-request` |
         *     | 이 프로세스에 같은 `protocol`·`port` 리스너가 이미 있다, 또는 OS가 "주소 사용 중"을 돌려준다 | `409 data.ops.listener-port-in-use` |
         *     | 권한(특권 포트), 없는 바인드 주소, 이 구현이 지원하지 않는 프로토콜(예: TLS 미구현), 모르는 `tls_profile`, 리스너 수 상한 | `422 data.ingest.listener-rejected`. `detail`에 이유 |
         *     | `device_type`이 없다, 장비 종류 사전에 없는 이름이다, `device_type`·`format_version`에 맞는 파서를 하나로 고를 수 없다 | `422 data.ingest.listener-rejected`. `detail`에 이유 |
         *     | 본문 상한(64 KiB) 초과 | `413 common.payload-too-large` |
         *
         *     `id`는 ingest가 정한다. 이 프로세스 안에서 유일하며 권고 형식은 `<protocol>-<port>`(예: `udp-5514`)다.
         *     `name`을 생략하면 `id`와 같게 둔다. 프로세스당 리스너 수 상한은 설정값이고 기본 32다
         *     (`data.ingest.listeners.max`). 장비에서 오는 트래픽을 받는 소켓이므로 상한 없이 열지 않는다.
         *
         */
        post: operations["createIngestListener"];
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
        /** ingest 리스너 하나 (S4) */
        get: operations["getIngestListener"];
        put?: never;
        post?: never;
        /**
         * ingest 리스너를 닫고 목록에서 뺀다 (S4)
         * @description **멱등이다.** 없는 리스너를 지우면 `204`다. 설정 파일로 연 리스너도 닫을 수 있다(다시 띄우면 돌아온다).
         *     새 연결·데이터그램을 받지 않게 소켓을 닫고, 이미 읽은 줄을 Journal로 넘긴 뒤 `204`를 돌려준다.
         *     Journal에 들어간 레코드는 그대로 남는다.
         *
         */
        delete: operations["deleteIngestListener"];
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
         *     | 노출 범위 | **외부 노출 금지.** mTLS 또는 Unix socket (ADR-0008) |
         *     | 인증 | 전송 계층에서 한다. 이 엔드포인트에는 인증 스킴을 걸지 않는다 |
         *     | 형식 | JSON. Prometheus 텍스트 형식은 v0에서 쓰지 않는다 (미결정 O3) |
         *     | 비용 | pull 한 번이 1초 주기로 들어온다. 값은 미리 계산해 두고 응답에서 계산하지 않는다 |
         *     | 모르는 값 | 0으로 채우지 않고 `null`로 둔다 |
         *
         *     구현은 각 흐름(C, D, E, F, G)이 자기 프로세스에서 한다.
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
        /** @description 바이트. 모르면 `null`. */
        Bytes: number | null;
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
            /** @description 장비 종류별 분포 (상위 N개). **지표 이름을 장비별로 만들지 않고 라벨 차원으로 둔다** (ADR-0009).
             *      */
            by_device_type?: components["schemas"]["DeviceTypeCounter"][];
            /** @description 로그 종류(모듈)별 분포 (상위 N개). */
            by_module?: components["schemas"]["ModuleCounter"][];
            /** @description 리스너별 수신 건수·바이트. 리스너 설정은 `Listener`와 같은 `id`를 쓴다. */
            listeners?: components["schemas"]["ListenerCounters"][];
            /** @description 파싱 실패 누적 건수 (`FLAG_PARSE_FAILED`). */
            parse_failed_total?: components["schemas"]["Count"];
            /** @description 일부만 매핑한 누적 건수 (`FLAG_PARSE_PARTIAL`). */
            parse_partial_total?: components["schemas"]["Count"];
            /** @description 미등록 장비라서 격리 큐에 넣은 누적 건수 (docs/architecture.md §4.1). */
            quarantined_events_total?: components["schemas"]["Count"];
            /** @description `by_device_type`·`by_module`에 담은 상위 개수. 분포가 잘렸는지 알기 위해 함께 준다. */
            top_n_limit?: components["schemas"]["Count"];
            /** @description 미등록 장비 수 (출발지 IP 기준 서로 다른 개수). */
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
            disk_total_bytes?: components["schemas"]["Bytes"];
            /** @description Journal이 쓰는 디스크(spill 위치) 사용량. */
            disk_used_bytes?: components["schemas"]["Bytes"];
            journal_fsync_p99_ms?: components["schemas"]["Millis"];
            journal_write_bytes_per_sec?: components["schemas"]["Rate"];
            journal_write_iops?: components["schemas"]["Rate"];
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
            /** @description 저장소(ClickHouse 또는 Lucene 인덱스)가 쓰는 디스크 사용량. */
            store_disk_used_bytes?: components["schemas"]["Bytes"];
            /** @description 진행 중인 병합이 다루는 바이트. */
            store_merge_bytes?: components["schemas"]["Bytes"];
            /** @description 진행 중인 병합 수. §13.2 "병합 중 응답 변동"을 볼 때 쓴다. */
            store_merges_running?: components["schemas"]["Count"];
            store_write_bytes_per_sec?: components["schemas"]["Rate"];
            tmpfs_total_bytes?: components["schemas"]["Bytes"];
            tmpfs_used_bytes?: components["schemas"]["Bytes"];
            tmpfs_used_ratio?: components["schemas"]["Ratio"];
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
            /** @description 원천 프로세스의 `instance`(S4). 같은 역할이 하나면 생략한다. */
            instance?: string;
            /** @description 이 행의 원천 프로세스(S4). `/internal/metrics`에서는 생략해도 된다. `PipelineSnapshot`에서는 server가 채운다. */
            process?: components["schemas"]["ProcessName"];
            /** @description 현존하는 세그먼트 수. */
            segments?: components["schemas"]["Count"];
            /** @description 누적 삭제 세그먼트 수. 보관 삭제 영향을 볼 때 쓴다. */
            segments_deleted_total?: components["schemas"]["Count"];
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
            /** @description 수신 → 검색 가능까지 p50. §13.2 "수신 후 검색 가능해질 때까지 지연". */
            recv_to_searchable_p50_ms?: components["schemas"]["Millis"];
            recv_to_searchable_p95_ms?: components["schemas"]["Millis"];
            store_insert_p99_ms?: components["schemas"]["Millis"];
        };
        /**
         * 리스너
         * @description 요청으로 받는 `ListenerSpec`에 서버가 아는 상태를 더한 것이다. `ListenerSpec`의 칸(`device_type`·`format_version`
         *     포함)은 `allOf`로 평가되므로 닫힌 잎(`unevaluatedProperties: false`)에서도 응답에 담을 수 있다.
         *
         */
        Listener: components["schemas"]["ListenerSpec"] & {
            counters?: components["schemas"]["ListenerCounters"];
            error?: string | null;
            id: string;
            /** @description 리스너를 가진 프로세스의 `instance`(S4). ingest가 하나면 생략한다. 요청 본문에 넣지 않는다. */
            instance?: string;
            /** @description 리스너를 가진 프로세스(S4). server가 채운다. ingest 내부 API는 생략한다. 요청 본문에 넣지 않는다. */
            process?: components["schemas"]["ProcessName"];
            since?: components["schemas"]["Timestamp"] | null;
            /**
             * @description | 값 | 뜻 |
             *     |---|---|
             *     | `listening` | 받고 있다 |
             *     | `starting` | 여는 중이다 |
             *     | `stopped` | 멈췄다 |
             *     | `error` | 열지 못했다. `error`에 이유가 있다 |
             *
             * @enum {string}
             */
            status: "listening" | "starting" | "stopped" | "error";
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
        /** 리스너 목록 응답 */
        ListenerListResponse: {
            collected_at?: components["schemas"]["Timestamp"];
            listeners: components["schemas"]["Listener"][];
            /** @description ingest에서 목록을 받아왔는지. `ok`가 아니면 `listeners`가 비어 있거나 오래된 값이다. */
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
         * @description 리스너를 만들 때 보내는 값이다. `Listener`가 `allOf`로 더 쓰므로
         *     **일부러 열어 둔다** — 가지 안에서 닫으면 형제 가지가 더한 속성(`id`, `status` 등)을
         *     거절해 만족 불가능한 스키마가 된다. 닫는 일은 잎 스키마가 맡는다
         *     (`unevaluatedProperties: false`).
         *
         */
        ListenerSpec: {
            /**
             * @description 바인드 주소. 생략하면 모든 인터페이스.
             * @default 0.0.0.0
             */
            bind?: string;
            /**
             * @description 이 리스너로 들어오는 장비의 종류. 장비 종류 사전(`schema/dictionaries/device-type.json`)의
             *     `name`이다(예: `NGFW`). ingest는 이 값으로 파서를 고르고, 등록되지 않은 송신 주소의 레코드에
             *     이 종류를 적는다(docs/architecture.md §4.1 장비 식별 v0). 장비별 지식은 사전·파서 정의에만 두고
             *     엔진은 이 이름을 그대로 넘긴다(ADR-0009).
             *
             *     스키마에서는 선택이지만(S4 이전 본문과의 호환) **ingest가 리스너를 열려면 필요하다.**
             *     `POST /internal/listeners`에 이 칸이 없거나 사전에 없는 이름이면 `422 data.ingest.listener-rejected`다.
             *     ingest 응답의 `Listener`에는 항상 담는다.
             *
             * @example NGFW
             * @example DDOS
             * @example IPS
             */
            device_type?: string;
            /** @default true */
            enabled?: boolean;
            /** @description 로그 포맷 버전. 파서 정의의 `select.format_version`과 맞춘다(예: `3`). `null`이거나 생략하면
             *     `device_type`을 다루는 파서가 하나일 때 그것을 쓴다. 맞는 파서가 없거나 둘 이상이라 고를 수 없으면
             *     `422 data.ingest.listener-rejected`다.
             *      */
            format_version?: string | null;
            /** @description 사람이 붙이는 이름. 생략하면 서버가 만든다. */
            name?: string;
            port: number;
            protocol: components["schemas"]["ListenerProtocol"];
            /** @description UDP의 `SO_RCVBUF`. 생략하면 프로세스 기본값 (docs/architecture.md §4.1). */
            recv_buffer_bytes?: number | null;
            /** @description `protocol`이 `tls`일 때 쓰는 인증서 프로파일 이름. 인증서 자체는 설정에 둔다(비밀정보를 API로 보내지 않는다). */
            tls_profile?: string | null;
        };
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
        /** @description 밀리초. 모르면 `null`. */
        Millis: number | null;
        /** 모듈별 수신 */
        ModuleCounter: {
            eps?: components["schemas"]["Rate"];
            events_total?: components["schemas"]["Count"];
            label?: string | null;
            /** @description 로그 종류 코드. `schema/log-schema.json`의 moduleId에 대응한다. */
            module_id: number;
        };
        /**
         * 파이프라인 스냅샷
         * @description clips-server가 모든 프로세스의 `/internal/metrics`를 합친 결과.
         *     화면의 `수신 → 파싱 → Journal → 저장` 단계도가 이 하나로 그려진다.
         *
         */
        PipelineSnapshot: {
            /** @description 이 스냅샷을 만든 시각. */
            collected_at: components["schemas"]["Timestamp"];
            /** @description Journal 소비자별 적체. */
            consumers: components["schemas"]["ConsumerLag"][];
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
            collected_at: components["schemas"]["Timestamp"];
            consumers?: components["schemas"]["ConsumerLag"][];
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
             * @enum {string}
             */
            stage: "recv" | "parse" | "journal_append" | "store_insert";
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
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
        /** @description 리스너를 가진 ingest의 `instance`(S4, info.description "프로세스 구분과 지표 포트"). ingest가 하나면 생략한다.
         *     server가 수집하지 않는 이름이면 `400`이다.
         *      */
        ListenerInstance: string;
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
            query?: {
                /** @description 리스너를 가진 ingest의 `instance`(S4, info.description "프로세스 구분과 지표 포트"). ingest가 하나면 생략한다.
                 *     server가 수집하지 않는 이름이면 `400`이다.
                 *      */
                instance?: components["parameters"]["ListenerInstance"];
            };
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
            /** @description 추가했다 */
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
            query?: {
                /** @description 리스너를 가진 ingest의 `instance`(S4, info.description "프로세스 구분과 지표 포트"). ingest가 하나면 생략한다.
                 *     server가 수집하지 않는 이름이면 `400`이다.
                 *      */
                instance?: components["parameters"]["ListenerInstance"];
            };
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
    deleteListener: {
        parameters: {
            query?: {
                /** @description 리스너를 가진 ingest의 `instance`(S4, info.description "프로세스 구분과 지표 포트"). ingest가 하나면 생략한다.
                 *     server가 수집하지 않는 이름이면 `400`이다.
                 *      */
                instance?: components["parameters"]["ListenerInstance"];
            };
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
            /** @description 중지했다 (또는 이미 없었다) */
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
            500: components["responses"]["InternalError"];
        };
    };
    createIngestListener: {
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
            /** @description 열었다 */
            201: {
                headers: {
                    /** @description `/internal/listeners/{listenerId}` */
                    Location?: string;
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Listener"];
                };
            };
            400: components["responses"]["BadRequest"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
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
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    deleteIngestListener: {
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
            /** @description 닫았다 (또는 이미 없었다) */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            500: components["responses"]["InternalError"];
        };
    };
    getProcessMetrics: {
        parameters: {
            query?: never;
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
