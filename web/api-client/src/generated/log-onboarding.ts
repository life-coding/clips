/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/log-onboarding.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/ingest/candidates": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 미등록 로그 후보 목록
         * @description 처음 보는 로그 종류 후보와 **카운터**다(원본은 담지 않는다). 기본 정렬은 `last_seen` 내림차순이다.
         *     원본은 실시간이면 `GET /api/v1/ingest/unmatched/stream`, 지난 7일이면 `GET /api/v1/ingest/candidates/{candidateId}/quarantine`(S5)이다.
         *     `status`를 생략하면 `ignored`를 뺀 전부를 돌려준다.
         *
         */
        get: operations["listCandidates"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/candidates/{candidateId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        /** 미등록 후보 하나 */
        get: operations["getCandidate"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/candidates/{candidateId}/quarantine": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        /**
         * 후보의 격리 보관 원본 (보기, IC-R9)
         * @description 처음 보는 로그 종류로 격리 보관한 원본(최근 7일)을 **수신 시각 내림차순**으로 돌려준다(ingest-config.md §4.10).
         *     server가 모든 ingest의 `GET /internal/quarantine`(ingest-config.yaml)을 부르고 합친다. 닿지 못한 ingest가 있으면
         *     `200`에 `partial: true`다. 하나도 닿지 못하면 `503`.
         *
         *     | 규칙 | 내용 |
         *     |---|---|
         *     | 권한 | `ingest:quarantine:read` → `view`, 세 계정 종류 모두(AC-D1, S28). 원본에 개인정보가 있을 수 있다(docs/coding-rules.md §3.5) |
         *     | 감사 | **MVP에서는 남기지 않는다**(AC-D4 — 읽기 감사는 MVP 다음). 열 때는 누가, 어느 후보를, 몇 줄을 남기고 원본 내용은 넣지 않는다 |
         *     | 원본 | 적대적 입력. 화면은 글자로만 보인다. 8,192자에서 자른다 |
         *     | 내보내기 | 이 응답을 검색·전송·AI 보조에 쓰지 않는다. 샘플로 고른 것만 초안에 저장된다(기존 20건·64 KiB 규칙) |
         *
         *     없는 후보(카운터에도 없고 격리분도 없다)는 `404`다. 카운터에서 잊혔지만 격리분이 남은 후보는 `200`이다.
         *
         */
        get: operations["getCandidateQuarantine"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/candidates/{candidateId}/reprocess": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 후보의 격리분을 적용된 로그 유형으로 재처리 (IC-R18)
         * @description 후보에서 만든 로그 유형을 **적용한 뒤** 관리자가 고르면, server가 격리분을 가진 ingest마다
         *     `POST /internal/quarantine/reprocess`(ingest-config.yaml)를 보낸다. ingest는 격리 원본을 지금 활성 표로 다시 파싱해
         *     Journal에 쓰고(수신 시각 유지) 재처리한 파일을 지운다.
         *
         *     | 경우 | 응답 |
         *     |---|---|
         *     | 시작했다 | `202`와 `ReprocessState`(`running`). 진행은 `GET …/quarantine`의 `reprocess`로 본다 |
         *     | 후보가 `registered`가 아니다(로그 유형을 아직 적용하지 않았다) | `409 data.ingest.reprocess-not-ready` |
         *     | ingest가 그 활성화의 리비전을 아직 적용하지 않았다 | `202` — server가 적용을 기다렸다가 시킨다(`GET /api/v1/ingest/config/revision`) |
         *     | 이미 `running`이거나 `done`이다(후보당 한 번) | `409 data.ingest.reprocess-busy` / `409 data.ingest.reprocess-done` |
         *     | 격리분을 가진 ingest에 닿지 못한다 | `503` |
         *
         *     실행은 감사 이벤트로 남긴다.
         *
         */
        post: operations["reprocessCandidateQuarantine"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/candidates/{candidateId}/status": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        get?: never;
        /**
         * 후보를 무시하거나 되살린다
         * @description `ignored`로 두면 목록 기본값에서 빠지고 스트림에서도 그 후보의 원본을 보내지 않는다(카운터는 계속 센다).
         *     `drafting`·`registered`는 server가 정하는 상태라 여기서 받지 않는다(`400`).
         *
         */
        put: operations["setCandidateStatus"];
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/log-types": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 등록된 로그 유형 목록
         * @description 기본 콘텐츠(`origin: builtin`, 이미 아는 장비 모듈)와 이 화면에서 만든 것(`custom`)을 함께 돌려준다.
         *     `q`는 표시 이름·제품·로그 이름에 대한 부분 일치다(대소문자 무시).
         *
         */
        get: operations["listLogTypes"];
        put?: never;
        /**
         * 후보에서 새 로그 유형을 만든다 (초안 1로 시작)
         * @description 만든 로그 유형은 **초안만** 가진다. 적용하기 전까지 ingest는 이 유형을 모른다.
         *     `candidate_id`를 주면 그 후보의 상태가 `drafting`이 된다. `module_id`는 메타데이터 저장소 대장이 사용자 범위에서 발급한다(ADR-0011 §9-5, 경계는 미결정 7).
         *
         */
        post: operations["createLogType"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/log-types/{logTypeId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        /** 로그 유형 하나와 활성·초안 매핑 */
        get: operations["getLogType"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/log-types/{logTypeId}/activations": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        /** 적용 이력 (새 것부터) */
        get: operations["listActivations"];
        put?: never;
        /**
         * 버전을 적용한다 (초안 적용 또는 이전 버전으로 되돌리기)
         * @description `version`이 초안이면 **초안 적용**이다. 초안이 활성이 되고 앞의 활성은 `inactive`가 된다.
         *     `version`이 `inactive`면 **되돌리기**다. 그 버전을 다시 활성으로 한다(버전 번호는 그대로다).
         *
         *     적용은 비동기다. `202`와 함께 `status: pending`인 이력 행을 돌려준다. ingest가 새 매핑을 읽어 들이면
         *     `applied`, 컴파일·적재에 실패하면 `failed`와 `detail`이 된다(실패하면 앞의 활성 버전이 그대로 쓰인다).
         *     ingest는 새 매핑을 정수 표로 컴파일해 배치 경계에서 원자적으로 바꿔 끼운다(ADR-0011 §9-1·§9-3).
         *     컴파일이 실패하면 `failed`이고 이전 표를 유지한다. 이미 저장된 레코드는 다시 처리하지 않는다(§9-6).
         *
         *     | 거절 | 경우 |
         *     |---|---|
         *     | `409 common.conflict` | 같은 로그 유형에 `pending` 적용이 이미 있다, 또는 그 버전이 이미 활성이다 |
         *     | `409 data.ingest.selection-conflict` | (S33) 붙일 곳(`attach`)의 유효 목록, 또는 이미 붙은 곳의 유효 목록이 이 판의 고르기 키(`selection`)로 겹친다(ingest-config.md §4.12 R5). `errors[]`에 어긋난 곳. **적용도 하지 않는다** |
         *
         *     **붙이기(S33, IC-R25):** `attach`를 주면 적용·붙이기·설정 리비전 +1이 **한 트랜잭션**이다 — 새 판과 붙인 목록이 같은 스냅샷으로
         *     ingest에 간다(그래야 격리분 재처리가 새 유형으로 읽는다). 생략하면 붙이지 않는다(옛 동작, IC-Q41). 화면은 기본으로 `device_type`을 보낸다.
         *     되돌리기(`inactive` 판)에서는 `attach`를 받지 않는다(`400`) — 붙인 곳은 그대로다.
         *     | `422 data.ingest.mapping-invalid` | 매핑에 `error` 수준 문제가 있다. `errors[]`에 위치를 담는다 |
         *
         */
        post: operations["activateMappingVersion"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/log-types/{logTypeId}/draft": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        get?: never;
        /**
         * 초안을 만들거나 덮어쓴다
         * @description 초안이 없으면 만든다(`base_revision: null`). 있으면 `base_revision`이 지금 초안의 `revision`과 같아야 한다.
         *     다르면 다른 관리자가 먼저 고친 것이다 — `409 common.conflict`로 거절한다(나중 저장이 앞 저장을 몰래 덮지 않게).
         *
         *     `samples`도 함께 저장한다(20건, 합계 64 KiB). 이것이 미등록 로그에서 남는 유일한 원본이다.
         *
         *     **오류가 있는 매핑도 저장한다.** 초안은 작업 중인 상태이고, 검증 결과는 응답의 `issues`에 담는다.
         *     적용(`activations`)은 `error` 수준 문제가 하나라도 있으면 거절한다.
         *
         */
        put: operations["saveDraft"];
        post?: never;
        /**
         * 초안을 버린다
         * @description 멱등이다. 초안이 없어도 `204`다. 활성 버전은 그대로다.
         */
        delete: operations["discardDraft"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/log-types/{logTypeId}/versions": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        /** 매핑 버전 목록 (새 것부터) */
        get: operations["listMappingVersions"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/log-types/{logTypeId}/versions/{version}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
                version: components["parameters"]["MappingVersionNumber"];
            };
            cookie?: never;
        };
        /** 매핑 버전 하나 (비교·되돌리기용) */
        get: operations["getMappingVersion"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/mapping-preview": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 저장하지 않은 매핑을 샘플에 적용해 본다
         * @description 본문의 `samples`에 적용한다. 화면은 스트림에서 모은 최근 원본(브라우저 버퍼)과 초안에 저장한 샘플을 보낸다.
         *     server는 원본을 갖고 있지 않다(미등록 로그 비저장 규칙). 상태를 바꾸지 않고, 결과와 샘플을 남기지 않는다.
         *
         *     ingest와 **같은 컴파일러**(ADR-0011 §9-2)로 돌려야 미리보기와 실제가 어긋나지 않는다.
         *
         */
        post: operations["previewMapping"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/ocsf/classes": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 매핑 대상으로 고를 수 있는 OCSF class와 속성
         * @description 편집기의 "대상 OCSF 경로" 선택지다. 플랫폼이 지원하는 class만 담는다(전체 OCSF가 아니다).
         *     속성은 **기존 공통·카테고리 필드 중 `ocsf_path`가 있는 것**만 담는다(ADR-0011 §9-4: 사용자는 새 공통 필드를 만들 수 없다).
         *     `flat_name`은 그 필드의 저장 이름이다(평탄화 규칙 ADR-0011 §4). OCSF 버전은 고정값 1.10.0이다(§2).
         *
         *     **자체 확장 class도 담는다**(작업 J44, lead 결정 2026-12-25): `schema/ocsf/extension`의 확장 class(지금 장비 지표
         *     `device_metrics`, 내부 `class_uid` **5999**, Discovery 카테고리)는 장비 상태·통계 로그를 등록할 때 고른다. 확장 class의
         *     `class_uid`는 OCSF 레지스트리에 없는 내부 값이다(ADR-0011 §6·미결정 1) — forwarder는 이 class를 OCSF로 내보내지 않거나
         *     `unmapped`로 내보낸다. 속성 규칙은 코어 class와 같다(그 class를 쓰는 카테고리의 기존 필드만).
         *
         */
        get: operations["listOcsfClasses"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/sample-suggestion": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 붙여넣은 샘플 글을 줄·칸으로 나누고 매핑 제안
         * @description 새 형식 정의(작업 J44, MG IN-K4·IN-K5): 관리자가 장비 로그 몇 줄을 붙여넣으면 server가
         *
         *     1. 글을 **byte 단위로** 줄로 나눈다(`LF`, 줄 끝 `CR`은 뗀다, 첫 줄의 UTF-8 BOM은 뗀다, 빈 줄은 건너뛴다).
         *        줄마다 샘플(`LogSample`) 하나를 만든다 — `id`는 `paste-1`부터, `candidate_id`는 `null`, `received_at`은 요청을 받은 시각,
         *        `sender_ip`는 빈 문자열, `listener`는 요청의 `listener`다.
         *     2. 형식을 판별한다(`format`을 주면 그것을 쓴다): syslog 봉투(RFC 3164·5424) 뒤의 본문을 CEF·LEEF·JSON·`key=value`·CSV 순으로 본다.
         *        CSV는 구분자 후보(`,` 탭 `|` `;`) 중 **여러 줄에서 칸 수가 같은** 것을 고른다.
         *     3. CSV의 첫 줄이 **칸 이름 줄**로 보이면(`csv_header: auto` — 모든 칸이 이름 모양이고 둘째 줄부터와 모양이 다르다) 샘플에서 빼고
         *        그 이름을 제안 근거로 쓴다. 매핑의 `from`은 여전히 `col_N`이다(ingest는 칸 번호로 가른다).
         *     4. 앞 50줄로 `POST /api/v1/ingest/suggestion`과 **같은 엔진**으로 제안한다. 칸 이름 줄이 있으면 엔진은 그 이름을 칸의 이름 단서로 본다.
         *
         *     화면은 응답의 `suggestion.mapping`을 편집기의 시작값으로, `samples`를 미리보기(`mapping-preview`)와 초안 저장(`samples`, 20건·64 KiB)에 쓴다.
         *     붙여넣은 글은 적대적 입력이다 — 크기·줄 수·줄 길이·칸 수에 상한이 있다(위 "상한" 표). 글도 제안도 **저장하지 않는다.**
         *
         */
        post: operations["suggestFromPastedSample"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/suggestion": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 샘플에서 매핑 제안
         * @description 본문의 샘플(브라우저가 스트림에서 모은 원본)로 형식을 감지하고 필드를 나눈 뒤, OCSF class 후보와 필드별 OCSF 속성을 **확신도와 근거**와 함께 제안한다.
         *     응답의 `mapping`은 가장 그럴듯한 제안을 채운 매핑 문서다. 화면은 이것을 편집기의 시작값으로 쓴다.
         *
         *     제안 방식(`method`)은 규칙 기반(`rules`)이다. 칸별 제안은 **A7 제안 엔진 하나**(`schema/generator`의
         *     `dev.clipsplatform.schema.suggest`, 규칙은 `suggest-rules.json`)가 낸다 — `sample-suggestion`과 같은 엔진이다
         *     (log-onboarding-ops.md LO-R7·LO-D18). AI 보조를 쓸지는 결정 필요 D3(S9)이다.
         *     제안도, 받은 샘플도 **저장하지 않는다.** 같은 요청을 다시 보내도 상태가 바뀌지 않는다.
         *
         */
        post: operations["suggestMapping"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/ingest/unmatched/stream": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 미등록 로그 원본 스트림 (SSE)
         * @description 처음 보는 로그 종류의 원본을 `text/event-stream`으로 흘려보낸다. 이 스트림은 **실시간 보기**다 — 이 연결이 열려 있는 동안
         *     들어온 것만 온다. 지난 원본(최근 7일)은 격리 보관분(`GET /api/v1/ingest/candidates/{candidateId}/quarantine`)으로 본다(S5). 형식은 `/api/v1/ops/pipeline/stream`(ops-metrics.yaml)과 같은 규칙을 따른다.
         *
         *     ```
         *     event: unmatched
         *     id: 1764756000000
         *     data: {"sent_at":"2026-12-03T10:00:00Z","events":[...],"suppressed":0}
         *
         *     : keep-alive
         *     ```
         *
         *     | 항목 | 규칙 |
         *     |---|---|
         *     | `event` | `unmatched` 하나다. 종류가 늘어나면 이름을 추가한다(추가만) |
         *     | `data` | `UnmatchedBatch` JSON 한 줄. 1초마다 그 사이에 들어온 원본을 묶는다. 없으면 보내지 않는다 |
         *     | `id` | `sent_at`의 epoch 밀리초 |
         *     | keep-alive | 데이터가 없어도 15초마다 주석 줄(`:`)을 보낸다 |
         *     | 송출 상한 | 구독 하나에 초당 200건. 넘는 것은 보내지 않고 `suppressed`에 센다(카운터에는 들어간다) |
         *     | 재연결 | 클라이언트가 자동 재연결한다. **놓친 원본은 다시 오지 않는다**(`Last-Event-ID`는 무시한다) |
         *     | 무시한 후보 | `ignored` 후보의 원본은 보내지 않는다 |
         *
         *     원본은 **적대적 입력**이다. 화면은 글자로만 보여주고 HTML로 해석하지 않는다(docs/coding-rules.md §3.2).
         *     원본에 개인정보가 있을 수 있지만 원본 보기는 `view`다(AC-D1) — 세 계정 종류 모두 구독한다(S28).
         *
         */
        get: operations["streamUnmatched"];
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
        Activation: {
            applied_at: components["schemas"]["Timestamp"] | null;
            /** @description (S33) 이 적용에서 함께 붙인 곳. 붙이지 않았으면 생략. */
            attach?: components["schemas"]["LogTypeAttach"];
            comment: string | null;
            /** @description `failed`의 이유. 내부 구조·스택을 담지 않는다. */
            detail: string | null;
            id: string;
            /**
             * @description `activate` 초안 적용 / `rollback` 예전 버전으로 되돌리기
             * @enum {string}
             */
            kind: "activate" | "rollback";
            log_type_id: components["schemas"]["LogTypeId"];
            previous_version: number | null;
            requested_at: components["schemas"]["Timestamp"];
            requested_by: string;
            /** @enum {string} */
            status: "pending" | "applied" | "failed";
            version: number;
        };
        ActivationListResponse: {
            activations: components["schemas"]["Activation"][];
            log_type_id: components["schemas"]["LogTypeId"];
        };
        ActivationRequest: {
            /** @description (S33) 적용하면서 붙일 곳. 생략하면 붙이지 않는다. */
            attach?: components["schemas"]["LogTypeAttach"];
            comment?: string | null;
            version: number;
        };
        /** @description `activity_id`를 정하는 법. `const`면 `activity_id`, `field`면 `from` 값을 `values`로 바꾼다(없는 값은 99 Other).
         *     `type_uid`는 server가 `class_uid × 100 + activity_id`로 계산한다 — 매핑에 적지 않는다.
         *      */
        ActivitySpec: {
            activity_id?: number | null;
            from?: string | null;
            /** @enum {string} */
            mode: "const" | "field";
            values?: {
                [key: string]: number;
            } | null;
        };
        Candidate: {
            /**
             * Format: int64
             * @description 이 후보를 보낸 등록 장비(S5, 후보 키의 하나). `listener`는 그 장비가 마지막으로 보낸 리스너다.
             */
            device_id?: number;
            /**
             * Format: int64
             * @description 카운터를 시작한 뒤(`counters.since`) 이 후보로 들어온 건수.
             */
            event_count: number;
            first_seen: components["schemas"]["Timestamp"];
            format: components["schemas"]["LogFormat"];
            format_confidence: components["schemas"]["Confidence"];
            id: components["schemas"]["CandidateId"];
            last_seen: components["schemas"]["Timestamp"];
            listener: components["schemas"]["ListenerRef"];
            /** @description `drafting`·`registered`일 때 연결된 로그 유형. 아니면 `null`. */
            log_type_id: components["schemas"]["LogTypeId"] | null;
            /** @description 모듈을 가르는 칸에서 읽은 값(S5, 후보 키의 하나). **적대적 입력**. 읽지 못했으면 `null`. */
            module_value?: string | null;
            /** @description 이 후보의 격리 보관 요약(S5). 격리분을 가진 ingest에 닿지 못하면 생략한다. */
            quarantine?: components["schemas"]["QuarantineSummary"];
            /** @description 이 줄을 거절한(맞는 모듈이 없던) 로그 유형(S5, 후보 키의 하나). 새로 만드는 로그 유형(`log_type_id`)과 다르다.
             *     (S33) 장비가 목록을 가지면 그 줄이 들어간 형식 칸의 주인이다. 작업대는 이 값과 `module_value`로 `MappingDocument.selection`을
             *     미리 채운다(`format_of` = 이 값, `kind_value` = `module_value`, ingest-config.md §4.12 R6).
             *      */
            rejected_by_log_type_id?: components["schemas"]["LogTypeId"] | null;
            /** @description 이 후보의 격리분 재처리 상태(S5, IC-R18). */
            reprocess?: components["schemas"]["ReprocessState"];
            /** @description 송신지 수 전체. `senders`보다 클 수 있다. (H13) 근사값 — ops-metrics.yaml `CandidateCounter.sender_count`. */
            sender_count: number;
            /** @description 송신지 IP(최대 16개, 많이 보낸 순). (H13) ingest 후보 카운터의 `senders`를 IP로 더해 고른다. */
            senders: string[];
            /** @description (H13) ingest 후보 카운터(ops-metrics.yaml `CandidateCounter.signature`)에서 온다. 모르면 빈 문자열.
             *     묶음에 쓴 헤더 패턴(사람이 읽는 형태). CEF는 `CEF:0|<vendor>|<product>|<version>`, LEEF는 `LEEF:<ver>|<vendor>|<product>`,
             *     JSON·kv는 최상위 키 집합의 앞부분, CSV는 칸 수(`csv:23 cols`)다. 원본에서 온 값이라 적대적 입력이다.
             *      */
            signature: string;
            status: components["schemas"]["CandidateStatus"];
            /** @description 헤더 패턴에서 만든 표시 이름 제안. 없으면 `null`. */
            suggested_name: string | null;
        };
        /** @description 불투명한 후보 ID. 묶음 키가 같으면 같은 ID다. S5부터 묶음 키는 (장비, 로그 유형, 모듈 칸 값)이고 ID는 그 키에서 결정적으로
         *     만든 32자 16진수다(ops-metrics.yaml `CandidateCounter.candidate_id`). 클라이언트는 여전히 불투명하게 다룬다.
         *      */
        CandidateId: string;
        CandidateListResponse: {
            candidates: components["schemas"]["Candidate"][];
            counters: components["schemas"]["CounterStatus"];
            page: components["schemas"]["PageInfo"];
        };
        /**
         * @description `new` 새로 보임 / `ignored` 관리자가 무시함 / `drafting` 이 후보로 만든 로그 유형의 초안이 있다 /
         *     `registered` 그 로그 유형이 적용되어 이제 식별된다(새 원본이 더 쌓이지 않는다)
         *
         * @enum {string}
         */
        CandidateStatus: "new" | "ignored" | "drafting" | "registered";
        CandidateStatusUpdate: {
            /** @enum {string} */
            status: "new" | "ignored";
        };
        ClassSuggestion: {
            /** @description 상수로 정할 수 있으면 그 값, 필드에서 와야 하면 `null`. */
            activity_id: number | null;
            class_name: string;
            class_uid: number;
            confidence: components["schemas"]["Confidence"];
            level: components["schemas"]["ConfidenceLevel"];
            reasons: components["schemas"]["SuggestionReason"][];
        };
        /** @description 확신도 0~1. 화면은 숫자 대신 `ConfidenceLevel`을 주로 보여준다. 둘을 함께 주는 이유는 문턱값을
         *     화면에 적지 않기 위해서다(바꿀 때 server만 고친다).
         *      */
        Confidence: number;
        /**
         * @description 확신도 단계. v0 권장 문턱: high ≥ 0.8, medium ≥ 0.5, 나머지 low.
         * @enum {string}
         */
        ConfidenceLevel: "high" | "medium" | "low";
        /** @description 후보 카운터의 상태. S5부터 카운터는 **ingest가 상한 있는 표로 세고 server가 ingest 여럿을 합친다**(IC-D5,
         *     ops-metrics.yaml `IngestMetrics.candidates`). 메모리에만 있다.
         *      */
        CounterStatus: {
            /** @description server가 기억하는 후보 수 상한. */
            candidate_limit: number;
            /**
             * Format: int64
             * @description 상한 때문에 잊은 후보 수(누적).
             */
            candidates_evicted: number;
            /** @description 카운터를 시작한 시각(합친 ingest들 중 가장 늦게 기동한 시각). 그 전 건수는 모른다. */
            since: components["schemas"]["Timestamp"];
        };
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /**
         * Format: int64
         * @description 장비 번호. server가 발급하고 다시 쓰지 않는다. 레코드의 `device_id`(uint64, spec/journal/record.proto)와 같은 값이다.
         *     0은 "미등록"이라 쓰지 않는다. JSON 숫자의 정밀도(브라우저)를 위해 2^53 − 1을 넘지 않는다.
         *
         */
        DeviceId: number;
        /** @description 장비 유형 코드(레코드 `device_type` uint32). 내장 1~999, 사용자 정의 1000 이상. 0은 미지정이라 쓰지 않는다. */
        DeviceTypeCode: number;
        DraftSave: {
            /** @description 고치기 시작한 초안의 `revision`. 초안이 없을 때 새로 만들면 `null`. */
            base_revision: number | null;
            /** @description 새 초안이 어느 버전에서 시작했는지(보통 활성 버전). 기록용. */
            based_on_version?: number | null;
            comment?: string | null;
            mapping: components["schemas"]["MappingDocument"];
            /** @description 초안과 함께 저장하는 샘플(20건, 원본 합계 64 KiB). 미리보기·재검증에 쓴다. */
            samples: components["schemas"]["LogSample"][];
        };
        EventClass: {
            activity: components["schemas"]["ActivitySpec"];
            class_uid: number;
        };
        /**
         * @description 원본 필드의 처리. 앞의 셋은 ADR-0011 §5와 같은 뜻이다.
         *
         *     | 값 | 뜻 | 저장 | OCSF 전송 |
         *     |---|---|---|---|
         *     | `promote` | 승격: **기존** 공통·카테고리 필드로 | `target_path`의 필드(`flat_name`은 카탈로그 값) | `target_path` |
         *     | `path_only` | 경로만 매핑 | 장비 고유 필드 그대로(`flat_name` = 원래 이름 또는 `dev.<이름>`) | `target_path` |
         *     | `unmapped` | OCSF에 같은 뜻이 없다, 또는 뜻을 확인하지 못했다 | 장비 고유 필드 그대로 | `unmapped.<원래 이름>` |
         *     | `drop` | 저장하지 않는다(원본에는 남는다). ADR-0011에 없는 이 API의 추가 선택지다 | – | – |
         *
         * @enum {string}
         */
        FieldDisposition: "promote" | "path_only" | "unmapped" | "drop";
        FieldMapping: {
            /** @description `const`일 때 값. */
            const_value?: components["schemas"]["ScalarValue"];
            /** @description `dict`일 때 쓰는 기존 사전 이름(`schema/dictionaries`). */
            dict_table?: string | null;
            /** @description `dict`일 때 원본 값 → 결과 값. 기존 사전을 쓰려면 `dict_table`을 준다(둘 중 하나). */
            dict_values?: {
                [key: string]: components["schemas"]["ScalarValue"];
            } | null;
            disposition: components["schemas"]["FieldDisposition"];
            /** @description 저장 이름. `promote`면 카탈로그의 `flat_name`(바꿀 수 없다), `path_only`면 장비 고유 필드 이름(원래 이름 또는 `dev.<이름>`, ADR-0011 §4-4). */
            flat_name?: string | null;
            /** @description 원본 필드 이름. `const`는 빈 배열, `sum`은 둘 이상, 나머지는 하나. */
            from: string[];
            /**
             * @description `dict`에서 사전에 없는 값. `keep_raw`는 원래 값을 그대로, `empty`는 비운다.
             * @default keep_raw
             * @enum {string}
             */
            on_unknown?: "keep_raw" | "empty";
            /** @description `promote`면 `GET /api/v1/ingest/ocsf/classes`의 `attributes[].path` 중 하나. `path_only`면 고정 OCSF 버전에 있는 경로(server가 검사한다). */
            target_path?: string | null;
            /** @description `time`일 때 형식 이름(`schema/model/transforms.json`의 형식 목록. 예: `rfc3339`, `epoch_ms`). */
            time_format?: string | null;
            /** @description `time`일 때 원본 값에 오프셋이 없으면 쓸 시간대(IANA 이름). */
            timezone?: string | null;
            transform: components["schemas"]["TransformKind"];
        };
        FieldSuggestion: {
            confidence: components["schemas"]["Confidence"];
            /** @description 제안한 처리(`mapping.fields`의 그 줄과 같다). `promote` 기존 공통·카테고리 필드로, `path_only` 장비 칸으로 두고
             *     OCSF 경로만, `unmapped` 뜻을 확인하지 못했다. 생략하면 `target_path`가 있으면 `promote`, 없으면 `unmapped`로 본다(옛 응답).
             *      */
            disposition?: components["schemas"]["FieldDisposition"];
            flat_name: string | null;
            level: components["schemas"]["ConfidenceLevel"];
            reasons: components["schemas"]["SuggestionReason"][];
            source: string;
            /** @description 칸 이름 줄(CSV 머리)에서 읽은 이 칸의 이름. `source`가 `col_N`일 때 사람이 알아볼 이름이고 제안 근거로도 썼다. 없으면 `null`·생략.
             *      */
            source_label?: string | null;
            /** @description OCSF 속성 경로(`src_endpoint.ip`). 제안이 없으면 `null`이고 그 필드는 `unmapped`로 제안된다. */
            target_path: string | null;
            transform: components["schemas"]["TransformKind"];
        };
        /** @description 형식별 선택 사항. 해당 없는 형식에서는 무시한다. 구분자는 모두 **1바이트**다 — 엔진이 byte 단위로 가르기
         *     때문이다(AGENTS.md §5-6). `", "`처럼 보이는 쌍 구분자는 `,`로 두면 된다(키 앞뒤 공백은 무시한다).
         *      */
        FormatOptions: {
            csv_delimiter?: string;
            csv_has_header?: boolean;
            /**
             * @description `double`이면 RFC 4180 따옴표 칸(`"a,b"`, 안의 `""`는 `"`)을 받는다. 생략하면 `none`.
             * @enum {string}
             */
            csv_quote?: "none" | "double";
            /**
             * @description 이름 있는 필드(kv·CEF·LEEF·JSON·봉투)에 같은 이름이 둘 이상일 때. `last`(기본) 뒤의 값, `first` 앞의 값,
             *     `reject` 그 줄을 파싱 실패로 둔다(원본은 남는다). 매핑에 쓰는 필드에만 적용한다.
             *
             * @enum {string}
             */
            duplicate_key?: "last" | "first" | "reject";
            /** @description 생략하면 `auto`. */
            envelope?: components["schemas"]["LogEnvelope"];
            /**
             * @description `index`(기본)면 배열 원소를 번호 경로(`a.0`)로 펴고, `skip`이면 배열을 건너뛴다.
             * @enum {string}
             */
            json_arrays?: "index" | "skip";
            /** @description 객체·배열 중첩 상한. 넘으면 파싱 실패다. 생략하면 8. */
            json_max_depth?: number;
            /** @description 쌍 구분자. 생략하면 공백. */
            kv_pair_separator?: string;
            /** @description true(기본)면 `"…"`·`'…'` 값을 받고 안의 백슬래시 이스케이프(따옴표·백슬래시)를 푼다. */
            kv_quote?: boolean;
            /** @description 키와 값을 가르는 바이트. 생략하면 `=`. */
            kv_value_separator?: string;
        };
        IdentificationRule: {
            conditions: components["schemas"]["IdentifyCondition"][];
            /** @description 여러 로그 유형이 맞을 때 큰 값이 이긴다. 같으면 조건이 많은 쪽, 그래도 같으면 적용 시 `409`로 막는다(결정 필요 D9).
             *     **S33: 엔진은 `identification`을 쓰지 않는다**(server 변환기가 버린다 — ingest-config.md §5.2 #4). 줄마다 고르는 키는 `MappingDocument.selection`이고,
             *     겹침은 우선순위 없이 저장할 때 거절한다(IC-D30 — "결정 필요 D9"를 닫는다). 이 칸은 이관 기간 뒤 정리한다(IC-D33).
             *      */
            priority: number;
        };
        /** @description 식별 조건 하나. 모든 조건이 맞아야(AND) 이 로그 유형으로 본다. 정규식은 받지 않는다.
         *
         *     | kind | field | value |
         *     |---|---|---|
         *     | `listener` | – | `udp:514` 꼴 |
         *     | `sender_cidr` | – | `10.0.0.0/8` 꼴 |
         *     | `header_equals` | 형식 헤더 칸(CEF `device_vendor`·`device_product`·`device_version`·`signature_id`, LEEF `vendor`·`product`·`version`·`event_id`) | 같아야 할 값 |
         *     | `field_equals` | 원본 필드 이름 | 같아야 할 값 |
         *     | `field_exists` | 원본 필드 이름 | – |
         *     | `raw_prefix` | – | 원본이 이 글자로 시작한다 |
         *      */
        IdentifyCondition: {
            field?: string | null;
            /** @enum {string} */
            kind: "listener" | "sender_cidr" | "header_equals" | "field_equals" | "field_exists" | "raw_prefix";
            value?: string | null;
        };
        ListenerRef: {
            port: number;
            /** @enum {string} */
            protocol: "udp" | "tcp" | "tls" | "http";
        };
        /**
         * @description 본문 앞의 syslog 헤더(봉투). 봉투가 읽은 값은 `syslog.*` 이름의 원본 필드가 된다(`SourceField.name`).
         *
         *     | 값 | 뜻 |
         *     |---|---|
         *     | `auto` | 줄이 `<PRI>`로 시작하면 RFC 5424(`<PRI>숫자 SP`) 또는 RFC 3164로 읽고, 아니면 줄 전체가 본문이다 |
         *     | `none` | 줄 전체가 본문이다 |
         *     | `syslog_rfc3164` | BSD syslog 헤더가 **있어야** 한다. 없거나 깨지면 파싱 실패 |
         *     | `syslog_rfc5424` | RFC 5424 헤더가 **있어야** 한다. 없거나 깨지면 파싱 실패 |
         *
         * @enum {string}
         */
        LogEnvelope: "auto" | "none" | "syslog_rfc3164" | "syslog_rfc5424";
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
        /** @description 원본 한 건. 스트림이 보내는 모양이고, 제안·미리보기 요청과 초안 저장에도 같은 모양으로 쓴다.
         *      */
        LogSample: {
            candidate_id: components["schemas"]["CandidateId"] | null;
            /** @description 스트림이 붙인 ID. 같은 원본을 두 번 고르지 않게 쓴다. */
            id: string;
            listener: components["schemas"]["ListenerRef"];
            /** @description 원본(UTF-8로 바꾼 것). 8192자를 넘으면 자른다. */
            raw: string;
            raw_truncated: boolean;
            received_at: components["schemas"]["Timestamp"];
            sender_ip: string;
            /** @description 자르기 전 원본 크기. */
            size_bytes: number;
        };
        LogType: {
            active_version: number | null;
            /** @description (S33) 이 유형이 붙은 곳. 구현(H40) 전의 server는 내지 않는다. */
            attachments?: components["schemas"]["LogTypeAttachments"];
            class_name: string;
            class_uid: number;
            display_name: string;
            draft_version: number | null;
            format: components["schemas"]["LogFormat"];
            id: components["schemas"]["LogTypeId"];
            /** @description (S33) 이 유형의 로그 종류(모듈) 수. 사용자 유형은 1, 기본 제공 묶음은 그 안의 종류 수. */
            kinds?: number;
            /** @description 내부 키(ADR-0011 §8). 아직 발급하지 않았으면 `null`. 사용자 범위는 ADR-0011 §9-5(미결정 7). */
            module_id: number | null;
            origin: components["schemas"]["LogTypeOrigin"];
            source: components["schemas"]["SourceIdentity"];
            updated_at: components["schemas"]["Timestamp"];
        };
        /**
         * 적용할 때 붙일 곳 (S33, ingest-config.md §4.14)
         * @description | `scope` | 붙는 곳 | 필요한 칸 |
         *     |---|---|---|
         *     | `device_type` | 그 장비 유형 전체(같은 기종은 같은 로그를 보낸다 — IC-D25). 화면 기본 | `device_type_code` |
         *     | `device` | 그 장비에만(예외) | `device_id` |
         *     | `none` | 붙이지 않는다 | – |
         *
         *     필요한 칸이 없거나 남는 칸이 있으면 `400`. 없는 장비 유형·장비면 `422`. 이미 붙어 있으면 그대로(멱등).
         *
         */
        LogTypeAttach: {
            /** Format: int64 */
            device_id?: number;
            device_type_code?: components["schemas"]["DeviceTypeCode"];
            /** @enum {string} */
            scope: "device_type" | "device" | "none";
        };
        /** 로그 유형이 붙은 곳 (S33, Log types 화면의 "어디에 붙었나") */
        LogTypeAttachments: {
            /** @description 유효 목록에 이 유형이 든 장비 수(삭제되지 않은 것) — 장비 유형으로 붙은 것과 장비에만 붙은 것을 합친다. */
            device_count: number;
            /** @description 이 유형을 그 장비에만 붙인 장비. */
            device_ids: number[];
            /** @description 이 유형을 붙인 장비 유형(내장·사용자). 기본 제공 묶음은 콘텐츠가 정한 장비 유형이다. */
            device_type_codes: components["schemas"]["DeviceTypeCode"][];
        };
        LogTypeCreate: {
            candidate_id: components["schemas"]["CandidateId"] | null;
            comment?: string | null;
            display_name: string;
            mapping: components["schemas"]["MappingDocument"];
            /** @description 초안과 함께 저장하는 샘플(20건, 원본 합계 64 KiB). 미리보기·재검증에 쓴다. */
            samples: components["schemas"]["LogSample"][];
        };
        LogTypeDetail: {
            active: components["schemas"]["MappingVersion"] | null;
            draft: components["schemas"]["MappingVersion"] | null;
            log_type: components["schemas"]["LogType"];
        };
        /** @description 로그 유형 ID. 기본 콘텐츠는 모듈 이름(`Aips_Event`)을 그대로 쓴다. */
        LogTypeId: string;
        LogTypeListResponse: {
            log_types: components["schemas"]["LogType"][];
            page: components["schemas"]["PageInfo"];
        };
        /**
         * @description `builtin` 기본 콘텐츠(schema/로 빌드에 들어간 장비 모듈) / `custom` 이 화면에서 만든 것
         * @enum {string}
         */
        LogTypeOrigin: "builtin" | "custom";
        /** @description 로그 유형 하나의 매핑. 버전이 있는 콘텐츠로 저장된다. */
        MappingDocument: {
            event_class: components["schemas"]["EventClass"];
            fields: components["schemas"]["FieldMapping"][];
            format: components["schemas"]["LogFormat"];
            format_options?: components["schemas"]["FormatOptions"];
            identification: components["schemas"]["IdentificationRule"];
            /** @description 플랫폼 고정 OCSF 버전(ADR-0011 §2, 1.10.0)과 같아야 한다. 다르면 `error` 문제다. */
            ocsf_version: string;
            /** @description (S33) 줄마다 이 유형을 고르는 키(ingest-config.md §4.12). 생략하면 자기 형식 + 받는 쪽(지금 server가 만드는 모양)이다. */
            selection?: components["schemas"]["SelectionKey"];
            source: components["schemas"]["SourceIdentity"];
            /**
             * @description `fields`에 없는 원본 필드를 어떻게 할지. 기본은 `unmapped`.
             * @enum {string}
             */
            unlisted_fields: "unmapped" | "drop";
        };
        MappingIssue: {
            message: string;
            /** @description 매핑 문서 안의 위치(JSON Pointer, RFC 6901). 예 `/fields/3/target_path`. */
            pointer: string;
            /** @enum {string} */
            severity: "error" | "warning";
        };
        MappingSuggestion: {
            candidate_id: components["schemas"]["CandidateId"] | null;
            /** @description 확신도 높은 순. 첫 번째가 `mapping.event_class`에 들어간다. */
            class_candidates: components["schemas"]["ClassSuggestion"][];
            detected_format: components["schemas"]["LogFormat"];
            field_suggestions: components["schemas"]["FieldSuggestion"][];
            format_confidence: components["schemas"]["Confidence"];
            mapping: components["schemas"]["MappingDocument"];
            /**
             * @description 제안 방식. v0는 `rules`만. `ai_assisted`는 결정 필요 D3.
             * @enum {string}
             */
            method: "rules" | "ai_assisted";
            ocsf_version: string;
            /** @description 제안에 쓴 샘플. */
            sample_ids: string[];
            source_fields: components["schemas"]["SourceField"][];
        };
        MappingVersion: {
            based_on_version: number | null;
            comment: string | null;
            created_at: components["schemas"]["Timestamp"];
            /** @description 표시용 사용자 이름. 식별·권한 판단에 쓰지 않는다. */
            created_by: string;
            issues: components["schemas"]["MappingIssue"][];
            log_type_id: components["schemas"]["LogTypeId"];
            mapping: components["schemas"]["MappingDocument"];
            /** @description 초안을 저장할 때마다 1씩 오른다. 동시 수정 검사에 쓴다(`DraftSave.base_revision`). */
            revision: number;
            /** @description 초안과 함께 저장하는 샘플(20건, 원본 합계 64 KiB). 미리보기·재검증에 쓴다. */
            samples: components["schemas"]["LogSample"][];
            state: components["schemas"]["MappingVersionState"];
            version: number;
        };
        /**
         * @description `draft` 초안 / `active` 지금 쓰는 버전 / `inactive` 예전에 썼던 버전(되돌리기 대상)
         * @enum {string}
         */
        MappingVersionState: "draft" | "active" | "inactive";
        OcsfActivity: {
            id: number;
            name: string;
        };
        OcsfAttribute: {
            description?: string;
            /** @description 그 필드의 저장 이름(ADR-0011 §4). */
            flat_name: string;
            /** @description OCSF 속성 경로(`src_endpoint.ip`). */
            path: string;
            /**
             * @description OCSF의 요구 수준.
             * @enum {string}
             */
            requirement: "required" | "recommended" | "optional";
            /** @description 플랫폼 표준 타입(`schema/types.json`). 예 `ip`, `int32`, `timestamp`, `string`. */
            type: string;
        };
        OcsfCatalog: {
            classes: components["schemas"]["OcsfClass"][];
            ocsf_version: string;
        };
        OcsfClass: {
            activities: components["schemas"]["OcsfActivity"][];
            attributes: components["schemas"]["OcsfAttribute"][];
            category_name: string;
            category_uid: number;
            class_uid: number;
            name: string;
        };
        /** 페이지 정보 */
        PageInfo: {
            has_more: boolean;
            /** @description 다음 페이지 커서. 더 없으면 `null`이다. */
            next_cursor?: components["schemas"]["Cursor"] | null;
        };
        PastedSampleRequest: {
            /** @description 관리자가 class를 먼저 골랐으면 그 class 기준으로 필드를 제안한다. */
            class_uid?: number;
            /**
             * @description CSV 첫 줄을 칸 이름 줄로 볼지. `auto`(기본) 모양으로 판단 / `first_line` 첫 줄은 언제나 이름 줄 / `none` 첫 줄도 샘플이다.
             *
             * @default auto
             * @enum {string}
             */
            csv_header?: "auto" | "first_line" | "none";
            /** @description 형식을 정해 줄 때. `null`·생략이면 자동 판별한다. */
            format?: components["schemas"]["LogFormat"] | null;
            /** @description 이 로그가 들어올 리스너. 샘플의 `listener`와 제안하는 식별 조건(`listener`)에 쓴다. */
            listener: components["schemas"]["ListenerRef"];
            /** @description 관리자가 붙인 로그 이름(예 `방화벽 허용 로그`). 카테고리·class 추정의 단서로만 쓴다. */
            log_name?: string | null;
            /** @description 붙여넣은 글. 한 줄이 로그 한 건이다. server가 UTF-8 256 KiB를 넘으면 `413`으로 거절한다. */
            text: string;
        };
        PastedSuggestion: {
            /** @description 줄마다 하나인 샘플. 미리보기와 초안 저장에 그대로 보낸다. */
            samples: components["schemas"]["LogSample"][];
            split: components["schemas"]["PasteSplit"];
            suggestion: components["schemas"]["MappingSuggestion"];
        };
        /** @description 붙여넣은 글을 나눈 결과. 줄 수는 상한까지만 센다. */
        PasteSplit: {
            /** @description 칸 이름 줄에서 읽은 이름. 순서대로 `col_1`, `col_2` …에 대응한다. 이름 줄이 없으면 빈 배열. */
            column_names: string[];
            /** @description CSV면 고른 구분자(1바이트), 아니면 `null`. */
            csv_delimiter: string | null;
            /**
             * @description 첫 샘플에서 본 syslog 봉투. 봉투가 없으면 `none`.
             * @enum {string}
             */
            detected_envelope: "none" | "syslog_rfc3164" | "syslog_rfc5424";
            /** @description CSV 칸 이름 줄로 보고 샘플에서 뺀 첫 줄. 없으면 `null`. */
            header_line: string | null;
            /** @description 200줄 상한을 넘어 버린 줄. */
            lines_dropped: number;
            /** @description 비어 있거나 공백뿐이라 건너뛴 줄. */
            lines_empty: number;
            /** @description 글의 줄 수(빈 줄·칸 이름 줄 포함). */
            lines_total: number;
            /** @description 8192자를 넘어 자른 줄. */
            lines_truncated: number;
            /** @description 샘플이 된 줄 수(`samples`의 건수). */
            lines_used: number;
        };
        PreviewFieldStat: {
            applied: number;
            /** @description 원본 필드가 없거나 빈 값이라 적용하지 않은 건수. */
            empty: number;
            failed: number;
            /** @description `mapping.fields`의 위치. */
            index: number;
        };
        PreviewRequest: {
            mapping: components["schemas"]["MappingDocument"];
            /** @description 적용해 볼 원본. 브라우저의 스트림 버퍼와 초안의 샘플. */
            samples: components["schemas"]["LogSample"][];
        };
        PreviewResponse: {
            evaluated_at: components["schemas"]["Timestamp"];
            field_stats: components["schemas"]["PreviewFieldStat"][];
            /** @description 매핑 문서 자체의 검증 결과(저장 시와 같다). */
            issues: components["schemas"]["MappingIssue"][];
            rows: components["schemas"]["PreviewRow"][];
            summary: components["schemas"]["PreviewSummary"];
        };
        PreviewRow: {
            /** @description 이 줄의 문제. `failed`·`not_identified`이면 **이유가 한 건 이상** 있다 — `field`가 빈 문자열이면 줄 전체의 이유다
             *     (예: `csv 형식으로 나눌 수 없다`, `식별 조건 2(header_equals device_vendor = Example)에 맞지 않는다`).
             *     `partial`이면 실패한 변환마다 한 건이다(`field`는 원본 필드 이름).
             *      */
            errors: {
                field: string;
                reason: string;
            }[];
            /** @description 변환 전. 원본 필드 이름 → 값. */
            input: {
                [key: string]: string;
            };
            /** @description 변환 후. 평탄화 이름 → 값. 상수와 `type_uid`도 담는다. */
            output: {
                [key: string]: components["schemas"]["ScalarValue"];
            };
            sample_id: string;
            status: components["schemas"]["PreviewRowStatus"];
            /** @description `unmapped`로 간 원본 필드. */
            unmapped: {
                [key: string]: string;
            };
        };
        /**
         * @description `ok` 모든 매핑이 성공 / `partial` 일부 필드 변환 실패(원래 값은 보존, FLAG_PARSE_PARTIAL과 같은 뜻) /
         *     `failed` 형식으로 나눌 수 없음 / `not_identified` 식별 규칙에 맞지 않음(이 매핑을 적용하면 이 건은 여전히 미등록)
         *
         * @enum {string}
         */
        PreviewRowStatus: "ok" | "partial" | "failed" | "not_identified";
        PreviewSummary: {
            failed: number;
            /** @description 매핑률. 식별된 건들에서 나온 원본 필드 중 `promote`·`path_only`로 OCSF 경로를 얻은 비율. 식별된 건이 없으면 `null`.
             *      */
            mapped_field_ratio: number | null;
            not_identified: number;
            ok: number;
            partial: number;
            total: number;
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
        /** @description 후보 ID(ops-metrics.yaml `CandidateCounter.candidate_id`). 결정적 32자 16진수. */
        QuarantineCandidateId: string;
        /** 격리 원본 한 줄 */
        QuarantineEntry: {
            device_id: components["schemas"]["DeviceId"];
            instance?: string;
            /** @description (H13) `listener_id`의 프로토콜·포트. **server가 채운다**(지금 리스너 표에서 찾는다). 리스너가 지워졌거나 모르면 `null`.
             *     화면이 격리 줄을 샘플(log-onboarding.yaml `LogSample`)로 바꿀 때 쓴다: `sender_ip` = `source_ip`(없으면 빈 문자열),
             *     `listener` = 이 칸, `id`는 화면이 붙인다. ingest의 `GET /internal/quarantine`은 이 칸을 내지 않는다.
             *      */
            listener?: components["schemas"]["ListenerRef"] | null;
            listener_id?: string | null;
            /** @description 이 줄을 가진 ingest(server가 합칠 때 채운다). */
            process?: components["schemas"]["ProcessName"];
            /** @description 원본(UTF-8로 바꾼 것, 8,192자에서 자른다). **적대적 입력** — 화면은 글자로만 보인다. */
            raw: string;
            raw_truncated: boolean;
            /** @description ingest가 받은 시각(재처리해도 이 값이 `recv_time`이다). */
            received_at: components["schemas"]["Timestamp"];
            /** @description 자르기 전 원본 크기. */
            size_bytes: number;
            source_ip?: string | null;
        };
        /** 격리 원본 한 쪽 */
        QuarantinePage: {
            candidate_id: components["schemas"]["QuarantineCandidateId"];
            entries: components["schemas"]["QuarantineEntry"][];
            page: components["schemas"]["PageInfo"];
            /** @description server가 합친 응답에서, 닿지 못한 ingest가 있어 일부만 담았으면 `true`. ingest 응답에서는 생략한다. */
            partial?: boolean;
            reprocess: components["schemas"]["ReprocessState"];
            summary: components["schemas"]["QuarantineSummary"];
        };
        /** 후보 하나의 격리 요약 */
        QuarantineSummary: {
            /** Format: int64 */
            bytes: number;
            /**
             * Format: int64
             * @description 남아 있는 줄 수(ingest 합).
             */
            lines: number;
            newest_received_at?: components["schemas"]["Timestamp"] | null;
            oldest_received_at?: components["schemas"]["Timestamp"] | null;
            /** @description 보관 기간(기본 7일 = 604800). 이보다 오래된 줄은 지워졌다. */
            retention_seconds: number;
        };
        /**
         * 후보 하나의 재처리 상태
         * @description `none` 시작한 적 없다 / `running` 도는 중 / `done` 끝났다(후보당 한 번, IC-R18) / `failed` 중간에 멈췄다(`error`).
         *     `failed`면 다시 시킬 수 있다(남은 격리분부터). `done`이면 다시 시키지 못한다.
         *
         */
        ReprocessState: {
            error?: string | null;
            finished_at?: components["schemas"]["Timestamp"] | null;
            /**
             * Format: int64
             * @description Journal에 다시 쓴 줄 수.
             */
            lines_done?: number | null;
            /** Format: int64 */
            lines_total?: number | null;
            /**
             * Format: int64
             * @description 다시 읽어도 맞는 모듈이 없어 격리에 남긴 줄 수.
             */
            lines_unmatched?: number | null;
            /**
             * Format: int64
             * @description 재처리에 쓴 활성 리비전.
             */
            revision?: number | null;
            started_at?: components["schemas"]["Timestamp"] | null;
            /** @enum {string} */
            state: "none" | "running" | "done" | "failed";
        };
        /** @description 변환 결과 값 하나. `null`은 값이 없다는 뜻이다. */
        ScalarValue: string | number | boolean | null;
        /**
         * 고르기 키 (S33, ingest-config.md §4.12)
         * @description 장비의 로그 유형 목록 안에서 줄마다 이 유형을 고르는 키. 엔진은 **바이트 비교와 칸 값 한 번 조회**만 한다(정규식 없음, AGENTS.md §5.6).
         *
         *     | 칸 | 뜻 | 작업대가 미리 채우는 값(R6) |
         *     |---|---|---|
         *     | `format_of` | 이 유형이 **다른 유형의 형식 그대로**(칸 나누기·종류 칸) 읽힌다 — 그 유형(형식 주인)의 로그 유형 ID. 기본 제공 묶음이면 파서 id. 주면 `format`·`format_options`·`when`은 주인 것을 쓴다(이 문서의 값은 무시하고 경고) | 후보의 `rejected_by_log_type_id`가 있으면 그것(의 형식 주인) |
         *     | `when` | 이 유형이 **형식 주인**일 때 줄 모양 조건(1~4개, 모두 맞아야). ingest-config.md §4.3.1과 같은 규칙. 없으면 조건 없는 형식 칸(장비 목록에 하나뿐이어야 한다) | 처음 보는 형식이고 장비 목록에 조건 없는 칸이 이미 있으면 제안(`CEF:`·`LEEF:` 등) |
         *     | `kind_field` | 이 유형이 형식 주인일 때 **종류 칸**(같은 형식의 다음 유형들이 값으로 갈린다). `format_of`를 주면 무시 | 샘플에서 값이 몇 갈래로 나뉘는 칸 |
         *     | `kind_value` | 종류 칸 값. 없으면 **받는 쪽**(그 형식 칸에서 다른 유형이 맞지 않은 줄을 모두 받는다 — 칸에 하나) | 후보의 `module_value` |
         *
         *     겹침(같은 종류 칸 값을 두 유형이, 받는 쪽 둘, 조건 없는 칸 둘 …)은 적용·붙이기 때 `409 data.ingest.selection-conflict`(§4.12 R5).
         *
         */
        SelectionKey: {
            format_of?: components["schemas"]["LogTypeId"] | null;
            /** @description 종류 칸 — 구분자 형식이면 칸 번호(`column:<n>`, 0부터), 이름 칸 형식이면 `header:<이름>`·`key:<이름>`(파서 정의 `module_id_source`와 같은 꼴). `const`는 쓰지 않는다(그것은 `kind_value` 생략이다). */
            kind_field?: string | null;
            /** @description 종류 칸 값(묶음의 `log_schema` `logId`가 된다). **적대적 입력에서 온 값**일 수 있다(후보의 `module_value`) — 글자로만 다룬다. */
            kind_value?: string | null;
            when?: components["schemas"]["ShapeCondition"][];
        };
        /**
         * 줄 모양 조건 하나 (ingest-config.md §4.3.1)
         * @description `starts_with`(줄의 0번째 바이트부터 같다) 또는 `contains` + `within`(앞 `within` 바이트 안에서 시작해 끝난다) 중 하나. 대소문자 구분,
         *     봉투를 벗기기 전 원문 바이트. 글자는 출력 가능한 ASCII(0x20~0x7E) 1~32바이트. `within`은 `contains`의 길이 이상이어야 한다.
         *     둘 다 주거나 둘 다 없거나 `within`만 주면 server가 `400`으로 거절한다(스키마 조합 대신 검사 — 생성 타입을 단순하게 둔다).
         *
         */
        ShapeCondition: {
            contains?: string;
            starts_with?: string;
            within?: number;
        };
        /** @description 샘플에서 나눈 원본 필드 하나. */
        SourceField: {
            /** @description 원본 필드 이름. CSV처럼 이름이 없으면 `col_1`부터 붙인다. JSON 중첩은 점으로 잇고 배열 원소는 번호(`a.0.b`)다.
             *     CEF·LEEF 헤더 칸은 파서 정의의 헤더 이름(예: `device_vendor`, `signature_id`), 확장·속성은 키 그대로다.
             *     syslog 봉투가 읽은 값은 `syslog.pri`, `syslog.facility`, `syslog.severity`, `syslog.version`, `syslog.timestamp`,
             *     `syslog.hostname`, `syslog.app_name`, `syslog.procid`, `syslog.msgid`, RFC 5424 구조화 데이터는
             *     `syslog.sd.<SD-ID>.<PARAM-NAME>`이다.
             *      */
            name: string;
            /** @description 샘플 중 이 필드가 있는 비율. */
            present_ratio: number;
            /** @description 서로 다른 샘플 값 최대 5개(각 256자에서 자른다). */
            sample_values: string[];
            shape: components["schemas"]["ValueShape"];
        };
        /** @description 출처 식별. OCSF `metadata.product.vendor_name`·`metadata.product.name`·`metadata.log_name`·`metadata.event_code`로 나간다.
         *     `event_code_from`을 주면 이벤트마다 그 원본 필드 값이 `metadata.event_code`가 된다.
         *      */
        SourceIdentity: {
            event_code_from: string | null;
            log_name: string | null;
            product_name: string;
            vendor_name: string;
        };
        /** @description 제안의 근거 한 줄. */
        SuggestionReason: {
            detail: string;
            /**
             * @description `name_match` 이름이 OCSF 속성·평탄화 이름과 같다 / `name_alias` 알려진 별칭(`src`→`src_endpoint.ip`) /
             *     `value_shape` 값 모양(IP·포트·시각 등) / `header_pattern` 형식 헤더(CEF·LEEF 벤더·제품) /
             *     `known_vendor` 이미 등록된 제품과 같다 / `ai` AI 보조의 판단(결정 필요 D3, v0는 쓰지 않는다)
             *
             * @enum {string}
             */
            kind: "name_match" | "name_alias" | "value_shape" | "header_pattern" | "known_vendor" | "ai";
        };
        SuggestionRequest: {
            /** @description 샘플이 온 후보. 제안의 식별 규칙(리스너·헤더)과 응답의 `candidate_id`에 쓴다. */
            candidate_id?: components["schemas"]["CandidateId"] | null;
            /** @description 관리자가 class를 먼저 골랐으면 그 class 기준으로 필드를 제안한다. */
            class_uid?: number;
            /** @description 제안에 쓸 원본. 같은 후보의 것이어야 한다. */
            samples: components["schemas"]["LogSample"][];
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        /**
         * @description 변환의 닫힌 목록. `schema/model/transforms.json`과 같다(엔진은 이것만 구현한다, ADR-0009 §1).
         *     IP 값은 별도 변환 없이 `copy`가 대상 타입(ip)으로 바꾼다(`schema/types.json`). `ip` 변환을 따로 둘지는 결정 필요 D8.
         *
         * @enum {string}
         */
        TransformKind: "copy" | "const" | "dict" | "time" | "sum";
        /** @description `GET /api/v1/ingest/unmatched/stream`의 `data:` 한 줄. */
        UnmatchedBatch: {
            events: components["schemas"]["LogSample"][];
            sent_at: components["schemas"]["Timestamp"];
            /** @description 지난 묶음 뒤 송출 상한 때문에 보내지 않은 건수. */
            suppressed: number;
        };
        /**
         * @description 샘플 값의 모양. 제안의 근거로 쓴다.
         * @enum {string}
         */
        ValueShape: "ipv4" | "ipv6" | "port" | "timestamp" | "integer" | "number" | "mac" | "hostname" | "url" | "enum_like" | "text" | "empty";
        VersionListResponse: {
            log_type_id: components["schemas"]["LogTypeId"];
            versions: components["schemas"]["VersionSummary"][];
        };
        VersionSummary: {
            comment: string | null;
            created_at: components["schemas"]["Timestamp"];
            created_by: string;
            /** @description `error` 수준 문제 수. */
            issue_count: number;
            state: components["schemas"]["MappingVersionState"];
            version: number;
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
        CandidateId: components["schemas"]["CandidateId"];
        Cursor: components["schemas"]["Cursor"];
        Limit: number;
        LogTypeId: components["schemas"]["LogTypeId"];
        MappingVersionNumber: number;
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
    listCandidates: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                /** @description (S33) 이 장비가 보낸 후보만(장비 패널 "로그 확인"의 처음 보는 종류, ingest-config.md IC-R28). */
                device_id?: number;
                format?: components["schemas"]["LogFormat"];
                limit?: components["parameters"]["Limit"];
                status?: components["schemas"]["CandidateStatus"];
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
            /** @description 후보 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CandidateListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    getCandidate: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 후보 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Candidate"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    getCandidateQuarantine: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                limit?: number;
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 격리 원본 한 쪽 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["QuarantinePage"];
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
    reprocessCandidateQuarantine: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 재처리를 시작했다 (또는 적용을 기다린 뒤 시작한다) */
            202: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ReprocessState"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    setCandidateStatus: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                candidateId: components["parameters"]["CandidateId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["CandidateStatusUpdate"];
            };
        };
        responses: {
            /** @description 바뀐 후보 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Candidate"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    listLogTypes: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                limit?: components["parameters"]["Limit"];
                origin?: components["schemas"]["LogTypeOrigin"];
                q?: string;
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
            /** @description 로그 유형 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["LogTypeListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    createLogType: {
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
                "application/json": components["schemas"]["LogTypeCreate"];
            };
        };
        responses: {
            /** @description 만들었다 */
            201: {
                headers: {
                    /** @description 만들어진 로그 유형의 경로 */
                    Location?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["LogTypeDetail"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
        };
    };
    getLogType: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 로그 유형 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["LogTypeDetail"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    listActivations: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 적용 이력 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ActivationListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    activateMappingVersion: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["ActivationRequest"];
            };
        };
        responses: {
            /** @description 적용을 시작했다 */
            202: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Activation"];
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
    saveDraft: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["DraftSave"];
            };
        };
        responses: {
            /** @description 저장한 초안 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["MappingVersion"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
        };
    };
    discardDraft: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 버렸다 */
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
        };
    };
    listMappingVersions: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 버전 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["VersionListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    getMappingVersion: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                logTypeId: components["parameters"]["LogTypeId"];
                version: components["parameters"]["MappingVersionNumber"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 버전 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["MappingVersion"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    previewMapping: {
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
                "application/json": components["schemas"]["PreviewRequest"];
            };
        };
        responses: {
            /** @description 미리보기 결과 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["PreviewResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
        };
    };
    listOcsfClasses: {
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
            /** @description class 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["OcsfCatalog"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    suggestFromPastedSample: {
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
                "application/json": components["schemas"]["PastedSampleRequest"];
            };
        };
        responses: {
            /** @description 나눈 결과와 제안 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["PastedSuggestion"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
        };
    };
    suggestMapping: {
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
                "application/json": components["schemas"]["SuggestionRequest"];
            };
        };
        responses: {
            /** @description 제안 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["MappingSuggestion"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
        };
    };
    streamUnmatched: {
        parameters: {
            query?: {
                /** @description 이 후보의 원본만 받는다. 생략하면 전부(무시한 후보 제외). */
                candidate_id?: components["schemas"]["CandidateId"];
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
            /** @description 원본 스트림 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "text/event-stream": string;
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
