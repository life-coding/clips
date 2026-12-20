# S11-IA: spec — 보안 관제 탭·Dashboard 보기 고르개·제자리 누르기 모델, 목록 칸 차원 금지

- 흐름: 기반(spec)
- 브랜치: `spec/s11-ia-interaction`
- 상태: 완료(PR 리뷰 대기, 2026-12-10)
- 입력: [security-content-v2.md](../../spec/security-content-v2.md) **확정 v1** §4.13·§5.1(SC2-R10~R14)·§5.2(SC2-N5~N7)·§6.2 S11 ⑫~⑯, 결정 SC2-D15~D21,
  짝 문서 [security-boards-design.md](../../ui/security-boards-design.md) **확정 v1** §1~§2, [navigation.md](../../ui/navigation.md) 보안 화면 정보 구조,
  [H15](H15.md) 남은 문제 1(lead 결정 (a))
- 선행: S10(#167), S8(#161), H15(#172)
- 후행: **H16 → A18**, J16 (아래 "다음 작업이 할 것"). S11 나머지(화면 계산 ①~⑪)는 따로

## 목표

1. 확정된 정보 구조(SC2-D15~D18)와 누르기 모델(SC2-D19~D21)을 콘텐츠 형식 v0에 **추가만**으로 넣는다.
2. 펼친 응답(content.yaml)에 보기·알약 적용 필드·누르기·개체 사전을 **선택 속성**으로 더한다.
3. IR 규칙: 목록 필드는 필터에만(H15 남은 문제 1 (a)).
4. lead 추가: content.yaml 장비 상태 원천 `limit` 상한 100 → 1000(J14가 찾은 어긋남, 형식·README §4.13과 맞춤).

## 담당 디렉터리

- `spec/content/`(스키마 4개, README.md, examples/), `spec/openapi/content.yaml`, `spec/ir/`(README.md, sources.json), `spec/interfaces/query-engine.md`(§5.6 한 줄), `spec/verify/`
- 이 문서
- **CI를 위한 최소 변경(담당 밖):** `schema/generator/src/test/.../ContentPackTest.java` — 예제 화면 수 기대값 4 → 6(새 예제 `monitor.security`·`entity.ip`) 한 줄.
  생성기 본체(`ContentPack.java`)는 고치지 않았다 — 새 칸을 모른 척 통과시킨다(V16~V20은 A 후속).

## 완료 기준

- [x] 화면 `presentation`(`page`·`tabs`·`selector`·`drawer`), `views[]`(통합 1 + 장비 유형, `device_types`, `order`, `refresh_s`, `badge`, `layout`), 자리 `global` — board.schema.json, README §4.16
- [x] 위젯 `group`(`integrated`·`device_type`·`any`) — README §4.17
- [x] 드릴다운 `default`·`actions`(`filter`·`exclude`·`peek`·`search`·`open`·`time_zoom`·`expand`), 대상 `view`, 옛 `target` 하위 호환 — README §4.18
- [x] 개체 사전 `entities`(constants.json), `drawer` 화면 규칙, 조사·전체 화면 — README §4.19
- [x] 필터 알약(범위 지금 보기 / 📌 모든 보기, 적용 필드, `≠` = `not`), §4.2 7·8번(끝에 더함), 주소 `tab`·`view`·`f`·`peek`·`entity`·`v` — README §4.4·§4.20
- [x] content.yaml: `Board.presentation`·`views`·`filter_fields`, `BoardView`·`ViewBadge`·`FilterField`, `LayoutItem.global`·`filter_fields`, `Widget.group`·`interaction`, 대상 `view`, `GET /api/v1/content/entities`, `widgets` 상한 32 → 128. **옛 필수 목록은 그대로**(H14 server 응답이 계속 유효 — `ContentApiTest` 통과)
- [x] IR §4 4.15(목록 필드는 필터·검색 `fields`에만), §3 3.16 고침, sources.json `filter_only`, query-engine.md §5.6
- [x] content.yaml 장비 상태 `limit` ≤ 1000
- [x] `go test`·`go vet`·`golangci-lint ./spec/verify/...`, `./gradlew :schema:generator:test`, `:services:server:app-visibility-search:test`

## 결과

### 1. 콘텐츠 형식 (v0 그대로 — 모두 선택 칸 추가)

| 칸 | 자리 | 뜻 |
|---|---|---|
| `presentation` | 화면 | `page`(기본, v1) · `tabs`(Monitor 보안 관제) · `selector`(Dashboard) · `drawer`(개체 옆 패널). `tabs`·`selector`는 `views` 필수·화면 `layout` 없음, 그 밖은 반대(스키마 `if`) |
| `views[]` | 화면 | `id`(주소 `tab=`/`view=`), `label`, `group`(`integrated`·`device_type`), `device_types`(유형 보기 필수, 이름 여럿 가능 — IPS 보기 = IPS+NGFW), `order`, `refresh_s`, `badge`, `layout` |
| `badge` | 보기 | `stat` 위젯 하나의 값 + `tone`(critical·warning·info) + `range`(예 15m) + `refresh_s`(기본 30, ≥5). 0·없음이면 안 그림 |
| `global` | 배치 자리 | 유형 보기에서도 유형 거르기를 붙이지 않음(상태 띠 — SC2-D17 (c)) |
| `group` | 위젯 | 갈래 꼬리표. 없으면 `scope.device_type`으로 읽음 |
| `default`·`actions` | 드릴다운 | 누르기 동작. `target`은 계속 필수 = 이동(`open`·`search`)의 목적지 |
| `view` | 드릴다운 대상(화면) | `tabs`·`selector` 화면의 보기(D10 → `monitor.security` + `firewall`) |
| `entities` | constants.json | 개체 종류 → `type`·`fields`·`drawer`·`page`·`order` |

예제: `monitor.security`(tabs, 보기 3, IPS 보기 `badge`), `dashboard.overview`(selector로 옮김, 상태 띠 `global`), `entity.ip`(drawer),
위젯 10개에 `group`, 5개에 `actions`(표 = filter·exclude·peek·search·open, 타일 = 상수 `conditions`, 시계열 = time_zoom, 검색 행 = expand),
D10 `routes`가 보기로 간다. `analysis.target`은 그대로이고 개체 ip의 `page`다.

### 2. content.yaml

새 칸은 모두 **선택**. `tabs`·`selector` 화면의 `layout`(필수, 옛 칸)은 기본 보기(통합)의 배치를 그대로 담는다 — 보기를 모르는 J14도 통합 보기를 그린다.
`Widget.drilldown`은 그대로 두고 이동 목적지로 읽는다. `interaction.defaults`는 누르는 곳(값·버킷·타일·행)마다 기본 동작을 server가 계산해 준다.

### 3. IR 4.15

목록 필드(`string[]`·`int64[]` — 레코드 `capec`·`cwe`·`mitre_attack`, 원천 `attacks`의 `attack_phases`)는 차원·검색 정렬 키·지표 필드로 못 쓴다
(`field-type-mismatch`). 필터·검색 `fields`에는 쓴다. **v0 그대로** — 쓰는 질의가 없고(Go 검사가 IR 예제·콘텐츠 예제·실제 위젯·검색 프리셋 분할을 본다)
기본 엔진 ClickHouse는 이미 거절했다. 근거·버린 후보는 spec/ir/README.md §4 4.15 아래.

### 4. 검사 (spec/verify/s11ia_contract_test.go)

| 테스트 | 무엇 |
|---|---|
| `TestS11IASchemaShapes` | 화면 21경우(tabs/selector/drawer/page 모양, 보기·badge·global·drawer 제약), 위젯 15경우(동작 종류 — `new_tab`·`navigate`는 거절, 칸 섞임, 대상 `view`), 개체 사전 4경우 |
| `TestS11IAExamplesAgree` | V16~V19 견본: 통합 보기 하나·맨 앞, 보기 ID·순서 유일, 보기 유형 ⊆ 화면 유형, badge = stat, 통합 위젯은 유형 보기에 global로만, 동작 종류 유일·default ∈ actions, routes 보기 존재, 개체 필드 유일·drawer/page 화면 모양·인자 |
| `TestS11IAListFieldsFilterOnly` | sources.json 목록 타입 ⇔ `filter_only`, IR 예제·콘텐츠(예제+실제)·검색 프리셋 분할이 목록 필드를 차원·정렬·지표로 쓰지 않음 |
| `TestS11IAContentAPI` | 새 스키마·경로가 있고 옛 필수 목록이 그대로, 동작 enum = widget.schema.json |

```
go test -count=1 ./spec/verify/... ; go vet ./spec/verify/... ; golangci-lint run ./spec/verify/...   ok, 0 issues
./gradlew :schema:generator:test :services:server:app-visibility-search:test                          BUILD SUCCESSFUL
```

### 결정 (작업 중 — lead 확인 요청)

1. **동작 이름은 확정 문서를 따랐다: `open`(이동), 새 탭은 종류가 아님.** 작업 지시는 `navigate`·`new_tab`을 적었지만 확정 v1 명세 §6.2 ⑭·짝 문서 §2.7이
   `open`·`time_zoom`·`expand`이고, 짝 문서 §2.3·§2.4는 새 탭을 "이동하는 동작의 `Ctrl`/가운데 누르기·메뉴 항목"으로 둔다. 새 탭을 종류로 두면 "무엇을 새 탭에서"가
   빈다(이동 대상이 동작마다 다름). 스키마는 `navigate`·`new_tab`을 거절한다(테스트).
2. **`drilldown.target`은 계속 필수.** 이동 목적지로 뜻을 옮겨 하위 호환(옛 파일·옛 생성기 V7 그대로). 그래서 이번 PR은 생성기 본체를 고치지 않았다.
3. **묵시 동작.** `actions`가 없는 위젯도 누르면 거른다(SC2-R13을 옛 콘텐츠에도). 타일은 옛 `drilldown.filter`(상수·`eq`·`in`)를 알약 조건으로.
4. **보기는 배치를 따로 가진다**(보기마다 `layout`). Dashboard의 "공통 틀은 같은 자리에 남고 거른다"는 작성 규칙(같은 위젯을 같은 자리) + 유형 거르기로 표현 —
   자리 공유 칸을 두지 않았다(H·J가 보기 하나만 보면 되게).
5. **보기 `device_types`는 목록.** IPS 보기가 v1 monitor.ips처럼 NGFW의 IPS 기능 로그도 다루게. 숨김은 "목록 중 하나라도 등록 장비가 있으면 보임".
6. **알약은 필드 그대로만 붙는다**(같은 개체의 다른 필드로 넓히지 않음). 넓히기가 필요하면 화면 인자(§4.10)를 쓴다.
7. **IR 4.15는 레코드 목록 필드에도** 적용(원천 무관 IR 규칙). 지시가 "list-type fields"라 일반 규칙으로 읽었다. 원천 `attacks`만으로 좁히려면 4.15 한 줄과 검사 하나를 고치면 된다.

### 다음 작업이 할 것

- **H16 (server):** ① 보기 펼치기(`views`, 보기별 `enabled`·`disabled_reason` — 유형 목록 중 등록 장비, 통합 = 화면, `device_types` 코드, `refresh_s` 고르기에 보기 단계,
  `badge`(range·refresh 기본 30), 화면 `layout` = 첫 보기 배치) ② `LayoutItem.global`·`filter_fields`, `Board.filter_fields`(동작 필드 칸 + 개체 필드, 타입) ③ `Widget.group`(없으면 유도)·`interaction`
  (README §4.18 기본 동작 표·묵시 동작·타일 `conditions` 풀기·`peek.drawer`) ④ `GET /api/v1/content/entities` ⑤ IR 4.15를 `QueryValidator`에서 원천 무관하게(기준 구현·Lucene이 이제 거절, H15 남은 문제 1 닫힘)
  ⑥ 장비 상태 `limit` 1000까지 펼치기 확인
- **A18 (콘텐츠 + 생성기):** 생성기 V16~V20(README §5), 화면 옮기기(`monitor.firewall`·`ips`·`ddos` → `monitor.security` 보기 4개, `dashboard.overview` → selector 보기 4개),
  위젯 `group`·`actions`, 개체 사전 + 옆 패널 화면 5개(ip·zone·signature·attack·device), D10 `routes` → 보기. **H16 뒤에 합친다**(팩이 server 안에 함께 배포)
- **J16 (화면):** navigation.md 메뉴·옛 경로, 탭·고르개(숨김 + "＋ 다른 장비 유형", 머리 숫자, 보기별 장비 고르개 기억, 보이는 보기만 질의), 알약 줄(범위·📌·되돌리기·주소 `f`),
  누르기(`interaction`), 옆 패널(스택·주소 `peek`), 조사 화면, 키보드·`aria-live`(짝 문서 §2.6), SC2-N7 주소 상한

### 남은 문제

1. **Monitor 탭 머리 "!"(기준선 벗어남)** 은 `badge`가 숫자만이라 지금은 못 한다 — 기준선(S11 ②)이 생긴 뒤 `badge`에 조건 칸을 **추가**.
2. **알약 값의 표시 라벨**(코드값 → 이름)은 화면 사전(J)에 맡겼다. 장비 유형 알약(`device_type`)은 코드 리터럴이라 화면이 사전으로 이름을 보인다.
3. 생성기가 새 칸을 검사하지 않는 동안(A18 전) 실제 콘텐츠에 잘못된 보기·동작이 들어가도 Go 모양 검사만 잡는다 — A18이 V16~V20을 먼저 넣고 콘텐츠를 옮긴다.
