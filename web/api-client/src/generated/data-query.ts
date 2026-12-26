/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/data-query.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/dictionaries": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 코드값 사전 목록
         * @description 화면이 코드값을 라벨로 바꿀 때 쓰는 사전의 목록이다. `FieldDescriptor.label_dictionary`가
         *     여기의 `name`을 가리킨다.
         *
         *     사전 수는 콘텐츠가 정하는 작은 수라서 **페이징하지 않는다.**
         *
         *     # 이 API가 내주는 사전
         *
         *     **저장된 코드값 → 라벨** 방향의 표시용 사전이다 (`device_type`, `module_id`,
         *     `severity`, `proto` 등). 파서가 장비 원래 값을 공통 모델 값으로 바꿀 때 쓰는 변환표
         *     (`schema/dictionaries/*.json`의 `tables`)는 수집 쪽 콘텐츠이고 **여기에 나오지 않는다.**
         *     화면은 저장된 값만 보기 때문이다.
         *
         *     `ETag`는 목록에 든 사전 버전 전체에서 나온다. 어느 사전 하나가 바뀌어도 달라진다.
         *
         */
        get: operations["listDictionaries"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/dictionaries/{name}": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 코드값 사전 하나 (항목 전체)
         * @description 사전 하나의 항목 **전체**를 돌려준다. 페이징하지 않는다 — 가장 큰 사전(`module_id`)도
         *     수백 항목이고, 화면은 한 번 받아 두고 라벨을 바꾼다.
         *
         *     # 캐시
         *
         *     사전은 드물게 바뀐다. 서버는 `ETag`(사전 버전에서 만든 불투명 값)를 주고,
         *     클라이언트가 `If-None-Match`로 돌려보내면 같을 때 `304`를 준다. 클라이언트는 ETag를
         *     해석하지 않는다 — 버전 비교는 본문의 `version`으로 한다.
         *
         *     # 사전에 없는 코드
         *
         *     저장된 값이 사전에 없을 수 있다(콘텐츠보다 새 장비, 미지정 0). 화면은 **원래 코드를
         *     그대로** 보여준다. 라벨을 지어내지 않는다.
         *
         *     # 다국어
         *
         *     `display_name`은 v0에서 언어 하나(콘텐츠에 적힌 그대로)다. 언어별 표시 문자열은 정하지
         *     않았다 (spec/openapi/README.md §5 O5). 나중에 선택 필드로 더한다.
         *
         */
        get: operations["getDictionary"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/device-types": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 시간 범위 안에 저장된 로그가 있는 장비 유형 (A8)
         * @description 검색 화면의 장비 유형 필터가 **로그가 있는 장비 유형만** 보이게 하려고 쓴다(A8, 사용자 결정 2026-12-06).
         *     로그 테이블을 훑지 않고 **일 단위 요약 테이블**에서 읽는다 — 수집할 때 함께 갱신되는 작은 표다
         *     (`schema/ddl/clickhouse`의 `rollup_device_types_1d`, 키 `(tenant_id, 날짜, site_id, device_type, device_id)` + `event_count`, 원본 테이블마다 MV `mv_device_types_1d_<카테고리>`가 채운다).
         *
         *     # 범위와 날짜 경계
         *
         *     - `from`·`to`는 반열린 구간 `[from, to)`이고 **둘 다 필수**다(로그 검색과 같다, docs/architecture.md §5.2).
         *     - 요약은 **UTC 날짜** 단위다. 서버는 범위를 날짜 경계로 **넓혀** 읽는다(`from`은 그 날 0시로 내리고,
         *       `to`는 0시가 아니면 다음 날 0시로 올린다). 실제로 읽은 구간을 `covered`로 돌려준다.
         *       그래서 `event_count`는 요청 범위보다 넓은 구간의 건수일 수 있다 — 필터 후보를 고르는 용도이고
         *       정확한 건수는 통계 API(`/api/v1/stats/query`)로 구한다.
         *     - 범위가 **366일**을 넘으면 `400`이다. 요약 표도 일수만큼 행을 읽기 때문이다.
         *
         *     # 테넌트
         *
         *     `tenant_id`·`site_id`를 받지 않는다. 실행 계층이 인증 주체에서 주입한다(ADR-0002). 그 사용자가 볼 수 있는
         *     사이트의 행만 더한다.
         *
         *     # 결과
         *
         *     - `items`는 범위 안에 건수가 1 이상인 장비 유형만 담는다. 순서는 사전의 `sort_order`, 사전에 없는 코드는
         *       그 뒤에 코드 오름차순이다.
         *     - `device_type`이 0(미지정)인 레코드는 `OTHER` 묶음 하나로 돌려준다(`device_type: 0`, `name: OTHER`).
         *       사전에 없는 0 아닌 코드(폐기 코드로 저장된 지난 레코드, 콘텐츠보다 새 장비)는 **코드 그대로** 따로 담고
         *       `name`·`display_name`을 `null`로 둔다. 라벨을 지어내지 않는다(사전 API와 같은 규칙).
         *     - 라벨은 응답 시점의 사전(`/api/v1/dictionaries/device_type`)에서 붙인다. 요약 표에는 코드만 있다.
         *
         *     # 장비 관리(등록 장비)와의 관계 — 지금은 요약만 쓴다
         *
         *     사용자 결정(2026-12-06): 필터 후보는 **장비 관리에 등록된 장비**에서 오고(가), 그중 로그가 있는지는
         *     **요약 표**가 알려 준다(나). 장비 관리 모듈(device-registry)은 아직 없다 — 별도 시스템이 나중에 제공한다.
         *
         *     | 단계 | `registry` | 결과 |
         *     |---|---|---|
         *     | 지금 (장비 관리 없음) | `none` | 요약 표만으로 만든다. 모든 항목의 `registered`가 `null`이다 |
         *     | 장비 관리가 생긴 뒤 | `applied` | 요약 표 결과에 등록 여부를 **붙인다**(`registered: true/false`). 등록 장비의 유형만 남기는 **교집합**은 `registered_only=true`일 때 한다 |
         *
         *     등록 장비와 합치는 규칙(기본을 교집합으로 할지, 등록됐지만 로그가 없는 유형을 0건으로 보일지)은 **초안**이다
         *     (spec/openapi/README.md §5 O10). 장비 관리가 없는 동안 `registered_only`는 무시하고 `registry: none`을 돌려준다.
         *
         *     # 캐시
         *
         *     요약은 수집에 따라 계속 바뀌므로 `ETag`를 주지 않는다. 화면은 범위를 바꿀 때마다 다시 부른다.
         *
         */
        get: operations["listLogDeviceTypes"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/export": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 원본 내보내기 작업 만들기
         * @description 검색 조건 그대로 **원본을 파일로** 내보내는 작업을 만든다(SS-R17).
         *
         *     **언제나 작업이다**(SS-D17). 작아도 동기로 돌려주지 않는다 — 크기에 따라 동작이 갈리면
         *     사용자가 어느 쪽인지 예측할 수 없다. 상태는 `GET /api/v1/jobs/{jobId}`(jobs.yaml)로 본다.
         *
         *     # 상한은 크기 하나다 (SS-D16)
         *
         *     **1 GiB.** 건수 상한은 두지 않는다 — 줄 길이가 장비마다 10배 넘게 달라 건수로는
         *     디스크·메모리를 예측하지 못한다.
         *
         *     | 언제 | 무엇을 하나 |
         *     |---|---|
         *     | 요청할 때 추정이 넘음 | `422 logs.export.too-large`. 추정 바이트와 함께 **기간·조건을 좁히라고** 안내한다 |
         *     | 실행 중 추정이 빗나감 | 작업을 실패시키지 않는다. 1 GiB에서 끊고 `partially_succeeded` + `resume_from`(jobs.yaml `ExportJobResult`) |
         *
         *     추정이 틀릴 수 있는데도 사전 검사를 두는 이유: 10 GiB짜리를 1 GiB씩 열 번 받게 하는 것보다
         *     **처음에 좁히라고 말해 주는 쪽**이 낫다. 끊기는 것은 예외이지 정상 경로가 아니다.
         *
         *     # 범위는 저장 중인 데이터까지다 (SS-D15)
         *
         *     저장소 보관 기간이 지난 원본은 내보내지 않는다(아카이브로 가지 않는다). 요청 기간이
         *     보관 기간 밖으로 넘어가면 **범위를 잘라 내보내고** 그 사실을 결과에 적는다
         *     (`range_clamped`·`effective_range`). 조용히 빈 결과를 주지 않는다.
         *
         *     # 대상 (LO-D15)
         *
         *     검색 결과만이 아니라 **격리분**과 **`log_raw`**(미등록·분류 없는 레코드)도 같은 경로로 내보낸다.
         *     등록되지 않은 로그는 검색으로 꺼낼 수 없어서, 등록 전 판단 근거로 필요하다.
         *
         *     **MVP는 `search`만 실행한다**(FX4, 2026-12-26). `quarantine`·`log_raw`는 실행기가 아직 읽지 못해 `422 logs.export.unsupported-target`으로
         *     거절한다 — 받아 두고 검색 레코드를 내보내면 머리줄과 내용이 어긋난다. 크기 어림(`/estimate`)도 같다.
         *
         *     # 요청 검사
         *
         *     `LogExportRequest`는 `additionalProperties: false`다 — 모르는 멤버는 `400`. `dsl`은 만들 때 파싱해 틀리면 `400`이다(실행 중에야
         *     실패하지 않게). `ir`은 MVP에서 받지 않는다(`400` — `dsl`을 쓴다).
         *
         *     # 감사
         *
         *     권한은 `logs:event:export` → `export`(일반 관리자 이상, S28 — access.md §4.2). 작업을 만들 때 **`logs:event:export` 감사**를 작업
         *     만들기와 같은 트랜잭션에 남긴다(AC-D18·AC-N11 — 감사 먼저, 남기지 못하면 `503`). 주체는 요청한 사람·출발지 IP, 대상은 작업,
         *     변경 후 칸에 내보낸 조건(대상·형식·기간·검색식·엔진)이다. 결과 받기는 남기지 않는다(만든 사람만 받는다 — jobs.yaml "권한").
         *
         */
        post: operations["createLogExport"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/export/{jobId}/download": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                jobId: components["schemas"]["JobId"];
            };
            cookie?: never;
        };
        /**
         * 내보내기 결과 파일 받기
         * @description 끝난 작업의 파일을 받는다. 받기도 `export`다. **만든 사람만** 받는다(남의 작업은 `404` — jobs.yaml "권한"). 받기 감사는 남기지 않는다
         *     — 요청 감사(`logs:event:export`)로 누가 무엇을 가져갔는지 남는다(AC-D18).
         *
         *     `partially_succeeded`여도 받을 수 있다 — 1 GiB까지는 제대로 된 파일이다.
         *
         *     파일은 **7일 뒤 지워진다**(SS-D18, 격리분 IC-D1과 같은 값). 만료 시각은
         *     작업의 `result.download_expires_at`에 있다. 지난 뒤 부르면 `410 logs.export.expired`다.
         *
         */
        get: operations["downloadLogExport"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/export/estimate": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 내보내기 크기 어림 (J42, SR-G4)
         * @description 내보내기를 만들기 **전에** 화면이 "약 N MiB"를 보이도록 크기를 어림한다. 작업을 만들지 않는다.
         *
         *     - 어림은 `createLogExport`의 사전 검사와 **같은 계산**이다(건수 × 표본 평균 줄 바이트, H29). 그래서 여기서 `exceeds_limit: true`면
         *       만들기도 `422 logs.export.too-large`다.
         *     - 시간 상한은 사전 검사와 같은 **5초**다. 넘거나 엔진이 건수를 모르면 `estimated_bytes: null`(0이 아니다 — 모른다는 뜻, common.yaml §6).
         *     - 보관 기간 밖으로 넘는 기간은 만들기와 같게 잘라 어림하고 `range_clamped`를 세운다. 기간 **전체**가 밖이면 `422 logs.export.out-of-retention`.
         *     - 권한은 만들기와 같은 `logs:event:export`다 — 내보낼 수 없는 사람에게 단추를 보이지 않으므로 어림도 필요 없다.
         *
         */
        post: operations["estimateLogExport"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/fields": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 검색에 쓸 수 있는 필드 목록
         * @description IR의 좌변에 쓸 수 있는 필드와 그 타입을 돌려준다. 화면의 컬럼 선택, 조건 입력,
         *     결과 렌더링이 이 목록을 쓴다.
         *
         *     내용의 원천은 **스키마 레지스트리(A 흐름)** 다. server는 그대로 노출한다.
         *     자동완성과 필드 설명 툴팁은 A 연결 후 후속 작업이다.
         *
         */
        get: operations["listLogFields"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/presets": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 범위별 검색 프리셋 (기본 컬럼, 자주 쓰는 필드, 히스토그램 기본 분할)
         * @description 검색 화면이 범위(카테고리·장비 유형·모듈)를 고를 때 한 번 받아 두는 **작은 객체**다
         *     (docs/ui/search.md §3.3·§3.6·§3.7). 필드 목록(`/api/v1/logs/fields`)과 따로 둔다 —
         *     필드 목록은 페이징되고 `tier`·`q`로 좁히는 목록인데, 프리셋은 그 조건과 무관하게 범위
         *     하나에 하나만 있다.
         *
         *     내용의 원천은 **스키마 콘텐츠(A 흐름)** 다. 이 명세는 모양과 고르는 규칙만 정한다.
         *     엔진은 장비 종류로 분기하지 않는다 — 범위별 차이는 콘텐츠가 표현한다 (ADR-0009).
         *
         *     # 고르는 규칙 (가장 좁은 범위 → 넓은 범위 → 공통)
         *
         *     범위 축 세 개는 모두 선택이다. 서버는 아래 순서로 후보 프리셋을 찾고, **항목마다**
         *     (`default_columns`, `popular_fields`, `histogram_split`) 처음으로 값을 정의한 후보를 쓴다.
         *
         *     1. `module_id` — 모듈 하나의 프리셋
         *     2. `category` — 카테고리의 프리셋. `module_id`만 주고 `category`를 생략하면 서버가
         *        모듈의 카테고리(`module_id` 사전의 `category`)로 채운다
         *     3. `device_type` — 장비 유형의 프리셋
         *     4. 공통 프리셋 — 항상 있다
         *
         *     카테고리를 장비 유형보다 좁게 보는 이유: 한 장비 유형(NGFW)이 트래픽·위협·시스템 로그를
         *     모두 내므로, 결과 표의 컬럼은 장비 유형보다 카테고리에 더 크게 좌우된다.
         *
         *     콘텐츠에서 항목을 **생략**하면 "넓은 범위를 따른다"는 뜻이고, `histogram_split`을
         *     **`null`로 적으면** "분할하지 않는다"는 뜻이다. 응답의 `sources`가 항목마다 어느
         *     단계에서 왔는지 알려준다.
         *
         *     화면이 한 축에서 **여러 값**(장비 유형 칩 두 개)을 골랐으면 그 축을 생략해서 보낸다.
         *     프리셋은 한 범위에 하나라서 여러 값을 합치는 규칙을 두지 않는다.
         *
         *     # 값 검증
         *
         *     - 사전(`/api/v1/dictionaries/{name}`)에 없는 `category`·`device_type`·`module_id`는
         *       `400`(`common.bad-request`)이다. 오타가 조용히 공통 프리셋으로 바뀌지 않게 한다.
         *     - 사전에 있지만 프리셋이 없는 값은 오류가 아니다. 다음 단계로 넘어간다.
         *     - 프리셋이 가리키는 필드가 현재 스키마 레지스트리에 없으면(콘텐츠 불일치) 서버는 그 필드를
         *       **빼고** 돌려준다. 화면이 모르는 컬럼을 그리지 않게 한다.
         *
         *     # 캐시
         *
         *     `ETag`는 프리셋을 만든 콘텐츠 버전과 범위에서 나온다. 클라이언트는 값을 해석하지 않고
         *     `If-None-Match`로 돌려보낸다. 같으면 `304`다.
         *
         */
        get: operations["getSearchPreset"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/saved-searches": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 저장된 검색 목록 — 내 것 + 공유된 것 (J42, SS-R6)
         * @description **내 검색 전부**(개인·공유)와 **남이 공유한 검색**을 한 목록으로 돌려준다. 정렬은 `updated_at` 내림차순. 남의 개인 검색은 보이지 않는다.
         *     상한이 작아(§ `SavedSearchInput` 상한) 페이징하지 않는다.
         *
         */
        get: operations["listSavedSearches"];
        put?: never;
        /**
         * 검색 저장
         * @description # 권한 (J42 — 읽기 관리자는 개인 검색만)
         *
         *     | 계정 종류 | 개인(`private`) | 공유(`shared`) |
         *     |---|:---:|:---:|
         *     | 최상위·일반 관리자 (`change`) | ● | ● |
         *     | 읽기 관리자 (`view`만) | ● | – (`403 common.forbidden`) |
         *
         *     경로 분류는 `x-access-class: view`다 — 개인 검색은 **자기 화면 설정**이라 남이 보는 데이터를 바꾸지 않는다(읽기 관리자도 "다시 하는 데 클릭 2번"이
         *     필요하다, SR-K4). 공유는 다른 관리자의 목록에 나타나므로 `change`이고, **처리기가 주체의 권한 집합에서 `change`를 본다**(분류 하나로 가를 수
         *     없는 경로다 — access.md §4.5.3 "예외는 계약에 적는다").
         *
         *     - `dsl`은 검색과 같은 파서로 **저장할 때 해석해 본다**. 틀리면 검색과 같은 `400 data.query.dsl-parse-error`(위치 `errors[]`)다.
         *     - 상한: 사람마다 **100개**, 테넌트의 공유 검색 **500개**. 넘으면 `422 data.query.saved-search-limit`.
         *     - 감사는 남기지 않는다(주요 설정 변경이 아니다 — 사용자 결정 2026-12-21 "주요 설정 변경만").
         *
         */
        post: operations["createSavedSearch"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/saved-searches/{savedSearchId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                savedSearchId: components["schemas"]["SavedSearchId"];
            };
            cookie?: never;
        };
        get?: never;
        /**
         * 저장된 검색 고치기 (주인만)
         * @description **주인만** 고친다. 남의 공유 검색은 `403 common.forbidden`, 남의 개인 검색·없는 ID는 `404`(있는지조차 알리지 않는다).
         *     `visibility`를 `shared`로 바꾸려면 만들기와 같이 `change`가 있어야 한다. 본문은 만들기와 같고 **전체를 바꾼다**(부분 고침 없음).
         *
         */
        put: operations["updateSavedSearch"];
        post?: never;
        /**
         * 저장된 검색 지우기 (주인만)
         * @description 고치기와 같은 주인 규칙이다(남의 공유 `403`, 남의 개인·없음 `404`). 되돌릴 수 없다.
         */
        delete: operations["deleteSavedSearch"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/search": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 로그 검색
         * @description DSL 문자열 또는 IR을 받아 로그를 검색한다. 시간 범위는 **필수**다.
         *     결과는 커서로 이어 읽는다.
         *
         *     스트리밍: 대량 결과(Q6)는 힙에 모두 올리지 않고 흘려보내는 구조여야 한다.
         *     v0의 본문 형식은 JSON 하나이고, 내보내기 포맷(CSV·Excel)은 범위 밖이다.
         *
         *     **스트리밍 중 오류 (H4, S3에서 명확화).** 본문을 흘려보내므로 상태 코드는 첫 바이트와 함께
         *     나간다. 그래서 실패가 언제 났느냐에 따라 알리는 방법이 다르다.
         *
         *     | 실패 시점 | 서버 | 클라이언트가 보는 것 |
         *     |---|---|---|
         *     | 응답 첫 바이트를 쓰기 **전** (검증, 미지원, 사전 상한, 엔진 실행 초기 실패) | 해당 4xx/5xx + `application/problem+json`. 아래 응답 목록 그대로 | 보통의 오류 응답 |
         *     | 첫 바이트를 쓴 **뒤** (`200`이 이미 나감) | 본문을 끝맺지 않고 **연결을 끊는다.** HTTP/1.1은 chunked 종료 청크(`0\r\n\r\n`)를 보내지 않고 닫고, HTTP/2는 `RST_STREAM`. 오류 정보를 본문에 덧붙이지 않는다 | 끝나지 않은 chunked 본문, 연결 끊김 |
         *
         *     - 클라이언트는 끝나지 않은 본문(종료 청크 없이 끊김, JSON이 닫히지 않음)을 **실패로 다룬다.**
         *       그때까지 받은 행을 완전한 결과나 `truncated`인 결과로 보이지 않는다. 다시 요청하거나 오류를 표시한다.
         *     - 본문 뒤에 오류를 덧붙이지 않는 이유: v0 본문은 JSON 하나라 중간에 problem을 넣으면 JSON이 깨지고,
         *       정상으로 닫힌 JSON에 오류를 숨기면 잘린 결과를 성공으로 오인한다. 끊으면 HTTP 계층이 실패를 확실히 드러낸다.
         *     - 서버는 끊은 요청을 로그와 지표에 `request_id`와 함께 남긴다(클라이언트는 problem을 받지 못했으므로).
         *       지표 자리는 ops-metrics.yaml `QueryMetrics.stream_aborted_total`(`data.query.stream.aborted_total`)이고
         *       엔진별로는 `by_engine[].stream_aborted_total`이다(S4). 첫 바이트 전에 거절한 요청은 여기에 세지 않는다
         *       (`rejected_total`의 몫이다).
         *     - `200` 뒤의 실패에서도 상태 코드를 바꿀 수 없다는 점은 remote-query.yaml S.3과 같은 이유다. 다만 원격 프로토콜은
         *       NDJSON이라 `error` 줄로 알리고, 이 API는 JSON 하나라 연결을 끊는다.
         *
         */
        post: operations["searchLogs"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/logs/suggest": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 검색창 값 자동완성 — 필드 하나의 상위 값 (J42, SS-R2)
         * @description 검색창이 `필드 연산자 ▮`에서 값 후보를 보인다. **필드 이름** 후보는 이 경로가 아니라 `GET /api/v1/logs/fields`(이름·별칭·설명)다 —
         *     화면이 한 번 받아 두고 거른다.
         *
         *     # 비용 상한 (자동완성은 입력마다 부른다 — SS-N3, C4)
         *
         *     | 상한 | 값 | 넘으면 |
         *     |---|---|---|
         *     | 시간 | **2초** (서버 설정으로 더 낮게만) | 결과 없이 `complete: false`, `reason: timeout` |
         *     | 스캔 행 | **5,000,000행** | 결과 없이 `complete: false`, `reason: scan_limit` |
         *     | 기간 | 요청 `time_range`의 **끝에서 최대 24시간**만 본다. 실제로 본 구간은 `covered` | 줄인 것은 실패가 아니다 |
         *     | 후보 수 | `limit` 1~20 (기본 10) | |
         *
         *     상한에 닿아도 **오류(4xx·5xx)를 내지 않는다** — 자동완성이 검색창을 막으면 안 된다. 화면은 `complete: false`면 "후보를 다 못 봤다"를
         *     흐리게 적고 입력을 그대로 받는다.
         *
         *     # 값을 고르는 법
         *
         *     - 필드 하나의 **건수 상위 값**(통계 `top_n`과 같은 집계)이다. 엔진이 롤업으로 답할 수 있으면 롤업을 쓴다(`from_rollup`).
         *     - `dsl`이 있으면 그 조건 안에서 센다(지금 검색창의 다른 조건·범위). 해석 규칙·오류는 검색과 같다(`dsl-parse-error` 등 — 이것은 400이다).
         *     - `prefix`: **문자열 필드**는 `starts_with`(대소문자 무시)로 서버에서 거른다. 문자열이 아닌 필드(`ip`·정수 …)는 상위 100개를 센 뒤
         *       값의 글이 `prefix`로 시작하는 것만 남긴다 — 그래서 드문 값은 빠질 수 있고, 그때 `complete: false`, `reason: prefix_sampled`다.
         *     - 집계할 수 없는 필드(`FieldDescriptor.aggregatable = false`)는 세지 않고 `values: []`, `reason: not_aggregatable`(SS-N5).
         *     - 코드값 필드(사전이 있는 필드)는 `label`에 사전 라벨을 싣는다. 화면은 라벨을 보이고 **DSL에는 `value`(코드)를 넣는다**(SS-R2).
         *
         */
        post: operations["suggestLogValues"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/query/compare": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 같은 질의를 두 엔진에 실행해 비교한다 (PoC 전용)
         * @description **저장소 비교 PoC 전용이다. 단계 2에서 제거한다.**
         *
         *     같은 질의를 지정한 엔진들에 각각 실행하고, 엔진별 응답 시간·스캔 행 수와
         *     **결과 일치 여부**를 돌려준다. J(콘솔)의 "양쪽 비교" 토글과 I(bench)가 쓴다.
         *
         *     규칙:
         *
         *     - 한쪽 엔진이 없거나 실패해도 **200을 돌려준다.** 그 엔진의 `status`와 `problem`에
         *       사실을 담는다. 비교 자체가 실패한 것이 아니다.
         *     - 실행된 엔진이 2개 미만이면 `results_match`는 `null`이다 (비교할 수 없다).
         *     - 결과 비교는 `compare_mode`가 정한다. 기본은 `rows`(행 집합 비교)다.
         *     - 콘솔에서 잰 숫자는 판정 근거로 쓰지 않는다. 판정의 주 근거는 bench(I)다.
         *
         */
        post: operations["compareEngines"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/query/parse": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 필터 DSL을 IR 필터 노드로 바꾼다 (FC1)
         * @description 검색창의 DSL(spec/dsl/README.md v1)을 **실행하지 않고** IR 필터 노드(spec/ir filter.schema.json)로 바꿔 돌려준다.
         *     알람 룰 조건(`AlertRuleSpec.filter`, AL-R11 "검색 IR을 그대로")처럼 IR을 저장하는 화면이 쓴다 — 같은 문법을 화면이
         *     따로 읽지 않게 한다(J41 남은 문제).
         *
         *     규칙:
         *
         *     - 해석은 검색(`POST /api/v1/logs/search`의 `SearchRequestDsl`)과 **같은 파서·같은 필드 목록·같은 상한**이다.
         *       여기서 통과한 DSL은 검색에서도 통과하고, 같은 IR이 된다.
         *     - 빈 문자열(공백만 포함)은 "조건 없음"이라 `filter: null`이다. 오류가 아니다.
         *     - 실패는 검색과 같은 문제 유형이다: 문법 `urn:problem:data.query.dsl-parse-error`(무늬 `invalid-pattern`, 상한
         *       `query-too-complex`, 모르는 필드 `unknown-field`, 타입 `field-type-mismatch`). 위치는 `errors[].line`·`errors[].column`
         *       (UTF-16 코드 단위, 1부터 — `SearchRequestDsl`과 같다).
         *     - 로그를 읽지 않으므로 시간 범위·엔진을 받지 않는다. 테넌트도 받지 않는다(IR에 테넌트가 없다 — ADR-0002).
         *     - 본문 상한은 검색과 같은 1 MiB다(`413`, 위 "요청 본문 상한").
         *
         */
        post: operations["parseQueryDsl"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/stats/query": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 통계 집계
         * @description Top-N, 시계열, 다차원 집계, 건수, 고유값 개수를 실행한다. 시간 범위는 **필수**다.
         *
         *     결과는 집계 종류와 무관하게 `{ columns, rows }` 표 하나다. 컬럼 이름 규칙은
         *     `spec/ir/README.md` §5가 정한다.
         *
         *     롤업을 썼는지는 `meta.from_rollup`으로 알려준다. 롤업·원본 선택은 엔진이 한다
         *     (docs/architecture.md §5.1: 통계와 대시보드는 롤업만 사용).
         *
         */
        post: operations["queryStats"];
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
         * 집계 질의 IR
         * @description `spec/ir/aggregation.schema.json`으로 검증한다. `QueryIr`과 같은 규칙이다.
         *
         */
        AggregationIr: Record<string, unknown>;
        /**
         * 집계 정의 (IR의 aggregation 노드)
         * @description `spec/ir/aggregation.schema.json#/$defs/Aggregation`으로 검증한다.
         *     DSL 형식 요청에서 집계만 따로 보낼 때 쓴다.
         *
         */
        AggregationSpec: Record<string, unknown>;
        /** 맨 값 하나의 해석 (J42, spec/dsl/README.md §11.5) */
        BareValue: {
            /** @description 원문(따옴표 포함) 첫 글자의 열. UTF-16 코드 단위, 1부터(§6) */
            column: number;
            /** @description 실제로 찾은 필드(표 순서, 지금 필드 목록에 있는 것만). 비지 않는다 */
            fields: components["schemas"]["FieldName"][];
            /** @description 원문(따옴표 포함) 길이. UTF-16 코드 단위 */
            length: number;
            line: number;
            /**
             * @description 값 모양(spec/dsl/bare-values.json `shapes[].shape`). `number`는 오류라 여기 오지 않는다
             * @enum {string}
             */
            shape: "cidr" | "ipv4" | "ipv6" | "md5" | "sha256" | "email" | "domain" | "word";
            /** @description 따옴표를 푼 값 글 */
            value: string;
        };
        /** 엔진 하나의 실행 결과 */
        CompareEngineResult: {
            engine: components["schemas"]["EngineName"];
            from_rollup?: boolean | null;
            /** @description `status`가 `ok`가 아닐 때의 이유. */
            problem?: components["schemas"]["Problem"] | null;
            returned_rows?: number | null;
            scanned_rows?: number | null;
            /**
             * @description | 값 | 뜻 |
             *     |---|---|
             *     | `ok` | 실행했다 |
             *     | `unavailable` | 그 이름의 엔진이 등록되지 않았다 |
             *     | `error` | 실행 중 실패했다. `problem`에 이유가 있다 |
             *     | `timeout` | `timeout_ms`를 넘겼다 |
             *
             * @enum {string}
             */
            status: "ok" | "unavailable" | "error" | "timeout";
            /** @description `ExecutionMetaBase.store_took_ms`와 같다. 모르면 `null`이거나 생략한다. */
            store_took_ms?: number | null;
            took_ms?: number | null;
            truncated?: boolean | null;
        };
        /** 비교 요청 (PoC 전용) */
        CompareRequest: {
            /**
             * @description 결과 일치를 어떻게 볼지.
             *
             *     | 값 | 뜻 |
             *     |---|---|
             *     | `rows` | 행 집합을 비교한다 (기본). 정렬 순서는 보지 않는다 |
             *     | `row_count` | 행 수만 비교한다 |
             *     | `none` | 비교하지 않는다. 응답 시간만 잰다 |
             *
             * @default rows
             * @enum {string}
             */
            compare_mode?: "rows" | "row_count" | "none";
            /** @description 실행할 엔진 이름. 2개 이상이어야 비교가 된다. */
            engines: components["schemas"]["EngineName"][];
            /**
             * @description 비교할 질의의 종류.
             * @enum {string}
             */
            kind: "search" | "stats";
            /** @description `kind`가 `search`면 `SearchRequest`, `stats`면 `StatsRequest`의 본문이다.
             *     **본문의 `engine`은 무시한다.** 엔진은 `engines`가 정한다.
             *      */
            request: Record<string, unknown>;
            /**
             * @description 엔진 하나당 상한. 넘으면 그 엔진의 `status`가 `timeout`이다.
             * @default 60000
             */
            timeout_ms?: number;
        };
        /** 비교 응답 (PoC 전용) */
        CompareResponse: {
            /** @enum {string} */
            compare_mode?: "rows" | "row_count" | "none";
            engines: components["schemas"]["CompareEngineResult"][];
            /**
             * @description 다를 때 사람이 읽는 이유. 같거나 비교 불가면 `null`.
             * @example 행 수가 다르다: clickhouse 1024, lucene 1019
             */
            mismatch_reason?: string | null;
            request_id?: string;
            /** @description `compare_mode` 기준으로 결과가 같으면 `true`.
             *     **실행에 성공한 엔진이 2개 미만이거나 `compare_mode`가 `none`이면 `null`이다**
             *     (비교할 수 없다는 뜻. `false`와 다르다).
             *      */
            results_match: boolean | null;
        };
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /**
         * 장비 유형 정의
         * @description 사용자 확정(2026-12-06, A9). 엔드포인트가 아직 쓰지 않는다 — 사용자가 화면에서 장비 유형을 등록하는 기능
         *     (로그 유형 등록 J5의 후속)이 이 모양을 쓴다. 내장 사전 `schema/dictionaries/device-type.json`의 항목도 같은 모양으로 읽힌다.
         *
         *     | 칸 | 규칙 |
         *     |---|---|
         *     | `code` | 레코드마다 저장되는 내부 번호(`JournalRecord.device_type`, uint32). **사용자가 적지 않는다** — 시스템이 발급한다. 내장 1~999, 사용자 정의 1000 이상. 유일하고 **재사용하지 않는다** — 지운 유형은 `retired: true`로 남아 코드를 묶어 둔다. 0은 미지정이라 쓰지 않는다 |
         *     | `name` | 장비 유형 ID. 아래 "ID 규칙". 제품명이 아니라 **장비 종류**로 짓는다(ADR-0008·0009) |
         *     | `display_name` | 화면 이름. 자유 글자, 32자 이하 |
         *     | `origin` | `builtin`(콘텐츠 팩) 또는 `custom`(사용자 등록) |
         *     | `ocsf_device_type_id` | 선택. OCSF `device.type_id`(1.10.0) 값. 전송할 때 `device.type_id`를 채운다. 값 집합 검사는 OCSF 스냅샷에 그 enum을 넣을 때 정한다 |
         *     | `retired` | 지운 유형이면 `true`. 지우기는 폐기 표시다(행을 없애지 않는다). 기본 `false` |
         *
         *     **ID 규칙**
         *
         *     - 글자: `A`–`Z`, `0`–`9`, `_`, `-`. 글자로 시작하고 글자·숫자로 끝난다. 구분자(`_`, `-`)가 이어지지 않는다. 길이 2~32자.
         *     - 저장은 **대문자**다. 등록 요청의 소문자는 서버가 대문자로 바꾼 뒤 검사한다(앞뒤 공백 제거, 로케일 무관 변환). 응답·사전의 `name`은 늘 대문자다.
         *     - 유일성: 대소문자를 무시하고 `-`와 `_`를 **같은 글자**로 본다. `MAIL-GW`가 있으면 `MAIL_GW`·`mail-gw`는 등록할 수 없다(409).
         *       비교 대상은 폐기되지 않은 유형이다 — 폐기된 유형의 ID는 새 유형이 이어받을 수 있지만 코드는 새로 발급한다.
         *     - `OTHER`는 예약어(미분류 묶음)라 쓸 수 없다.
         *     - 내장 ID(`NGFW`, `IPS`, `DDOS`, `ATP`, `EPP`, `SYSTEM`)는 이 규칙에 맞는다.
         *
         *     분류되지 않은 로그(장비 유형을 모르는 송신, `device_type` 0)는 사전 항목이 아니라 **`OTHER` 묶음**으로 보인다
         *     (`DeviceTypePresence`). 폐기된 유형으로 저장된 지난 레코드는 화면에 **"(삭제된 유형) <ID>"**로 보인다.
         *     사용자 정의 코드의 발급은 server 메타데이터 저장소(ADR-0010)의 대장이 하고, 빌드 대장과
         *     같은 규칙(재사용·변경 금지, 폐기는 retired로 남김)을 따른다(ADR-0011 §9-5와 같은 방식).
         *
         */
        DeviceTypeDefinition: {
            /** @description 시스템이 발급한다. 등록 요청에 적지 않는다 */
            readonly code: number;
            display_name: string;
            /** @description 장비 유형 ID(대문자 저장 모양). 유일성은 대소문자 무시, `-`와 `_`를 같은 글자로 본다 */
            name: string;
            ocsf_device_type_id?: number | null;
            /** @enum {string} */
            origin: "builtin" | "custom";
            /**
             * @description 지운(폐기) 유형이면 `true`. 코드는 다시 쓰지 않는다
             * @default false
             */
            retired?: boolean;
        };
        /** 장비 유형 하나의 범위 안 건수 */
        DeviceTypePresence: {
            /** @description `covered` 구간에 로그를 보낸 장비(`device_id`) 수. 0인 `device_id`(미식별 송신)도 하나로 센다. */
            device_count?: number | null;
            /** @description 장비 유형 코드(`device_type` 사전). 0은 `OTHER` 묶음(미지정)이다. */
            device_type: number;
            /** @description 사전의 `display_name`. 없으면 `null`이다. */
            display_name?: string | null;
            /** @description `covered` 구간의 레코드 수. 1 이상이다(0건인 유형은 담지 않는다). */
            event_count: number;
            /** @description 사전의 `label`. 사전에 없는 0 아닌 코드는 `null`이다. 0은 `OTHER`. */
            name: string | null;
            /**
             * @description 사전 항목의 출처(`DeviceTypeDefinition.origin`). 사전에 없거나 `OTHER`면 `null`이다.
             * @enum {string|null}
             */
            origin?: "builtin" | "custom" | null;
            /** @description 장비 관리에 이 유형의 등록 장비가 있는가. 장비 관리가 없으면(`registry: none`) `null`이다. */
            registered: boolean | null;
        };
        /** 로그가 있는 장비 유형 응답 */
        DeviceTypePresenceResponse: {
            /** @description 요약 표에서 실제로 읽은 구간. 요청 범위를 UTC 날짜 경계로 넓힌 것이다. */
            covered: components["schemas"]["TimeRange"];
            items: components["schemas"]["DeviceTypePresence"][];
            /**
             * @description 장비 관리(등록 장비)를 결과에 반영했는지. `none`: 장비 관리가 없어 요약 표만 썼다(지금).
             *     `applied`: 등록 여부를 붙였다. 값은 늘 수 있다 — 모르는 값은 `none`처럼 다룬다.
             *
             * @example none
             * @example applied
             */
            registry: string;
        };
        /** 코드값 사전 */
        Dictionary: {
            description?: string | null;
            /** @description 항목 전체. 순서는 `sort_order`가 있으면 그것, 없으면 `code` 오름차순이다.
             *     `code`는 사전 안에서 유일하다.
             *      */
            entries: components["schemas"]["DictionaryEntry"][];
            key_type: components["schemas"]["DictionaryKeyType"];
            name: components["schemas"]["DictionaryName"];
            /** @description 사전 버전. `ETag`와 같은 원천이다. */
            version: number;
        };
        /**
         * 사전 항목 하나
         * @description `code`·`label`만 필수다. 나머지는 사전 종류에 따라 있을 수 있는 **선택 필드**다.
         *     `category`·`device_types`·`source_key`는 `module_id` 사전이 범위 트리
         *     (docs/ui/search.md §3.2)를 그리라고 채운다. 다른 사전에서는 생략한다.
         *
         */
        DictionaryEntry: {
            /** @description `module_id` 사전: 이 모듈의 카테고리. 카테고리가 정해지지 않은 모듈은 `null`이다. */
            category?: string | null;
            /** @description 저장된 코드값. 사전의 `key_type`에 따라 정수 또는 문자열이다. */
            code: number | string;
            /** @description `module_id` 사전: 이 모듈을 내는 장비 유형 코드들 (`device_type` 사전). */
            device_types?: number[];
            /** @description 화면용 이름. 없으면 화면은 `label`을 쓴다. v0는 언어 하나다 (README §5 O5). */
            display_name?: string | null;
            /** @description 기계용 이름. 화면에 쓸 수 있지만 사람용 문장은 아니다 (`NGFW`, `traffic_allow`, `high`). */
            label: string;
            /** @description 화면 정렬 순서(작을수록 앞). 없으면 `code` 순서다 (docs/ui/search.md §4.2 G6). */
            sort_order?: number | null;
            /** @description `module_id` 사전: 원천(log-schema.json)의 원래 모듈 키(logId). 숫자가 아닌 키도 있다. */
            source_key?: string | null;
        };
        /**
         * 사전 코드의 타입
         * @description `int64`면 `code`가 정수, `string`이면 문자열이다. 한 사전 안에서 섞지 않는다.
         *     `schema/dictionaries/*.json`의 `key_type`과 같은 값 공간이다.
         *
         * @enum {string}
         */
        DictionaryKeyType: "int64" | "string";
        /** 사전 목록 응답 */
        DictionaryListResponse: {
            dictionaries: components["schemas"]["DictionarySummary"][];
        };
        /**
         * 사전 이름
         * @description 사전 이름. 대개 그 사전을 쓰는 공통 모델 필드 이름과 같다(`device_type`, `module_id`,
         *     `severity`, `proto`). 유효한 이름 집합은 스키마 콘텐츠(A 흐름)가 소유한다.
         *
         */
        DictionaryName: string;
        /** 사전 요약 */
        DictionarySummary: {
            description?: string | null;
            entry_count: number;
            key_type: components["schemas"]["DictionaryKeyType"];
            name: components["schemas"]["DictionaryName"];
            /** @description 사전 버전. 콘텐츠가 바뀔 때마다 커진다. `schema/dictionaries/*.json`의 `version`이다. */
            version: number;
        };
        /**
         * 저장·조회 엔진 이름
         * @description 등록된 `QueryEngine` 구현의 이름 (spec/interfaces/query-engine.md).
         *     PoC의 두 엔진은 `clickhouse`와 `lucene`이다. 열거로 닫지 않은 이유: 엔진 추가가
         *     같은 메이저 버전의 **추가**여야 하기 때문이다 (ADR-0008).
         *
         *     v0에는 엔진 목록 조회 엔드포인트가 없다. 콘솔(J)은 두 이름을 안다고 가정한다.
         *     (미결정 — spec/openapi/README.md §미결정 O1)
         *
         * @example clickhouse
         * @example lucene
         */
        EngineName: string;
        /**
         * 실행 정보 공통 축
         * @description 저장소 비교의 근거가 되는 값이다. 숫자가 `null`이면 **엔진이 그 값을 모른다**는
         *     뜻이고 0이 아니다.
         *
         *     **이 스키마는 일부러 열려 있다(`additionalProperties`를 막지 않는다).**
         *     `allOf`로 조합하는 쪽(`StatsMeta`)에서 닫으면, 이 가지가 자기 `properties`만
         *     알기 때문에 바깥에서 더한 속성을 "모르는 속성"으로 거절한다. 닫는 일은
         *     조합이 끝난 잎 스키마(`SearchMeta`, `StatsMeta`)가 맡는다.
         *
         */
        ExecutionMetaBase: {
            /** @description 엔진이 **실제로 읽은 구간**이 요청 `time_range`와 다를 때만 있다(선택, 이후 추가). 원천 `entities`는 날 단위 상태 표라
             *     요청 범위를 UTC 날짜 경계로 넓혀 읽는다(spec/ir/README.md §3.4) — 예: 요청 [10:00, 10:30) → covered [그날 0시, 다음 날 0시).
             *     보관 지평으로 시작이 잘리면 그 날부터다(기간 전체가 지평 앞이면 `from` = `to`인 빈 구간). 없으면 요청 범위 그대로 읽었다는 뜻이다. 화면은 "날 단위" 안내에 쓴다.
             *     원격 엔진(remote-query.yaml)은 아직 이 값을 나르지 않는다 — 원천 `entities`를 원격으로 실행하는 엔진이 생기면 더한다.
             *      */
            covered?: components["schemas"]["TimeRange"];
            /** @description 실제로 실행한 엔진. */
            engine: components["schemas"]["EngineName"];
            /**
             * @description 요청에 `engine`이 없어서 서버가 골랐으면 `true`.
             * @default false
             */
            engine_default_used?: boolean;
            /** @description 실제로 적용된 행 수 상한. 요청값보다 작을 수 있다. */
            limit_applied?: number | null;
            request_id?: string;
            /** @description 이 응답에 담긴 행 수. */
            returned_rows: number;
            /** @description 엔진이 훑은 행 수. 알 수 없으면 `null`. */
            scanned_rows?: number | null;
            /** @description 저장소 프로세스 **안에서** 잰 실행 시간(ms). server ↔ 저장소 사이의 네트워크·직렬화를 뺀 값이다.
             *     `took_ms`는 server에서 본 엔진 호출 시간이라 그 왕복이 들어 있다. 비교 리포트(I1)가
             *     "네트워크 포함"(`took_ms`)과 "네트워크 제외"(이 값)를 고를 수 있게 둘을 나눈다
             *     (remote-query.yaml "측정값"). 엔진이 알 수 없으면 `null`이거나 생략한다. 0이 아니다.
             *      */
            store_took_ms?: number | null;
            /** @description 서버가 측정한 실행 시간(ms). 네트워크·렌더링 시간은 들어가지 않는다. */
            took_ms: number;
            /** @description 실행 계층의 상한에 걸려 결과가 잘렸으면 `true`. */
            truncated: boolean;
            /** @description 거절은 아니지만 알려야 하는 사항 (예: 근사 집계를 썼다). */
            warnings?: string[];
        };
        /** 필드 하나의 설명 */
        FieldDescriptor: {
            /**
             * @description 집계의 차원·지표로 쓸 수 있는가.
             * @default true
             */
            aggregatable?: boolean;
            /** @description 같은 필드를 가리키는 장비 고유 이름들 (A1 별칭 표). 검색 조건에 그대로 쓸 수 있다. */
            aliases?: string[];
            /** @description `tier`가 `category`일 때의 카테고리 이름. */
            category?: string | null;
            description?: string | null;
            /** @description Journal 레코드의 `field_id`. 장비 고유 필드에는 없을 수 있다. */
            field_id?: number | null;
            /** @description 코드값 → 라벨 사전의 이름. 없으면 `null` (docs/architecture.md §5.1 Dictionary). */
            label_dictionary?: string | null;
            name: components["schemas"]["FieldName"];
            /**
             * @description 조건으로 쓸 수 있는가. `false`면 결과 표시 전용이다.
             * @default true
             */
            searchable?: boolean;
            /**
             * @description 공통 모델 3계층 (docs/architecture.md §4.2).
             * @enum {string}
             */
            tier: "common" | "category" | "device";
            type: components["schemas"]["FieldType"];
        };
        /** 필드 목록 응답 */
        FieldListResponse: {
            fields: components["schemas"]["FieldDescriptor"][];
            page: components["schemas"]["PageInfo"];
            /** @description 이 목록을 만든 콘텐츠(스키마 레지스트리) 버전. Journal 레코드의 `schema_version`과 같은 값 공간이다. */
            schema_version?: number | null;
        };
        /**
         * 필드 이름
         * @description 공통 모델 필드 이름 (A 흐름, schema/model). 유효한 이름 집합은 스키마 레지스트리가
         *     소유한다. 여기서는 문자 규칙만 정한다 (spec/ir/common.schema.json과 같은 규칙).
         *
         */
        FieldName: string;
        /**
         * 표준 필드 타입
         * @description A1이 확정하는 표준 타입 집합. 열거값 추가는 같은 메이저 버전에서 허용한다.
         *     Journal의 값 타입과의 대응은 spec/journal/README.md §2에 있다.
         *
         * @enum {string}
         */
        FieldType: "string" | "int32" | "int64" | "double" | "bool" | "ip" | "country" | "timestamp" | "string[]" | "int64[]";
        /** 작업 */
        Job: {
            /** @description 몇 번째 실행인가. 재시작 복구로 다시 돌면 늘어난다(ADR-0007 §결정 4).
             *     **1보다 크면 앞선 시도가 끊겼다는 뜻**이라 화면이 알려 주는 편이 낫다.
             *      */
            attempt?: number;
            created_at: components["schemas"]["Timestamp"];
            /** @description 만든 주체 ID (사용자 또는 API 클라이언트) */
            created_by: string;
            error?: components["schemas"]["JobError"] | null;
            finished_at?: components["schemas"]["Timestamp"] | null;
            id: components["schemas"]["JobId"];
            kind: components["schemas"]["JobKind"];
            progress?: components["schemas"]["JobProgress"] | null;
            /** @description 끝난 작업의 결과. 모양은 **작업 종류마다 다르다** — 내보내기는
             *     `ExportJobResult`(data-query.yaml 아님, 아래 참고)다. 끝나지 않았으면 `null`.
             *      */
            result?: Record<string, unknown> | null;
            started_at?: components["schemas"]["Timestamp"] | null;
            state: components["schemas"]["JobState"];
        };
        /** 실패 이유 */
        JobError: {
            /** @description 기계가 보는 이유. `Problem.code`와 같은 형식이다 */
            code: string;
            /** @description 사람이 보는 이유. **비밀정보를 담지 않는다** */
            message: string;
        };
        /** @description 작업 ID. 불투명 문자열이다 */
        JobId: string;
        /**
         * @description 작업 종류. `<도메인>.<동작>` 형식이고, **platform-job은 이 값의 의미를 모른다**
         *     (ADR-0007 §결정 1 — 종류별 핸들러가 등록한다).
         *
         * @example logs.export
         */
        JobKind: string;
        /** 진행률 */
        JobProgress: {
            /** @description 지금까지 처리한 양 */
            done: number;
            /** @description 전체. **모를 수 있다** — 내보내기는 다 뽑아 보기 전에는 바이트 수를 모른다(추정치만 안다).
             *     모르면 `null`이고, 화면은 그때 퍼센트 대신 처리량만 보인다.
             *      */
            total?: number | null;
            unit: components["schemas"]["JobProgressUnit"];
        };
        /**
         * @description 진행률 단위. 작업 종류가 정한다
         * @enum {string}
         */
        JobProgressUnit: "bytes" | "rows" | "targets";
        /**
         * @description ADR-0007 §결정 1의 상태
         * @enum {string}
         */
        JobState: "pending" | "running" | "succeeded" | "partially_succeeded" | "failed" | "cancelled";
        /** 내보내기 크기 어림 */
        LogExportEstimate: {
            /** @description 어림 바이트. 모르면(5초 상한, 엔진이 건수를 모름) `null` */
            estimated_bytes: number | null;
            /** @description 어림이 상한을 넘는다 — 만들면 `422 logs.export.too-large`. 어림을 모르면 `false` */
            exceeds_limit: boolean;
            /** @description 내보내기 크기 상한(SS-D16, 1 GiB) */
            limit_bytes: number;
            /** @description 보관 기간 밖 부분을 잘라 어림했다(SS-D15) */
            range_clamped: boolean;
        };
        /**
         * 내보내기 형식
         * @description **기본은 원본 그대로**다(SS-D13). 정규화된 칸은 선택이다.
         *
         *     | 값 | 내용 |
         *     |---|---|
         *     | `raw` | 받은 줄 그대로. 줄 단위 텍스트 |
         *     | `raw_ndjson` | 원본 + 메타(시각·장비·엔진)를 줄마다 JSON으로 |
         *     | `csv` | 정규화된 칸 |
         *     | `ndjson` | 정규화된 칸을 줄마다 JSON으로 |
         *
         * @default raw
         * @enum {string}
         */
        LogExportFormat: "raw" | "raw_ndjson" | "csv" | "ndjson";
        /**
         * 내보내기 요청
         * @description **지금 보이는 쪽이 아니라 조건 전체**를 대상으로 한다(SS-D14). 페이징 값은 받지 않는다.
         *
         */
        LogExportRequest: {
            /** @description 필터 DSL. 빈 문자열이나 생략은 "조건 없음"이다.
             *     `ir`과 **함께 보내면 거절한다** — 검색과 같은 규칙이다.
             *      */
            dsl?: string;
            /** @description 생략하면 서버가 기본 엔진을 고른다 */
            engine?: components["schemas"]["EngineName"];
            format?: components["schemas"]["LogExportFormat"];
            /**
             * @description 파일 머리에 **질의 조건·기간·엔진·건수·근사 여부**를 적을까(SS-R17 순서·완전성).
             *     기본 `true` — 내보낸 파일만 보고도 무엇인지 알 수 있어야 한다. `false`면 머리를 적지 않는다(받은 줄만).
             *
             * @default true
             */
            include_meta_header?: boolean;
            /** @description IR을 직접 줄 때. 저장된 질의에서 바로 내보낼 때 쓴다. **MVP에서는 받지 않는다** — 보내면 `400`(`dsl`을 쓴다). 무시하고 조건 없이
             *     기간 안 전부를 내보내지 않게 거절한다(FX4).
             *      */
            ir?: components["schemas"]["QueryIr"];
            target?: components["schemas"]["LogExportTarget"];
            /** @description **필수**다. 보관 기간 밖으로 넘어가면 범위를 잘라 내보내고 그 사실을 결과에 적는다
             *     (SS-D15 — `range_clamped`).
             *      */
            time_range: components["schemas"]["TimeRange"];
        };
        /**
         * 내보내기 대상
         * @description 무엇을 내보내나 (LO-D15). **같은 경로를 쓰고 대상만 다르다** — 내보내기를 두 번 만들지 않는다.
         *
         *     | 값 | 무엇 | 왜 필요한가 |
         *     |---|---|---|
         *     | `search` | 저장된 레코드의 원본(`raw`) | 기본 |
         *     | `quarantine` | 격리분(처음 보는 로그, 7일) | 등록 전 판단 근거. **검색으로 꺼낼 수 없다** |
         *     | `log_raw` | 미등록·분류 없는 레코드 | 같음 |
         *
         *     **MVP는 `search`만 실행한다** — 나머지는 `422 logs.export.unsupported-target`(createLogExport "대상").
         *
         * @enum {string}
         */
        LogExportTarget: "search" | "quarantine" | "log_raw";
        /**
         * 로그 한 건
         * @description 필드는 이름 → 값 맵이다. 카테고리마다 필드가 다르므로 고정 속성으로 두지 않는다
         *     (docs/architecture.md §4.2 3계층). 값은 스칼라, 배열, 또는 `null`이다.
         *
         *     `fields`에는 질의의 `time_range.field`가 **항상** 포함된다(투영에서 빠뜨려도
         *     엔진이 넣는다). 화면의 시간순 표시와 커서 페이징이 이 값을 쓴다.
         *
         *     원천 `attacks`(S8, `spec/ir/README.md` §3.3)의 행은 공격 하나다. 그때 `fields`에는 `time_range.field` 대신
         *     `attack_started_at`·`attack_last_seen`이 **항상** 들어 있고, `raw`는 `null`이다.
         *
         */
        LogRow: {
            fields: {
                [key: string]: unknown;
            };
            /** @description 원본 바이트를 문자열로 옮긴 값. 저장소가 원본을 보관하지 않으면 `null`이다.
             *     원본의 보관 위치는 Journal과 아카이브다 (docs/architecture.md §4.2).
             *      */
            raw?: string | null;
        };
        /** 페이지 정보 */
        PageInfo: {
            has_more: boolean;
            /** @description 다음 페이지 커서. 더 없으면 `null`이다. */
            next_cursor?: components["schemas"]["Cursor"] | null;
        };
        /**
         * 프리셋을 고른 단계
         * @description `/api/v1/logs/presets`의 고르는 규칙에서 항목이 어느 단계의 프리셋에서 왔는지.
         *     좁은 순서로 `module_id` → `category` → `device_type` → `common`이다.
         *
         * @enum {string}
         */
        PresetLevel: "module_id" | "category" | "device_type" | "common";
        /**
         * 프리셋을 고를 때 쓴 범위
         * @description 서버가 **실제로 쓴** 범위다. 요청에 `module_id`만 있었으면 `category`는 서버가 채운 값이다.
         *     쓰지 않은 축은 `null`이다.
         *
         */
        PresetScope: {
            category: string | null;
            device_type: number | null;
            module_id: number | null;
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
         * 검색 질의 IR
         * @description `spec/ir/query.schema.json` (JSON Schema 2020-12)으로 검증한다.
         *     **이 OpenAPI 스키마는 모양을 정하지 않는다.** 서버가 그 JSON Schema로 검증하고,
         *     어기면 `urn:problem:common.bad-request`로 거절한다.
         *
         */
        QueryIr: Record<string, unknown>;
        /** DSL 해석 요청 */
        QueryParseRequest: {
            /** @description 필터 DSL. 빈 문자열은 "조건 없음"이다. 상한은 검색과 같다. */
            dsl: string;
        };
        /** DSL 해석 결과 */
        QueryParseResponse: {
            /** @description 맨 값(필드 없이 값만 넣은 자리, spec/dsl/README.md §11 — J42)마다 어느 필드에서 찾았는지. 입력 순서다. 맨 값이 없으면 빈 배열.
             *     화면은 이것으로 "다음 필드에서 찾음: src_ip, dst_ip …" 알약을 보이고, 하나를 고르면 `column`·`length` 자리를 `필드 = 값`으로 바꾼다.
             *     J42부터 서버는 **늘 싣는다**. 필수로 두지 않은 이유: 같은 판(`/api/v1`) 안의 추가라 J42 전 서버 응답도 이 스키마에 맞아야 한다 —
             *     화면은 없으면 빈 배열로 본다.
             *      */
            bare_values?: components["schemas"]["BareValue"][];
            /** @description IR 필터 노드(spec/ir filter.schema.json). 조건이 없으면 `null`. 서버의 정규형이다 — 스키마 기본값과 같은 칸은
             *     쓰지 않는다(검색 IR 골든과 같은 모양).
             *      */
            filter: Record<string, unknown> | null;
        };
        /** 저장된 검색 */
        SavedSearch: {
            columns: components["schemas"]["FieldName"][] | null;
            created_at: components["schemas"]["Timestamp"];
            dsl: string;
            id: components["schemas"]["SavedSearchId"];
            /** @description 요청한 사람이 주인이다(고치기·지우기 단추를 보일지) */
            mine: boolean;
            name: string;
            /** @description 만든 사람. 계정 ID와 그때의 표시 이름 */
            owner: {
                display_name: string;
                user_id: string;
            };
            time: components["schemas"]["SavedSearchTime"];
            updated_at: components["schemas"]["Timestamp"];
            view_state: string | null;
            /** @enum {string} */
            visibility: "private" | "shared";
        };
        /**
         * 저장된 검색 ID
         * Format: uuid
         * @description 서버가 만드는 UUID(소문자).
         */
        SavedSearchId: string;
        /** 저장된 검색 — 만들기·고치기 본문 */
        SavedSearchInput: {
            /** @description 결과 표 열. `null`·생략이면 범위 프리셋 기본 열 */
            columns?: components["schemas"]["FieldName"][] | null;
            /** @description 검색 조건(검색과 같은 DSL). 저장할 때 해석해 본다 */
            dsl: string;
            /** @description 앞뒤 공백을 지운 뒤 1~128자. 제어문자 불가. 같은 이름을 막지 않는다 */
            name: string;
            time: components["schemas"]["SavedSearchTime"];
            /** @description 화면이 되살릴 나머지 상태(범위·조건 칩·히스토그램 분할 등 — 콘솔 URL 상태 글). **서버는 해석하지 않고** 길이만 본다.
             *     없거나 화면이 못 읽으면 `dsl`·`time`·`columns`만으로 연다 — 다른 클라이언트(알람 룰 만들기 등)는 이 셋만 쓴다.
             *      */
            view_state?: string | null;
            /**
             * @description `private` = 나만, `shared` = 이 테넌트의 모든 관리자가 본다(`change` 권한이 있어야 만든다)
             * @enum {string}
             */
            visibility: "private" | "shared";
        };
        /** 저장된 검색 목록 */
        SavedSearchList: {
            items: components["schemas"]["SavedSearch"][];
        };
        /**
         * 저장된 검색의 기간
         * @description 상대 기간(`relative_seconds`, "최근 1시간" = 3600) **또는** 절대 기간(`from`·`to`) 하나. 상대 기간은 **열 때의 지금**으로 푼다
         *     (콘솔 URL 상태와 같은 규칙 — J8 결정 2026-12-06).
         *
         */
        SavedSearchTime: {
            relative_seconds: number;
        } | {
            from: components["schemas"]["Timestamp"];
            to: components["schemas"]["Timestamp"];
        };
        /**
         * 검색 실행 정보
         * @description `ExecutionMetaBase`를 그대로 쓴다. 더하는 속성은 없고, 여기서 닫는다.
         *
         */
        SearchMeta: components["schemas"]["ExecutionMetaBase"];
        /**
         * 범위별 검색 프리셋
         * @description 범위 하나에 대해 **이미 골라진** 프리셋이다. 화면은 단계를 다시 합치지 않고 그대로 쓴다.
         *     필드 이름은 모두 `/api/v1/logs/fields`의 `name`이다.
         *
         */
        SearchPreset: {
            /** @description 결과 표의 기본 컬럼. **순서가 곧 표시 순서**다. */
            default_columns: components["schemas"]["FieldName"][];
            /** @description 히스토그램 쌓기 분할의 기본 필드. `null`이면 분할하지 않는다. */
            histogram_split: components["schemas"]["FieldName"] | null;
            /** @description 필드 패널 "자주 쓰는" 그룹의 **스키마 기본값**. 사용자 사용 이력은 여기에 섞지 않는다
             *     (단계 2, docs/ui/search.md §4.2 G5). 순서가 곧 표시 순서다.
             *      */
            popular_fields: components["schemas"]["FieldName"][];
            /** @description 프리셋을 만든 콘텐츠(스키마 레지스트리) 버전. `FieldListResponse.schema_version`과 같은 값 공간이다. */
            schema_version?: number | null;
            scope: components["schemas"]["PresetScope"];
            /** @description 항목마다 어느 단계의 프리셋에서 왔는지. 화면 표시와 콘텐츠 디버깅용이다. */
            sources: {
                default_columns: components["schemas"]["PresetLevel"];
                histogram_split: components["schemas"]["PresetLevel"];
                popular_fields: components["schemas"]["PresetLevel"];
            };
        };
        /**
         * 검색 요청
         * @description 두 형식 중 **하나**다. 둘을 섞어 보내면 거절한다.
         *
         *     | 형식 | 언제 |
         *     |---|---|
         *     | `SearchRequestIr` | 콘솔의 예제 질의, bench, 저장된 질의처럼 IR이 이미 있을 때 |
         *     | `SearchRequestDsl` | 사용자가 검색창에 입력했을 때. 서버가 DSL을 IR로 바꾼다 |
         *
         */
        SearchRequest: components["schemas"]["SearchRequestIr"] | components["schemas"]["SearchRequestDsl"];
        /**
         * 검색 요청 — DSL 문자열
         * @description `dsl`은 **필터 조건만** 담는다. 시간 범위·정렬·페이징은 바깥 필드로 보낸다.
         *     DSL 문법은 [spec/dsl/README.md](../dsl/README.md)(v1, S17)가 정한다 — v0(H1)에 S15 무늬 연산(`ends_with`·`wildcard`·`regex`)을
         *     더했다. 파싱 오류는 `urn:problem:data.query.dsl-parse-error`(무늬 문법은 `invalid-pattern`, 상한은 `query-too-complex`)로
         *     돌려주고 `errors[].line`·`errors[].column`(UTF-16 코드 단위, 1부터)에 입력의 위치를 담는다.
         *
         */
        SearchRequestDsl: {
            cursor?: components["schemas"]["Cursor"];
            /** @description 필터 DSL. 빈 문자열은 "조건 없음"이다. */
            dsl: string;
            engine?: components["schemas"]["EngineName"];
            /** @description 돌려받을 필드 (투영). 생략하면 엔진의 기본 집합. */
            fields?: components["schemas"]["FieldName"][];
            /** @default 100 */
            limit?: number;
            /** @description 생략하면 `event_time` 내림차순 (최신순). */
            sort?: components["schemas"]["SortKey"][];
            time_range: components["schemas"]["TimeRange"];
        };
        /**
         * 검색 요청 — IR 직접 전달
         * @description 시간 범위·정렬·페이징·투영은 모두 IR 안에 있다.
         */
        SearchRequestIr: {
            /** @description 생략하면 서버가 기본 엔진을 고른다. */
            engine?: components["schemas"]["EngineName"];
            ir: components["schemas"]["QueryIr"];
        };
        /** 검색 응답 */
        SearchResponse: {
            meta: components["schemas"]["SearchMeta"];
            page: components["schemas"]["PageInfo"];
            rows: components["schemas"]["LogRow"][];
        };
        /** 정렬 키 */
        SortKey: {
            field: components["schemas"]["FieldName"];
            /**
             * @default desc
             * @enum {string}
             */
            order?: "asc" | "desc";
        };
        /** 집계 결과 컬럼 */
        StatsColumn: {
            /**
             * @description 이 지표가 근사값이면 `true` (예: `distinct_count`).
             * @default false
             */
            approximate?: boolean;
            name: string;
            /** @enum {string} */
            role: "bucket" | "dimension" | "metric";
            /** @description 값의 타입. 알 수 없으면 생략한다. */
            type?: components["schemas"]["FieldType"];
        };
        /**
         * 통계 실행 정보
         * @description `ExecutionMetaBase`에 롤업 사용 여부를 더한 것이다.
         *
         *     `SearchMeta`가 아니라 `ExecutionMetaBase`를 참조한다. `SearchMeta`는 닫힌
         *     스키마라 `allOf`로 참조하면 `from_rollup`을 거절한다 — JSON Schema에서
         *     `allOf`의 각 가지는 독립적으로 평가되고, 하위 스키마 안의 닫힘은 부모의
         *     형제 가지가 더한 속성을 보지 못한다.
         *
         */
        StatsMeta: components["schemas"]["ExecutionMetaBase"] & {
            /** @description **자료 기준 시각**(선택, H39 — MG PA-5·P4). 이 응답의 숫자가 반영한 저장 자료의 끝이다: 응답 시각 − 저장 소비자(`store`)
             *     지연(ops-metrics.yaml `ConsumerLag.lag_seconds`의 최대). 이보다 늦게 발생한 로그는 아직 저장되지 않아 숫자에 없다.
             *     롤업은 원본 INSERT와 함께 채워지므로(MV) 롤업·원본 모두 같은 값이다 — 롤업 숫자의 **최대 지연** = 응답 시각 − 이 값.
             *     요청 범위의 끝이 이 시각보다 이르면 그 범위는 다 저장된 것이다. 지연을 모르면(운영 수집기가 없거나 store 소비자 지표가
             *     없다) `null`이거나 생략한다 — 0 지연으로 보지 않는다. 롤업 오류(`store.rollup_error`)로 빠진 구간은 이 값이 알려 주지 않는다.
             *      */
            data_as_of?: components["schemas"]["Timestamp"] | null;
            /** @description 롤업(Materialized View)에서 답했으면 `true`, 원본 테이블을 훑었으면 `false`.
             *     알 수 없으면 `null` (Lucene처럼 롤업 개념이 없는 엔진).
             *      */
            from_rollup?: boolean | null;
            /**
             * @description 쓴 롤업의 단위 (`1m`, `1h`, `1d`). 롤업을 안 썼으면 `null`.
             * @example 1h
             */
            rollup_interval?: string | null;
        };
        /**
         * 통계 요청
         * @description 두 형식 중 **하나**다. 검색 요청과 같은 규칙이다.
         */
        StatsRequest: components["schemas"]["StatsRequestIr"] | components["schemas"]["StatsRequestDsl"];
        /**
         * 통계 요청 — 필터는 DSL, 집계는 IR
         * @description 화면의 통계 설정(기간·조건·기준 필드·집계 종류)이 그대로 들어간다.
         *     조건은 검색과 같은 DSL이고, 집계는 선택 위젯이므로 IR 노드로 보낸다.
         *
         */
        StatsRequestDsl: {
            aggregation: components["schemas"]["AggregationSpec"];
            /** @description 필터 DSL. 생략하면 조건 없음. */
            dsl?: string;
            engine?: components["schemas"]["EngineName"];
            time_range: components["schemas"]["TimeRange"];
        };
        /** 통계 요청 — IR 직접 전달 */
        StatsRequestIr: {
            engine?: components["schemas"]["EngineName"];
            ir: components["schemas"]["AggregationIr"];
        };
        /** 통계 응답 */
        StatsResponse: {
            meta: components["schemas"]["StatsMeta"];
            result: components["schemas"]["StatsResult"];
        };
        /**
         * 집계 결과 표
         * @description 집계 종류와 무관하게 표 하나다. 컬럼 이름 규칙은 `spec/ir/README.md` §5가 정한다.
         *
         *     - 차원 컬럼 이름 = 필드 이름
         *     - 시계열 버킷 컬럼 이름 = `bucket_start` (RFC 3339 UTC)
         *     - 지표 컬럼 이름 = `metric.alias` 또는 기본 이름(`count`, `sum_bytes`, `distinct_src_ip`, S7부터 `min_event_time`, `max_rate`, `avg_cpu_usage`)
         *     - `min`·`max`·`avg` 칸은 그룹 안에 필드 값이 하나도 없으면 `null`이다. `avg`의 `type`은 `double`, `min`·`max`는 필드 타입(`timestamp`는 RFC 3339 UTC 문자열) — `spec/ir/README.md` §3.2
         *
         *     **비어 있는 시계열 버킷은 행으로 오지 않는다.** 0으로 채우는 일은 화면이 한다.
         *
         */
        StatsResult: {
            columns: components["schemas"]["StatsColumn"][];
            /** @description 행마다 `columns`와 같은 길이의 값 배열. 값은 스칼라 또는 `null`. */
            rows: unknown[][];
        };
        /**
         * 시간 범위
         * @description 반열린 구간 `[from, to)`. **생략할 수 없다** (docs/architecture.md §5.2).
         *     spec/ir/common.schema.json의 `TimeRange`와 같은 모양이다.
         *     v0는 절대 시각만 받는다. 상대 시각은 클라이언트가 풀어서 보낸다.
         *
         */
        TimeRange: {
            /**
             * @default event_time
             * @enum {string}
             */
            field?: "event_time" | "recv_time";
            from: components["schemas"]["Timestamp"];
            to: components["schemas"]["Timestamp"];
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        /** 값 후보 하나 */
        ValueSuggestion: {
            /** @description `covered` 구간의 건수 */
            count: number;
            /** @description 사전 라벨(코드값 필드만). 화면은 이것을 보인다 */
            label?: string;
            /** @description DSL에 넣을 값(코드값이면 코드). 화면이 DSL 따옴표 규칙(§4.2)대로 감싼다 */
            value: string | number | boolean;
        };
        /** 값 자동완성 요청 */
        ValueSuggestRequest: {
            /**
             * @description 지금 검색창의 다른 조건. 빈 글은 조건 없음
             * @default
             */
            dsl?: string;
            engine?: components["schemas"]["EngineName"];
            field: components["schemas"]["FieldName"];
            /** @default 10 */
            limit?: number;
            /**
             * @description 지금까지 친 값 글(따옴표를 푼 것). 빈 글이면 거르지 않는다
             * @default
             */
            prefix?: string;
            time_range: components["schemas"]["TimeRange"];
        };
        /** 값 자동완성 응답 */
        ValueSuggestResponse: {
            /** @description 상한에 닿지 않고 다 봤다 */
            complete: boolean;
            /** @description 실제로 센 구간(요청 끝에서 최대 24시간) */
            covered: components["schemas"]["TimeRange"];
            field: components["schemas"]["FieldName"];
            /**
             * @description 롤업으로 셌다
             * @default false
             */
            from_rollup?: boolean;
            /**
             * @description `complete: false`인 이유. 다 봤으면 `null`
             * @enum {string|null}
             */
            reason: "timeout" | "scan_limit" | "prefix_sampled" | "not_aggregatable" | null;
            values: components["schemas"]["ValueSuggestion"][];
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
        /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
        IfNoneMatch: string;
        Limit: number;
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
    };
    requestBodies: never;
    headers: {
        /** @description 응답 본문의 버전을 나타내는 불투명 값 (RFC 9110 §8.8.3). 클라이언트는 해석하지 않고
         *     `If-None-Match`로 돌려보낸다.
         *      */
        ETag: string;
        /** @description 요청 추적 ID. 요청에 있으면 그대로, 없으면 서버가 만들어 돌려준다. */
        XRequestId: string;
    };
    pathItems: never;
}
export type $defs = Record<string, never>;
export interface operations {
    listDictionaries: {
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
            /** @description 사전 목록 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DictionaryListResponse"];
                };
            };
            304: components["responses"]["NotModified"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    getDictionary: {
        parameters: {
            query?: never;
            header?: {
                /** @description 앞서 받은 `ETag`. 같으면 서버는 본문 없이 `304`를 준다 (RFC 9110 §13.1.2). */
                "If-None-Match"?: components["parameters"]["IfNoneMatch"];
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                /** @description 사전 이름. `FieldDescriptor.label_dictionary`의 값이다. */
                name: components["schemas"]["DictionaryName"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 사전 항목 전체 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Dictionary"];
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
    listLogDeviceTypes: {
        parameters: {
            query: {
                /** @description 범위 시작(포함). RFC 3339 UTC. */
                from: components["schemas"]["Timestamp"];
                /** @description 장비 관리에 등록된 장비의 유형만 남긴다(교집합). 장비 관리가 없으면(`registry: none`) 무시한다.
                 *     **초안**(O10).
                 *      */
                registered_only?: boolean;
                /** @description 범위 끝(제외). RFC 3339 UTC. `from`보다 커야 한다. */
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
            /** @description 로그가 있는 장비 유형과 건수 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["DeviceTypePresenceResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createLogExport: {
        parameters: {
            query?: never;
            header?: {
                /** @description 같은 키로 두 번 요청하면 **작업이 하나만 생긴다**(ADR-0007 §결정 4).
                 *     화면이 단추 두 번 눌림을 막는 용도다.
                 *      */
                "Idempotency-Key"?: string;
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["LogExportRequest"];
            };
        };
        responses: {
            /** @description 작업을 만들었다 */
            202: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Job"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description 내보낼 수 없다. `code`로 가른다.
             *
             *     | `code` | 뜻 |
             *     |---|---|
             *     | `logs.export.too-large` | 추정 크기가 1 GiB를 넘는다. `Problem`의 확장에 `estimated_bytes`·`limit_bytes` |
             *     | `logs.export.out-of-retention` | 요청 기간 **전체**가 보관 기간 밖이다(일부면 자른다) |
             *     | `logs.export.unsupported-target` | 모르는 대상, 또는 아직 실행하지 않는 대상(MVP는 `search`만 — 위 "대상") |
             *      */
            422: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    downloadLogExport: {
        parameters: {
            query?: never;
            header?: never;
            path: {
                jobId: components["schemas"]["JobId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 결과 파일 */
            200: {
                headers: {
                    /** @description 파일 이름. 질의 조건과 시각을 담는다 */
                    "Content-Disposition"?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/octet-stream": string;
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            /** @description 아직 끝나지 않았다 (`logs.export.not-ready`) */
            409: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            /** @description 보관 기간(7일)이 지나 파일이 없다 (`logs.export.expired`) */
            410: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    estimateLogExport: {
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
                "application/json": components["schemas"]["LogExportRequest"];
            };
        };
        responses: {
            /** @description 어림 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["LogExportEstimate"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            /** @description 기간 전체가 보관 기간 밖이다(`logs.export.out-of-retention`) 또는 모르는 대상·아직 실행하지 않는 대상(`logs.export.unsupported-target` — MVP는 `search`만) */
            422: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listLogFields: {
        parameters: {
            query?: {
                /** @description 카테고리로 좁힌다 (traffic, threat, ddos, auth_vpn, file_malware, system, metrics, event). */
                category?: string;
                cursor?: components["parameters"]["Cursor"];
                /** @description 장비 종류 코드로 좁힌다. 값 사전은 A 흐름이 소유한다. */
                device_type?: number;
                limit?: components["parameters"]["Limit"];
                /** @description 로그 종류(모듈) 코드로 좁힌다. */
                module_id?: number;
                /** @description 이름·별칭 접두어로 좁힌다. */
                q?: string;
                /** @description 공통 모델 3계층 중 하나로 좁힌다 (docs/architecture.md §4.2). */
                tier?: "common" | "category" | "device";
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
            /** @description 필드 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["FieldListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    getSearchPreset: {
        parameters: {
            query?: {
                /** @description 카테고리 이름 (`/api/v1/logs/fields`의 `category`와 같은 값 공간). */
                category?: string;
                /** @description 장비 유형 코드 (`device_type` 사전). */
                device_type?: number;
                /** @description 로그 종류(모듈) 코드 (`module_id` 사전). */
                module_id?: number;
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
            /** @description 고른 프리셋 */
            200: {
                headers: {
                    ETag: components["headers"]["ETag"];
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SearchPreset"];
                };
            };
            304: components["responses"]["NotModified"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    listSavedSearches: {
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
            /** @description 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SavedSearchList"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    createSavedSearch: {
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
                "application/json": components["schemas"]["SavedSearchInput"];
            };
        };
        responses: {
            /** @description 저장했다 */
            201: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SavedSearch"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            /** @description 저장 상한을 넘었다(`data.query.saved-search-limit`) */
            422: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    updateSavedSearch: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                savedSearchId: components["schemas"]["SavedSearchId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["SavedSearchInput"];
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
                    "application/json": components["schemas"]["SavedSearch"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            413: components["responses"]["PayloadTooLarge"];
            /** @description 공유로 바꾸면 테넌트 공유 상한을 넘는다(`data.query.saved-search-limit`) */
            422: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    deleteSavedSearch: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                savedSearchId: components["schemas"]["SavedSearchId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지웠다 */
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
    searchLogs: {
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
                "application/json": components["schemas"]["SearchRequest"];
            };
        };
        responses: {
            /** @description 검색 결과 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["SearchResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            429: components["responses"]["TooManyRequests"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    suggestLogValues: {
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
                "application/json": components["schemas"]["ValueSuggestRequest"];
            };
        };
        responses: {
            /** @description 값 후보 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ValueSuggestResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    compareEngines: {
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
                "application/json": components["schemas"]["CompareRequest"];
            };
        };
        responses: {
            /** @description 엔진별 실행 결과와 일치 여부 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["CompareResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            500: components["responses"]["InternalError"];
        };
    };
    parseQueryDsl: {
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
                "application/json": components["schemas"]["QueryParseRequest"];
            };
        };
        responses: {
            /** @description 바꾼 IR 필터 노드 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["QueryParseResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            500: components["responses"]["InternalError"];
        };
    };
    queryStats: {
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
                "application/json": components["schemas"]["StatsRequest"];
            };
        };
        responses: {
            /** @description 집계 결과 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["StatsResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
            429: components["responses"]["TooManyRequests"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
}
