# 검색 DSL (v1)

> **이 문서가 검색 DSL 문법의 계약이다** (S17). 검색창에 사람이 입력하는 필터 문자열 → 필터 IR([`spec/ir`](../ir/README.md)).
> 읽는 쪽: server `data-query` `DslParser`(H), 목 서버 `web/mock-server/src/dsl.ts`(J), 콘솔 검색창의 강조·도움말(J).
> v0 문법은 H1이 server `services/server/data-query/README.md` §1에 적었다. v1은 그것을 이리 옮기고 S15의 무늬 연산(`ends_with`·`wildcard`·`regex`)을
> 쓸 수 있게 넓힌다. v0에서 뜻이 바뀐 것은 §7에 모았다.

| 항목 | 값 |
|---|---|
| 판 | v1 (2026-12-11, S17) |
| 요청 | `spec/openapi/data-query.yaml` `SearchRequestDsl.dsl`·`StatsRequestDsl.dsl` (8,192자 상한) |
| 출력 | `spec/ir/filter.schema.json`의 필터 노드 |
| 오류 | RFC 9457 Problem, `errors[]`에 `line`·`column`(§6) |

`dsl`은 **필터 조건만** 담는다. 시간 범위·정렬·페이징·투영은 요청의 바깥 필드다. 빈 문자열(공백만 있는 것도)은 **조건 없음**이다.

---

## 1. 문법

```
filter      := or
or          := and ( "OR" and )*
and         := not ( "AND" not )*
not         := "NOT" not | primary
primary     := "(" or ")" | predicate
predicate   := field cmp value
             | field "IN" "(" value ( "," value )* ")"
             | field ":" ( range | value | shorthand )
             | field textop text
             | field "~" regex_lit
             | "_exists_" ":" field
cmp         := "=" | "!=" | "<" | "<=" | ">" | ">="
textop      := "contains" | "starts_with" | "ends_with" | "wildcard" | "regex"
range       := ( "[" | "{" ) bound "TO" bound ( "]" | "}" )
bound       := value | "*"
value       := term | quoted
text        := term | quoted
shorthand   := term 가운데 '*' 또는 '?'가 있는 것 (§3.1 분류표)
regex_lit   := "/" ( 글자 | "\/" | "\" 글자 )* "/"        — '~' 바로 뒤(공백 허용)에서만
term        := 따옴표 없는 낱말: 공백과 ( ) [ ] { } : , = < > ! " ' \ ~ 를 뺀 글자 1개 이상
quoted      := '"' … '"' | "'" … "'"                       — §4
```

- `AND`가 `OR`보다 강하게 묶는다. `a AND b OR c` = `(a AND b) OR c`.
- 키워드(`AND`·`OR`·`NOT`·`IN`·`TO`)와 `textop`은 **대소문자를 가리지 않는다**. 좌변이 있는 자리의 우변은 값이므로 `action = AND`처럼 키워드도 값이 된다.
- **묶음 연산자를 생략할 수 없다.** `action = deny dst_port = 445`는 오류(암묵적 AND 없음) — 빠뜨린 조건이 조용히 다른 뜻이 되지 않게.
- 필드 없는 맨 낱말(전체 검색)은 없다. 좌변 필드가 반드시 있어야 한다(원문 자유 검색은 IR §10 I12, 나중 결정).

## 2. 값과 타입

DSL에는 타입 표기가 없고 IR 리터럴은 타입이 있다. 그래서 **좌변 필드의 선언 타입**으로 우변을 읽는다(필드 목록 = server
`GET /api/v1/logs/fields`, 생성물 `field-index.json`).

| 필드 타입 | 쓰는 법 | 예 |
|---|---|---|
| `string` | 맨 낱말 또는 따옴표 | `action = deny`, `policy = "wan to dmz"` |
| `int32`·`int64` | 정수 | `dst_port = 445` |
| `double` | 소수 | `<double 필드> >= 0.5` |
| `bool` | `true`·`false` | |
| `ip` | IPv4·IPv6 표기. IPv6는 `:` 때문에 따옴표 | `src_ip = 203.0.113.45`, `src_ip = "2001:db8::1"` |
| `country` | ISO 3166-1 alpha-2 대문자 2자 | `src_country = CN` |
| `timestamp` | RFC 3339 UTC, 따옴표 | `event_time >= "2026-11-30T23:00:00Z"` |

타입이 둘 이상인 이름(모듈마다 장비 고유 칸 타입이 다를 때)은 `types` 순서로 읽어 **처음 맞는** 타입을 쓴다. 맞는 것이 없으면
`field-type-mismatch`. 이름 풀기(DNS)는 하지 않는다.

## 3. 문자열 부분 일치와 무늬

모든 문자열 연산은 **문자열 필드에만** 쓴다(아니면 `field-type-mismatch`). DSL이 만드는 노드는 모두 `case_sensitive: false`다
(대소문자 규칙 = IR 3.6·3.47 — 무늬 연산은 ASCII만 접는다). 대소문자를 가리는 표기는 v1에 없다(§8).

### 3.1 `:` 뒤 따옴표 없는 낱말 — 짧은 표기 (Lucene과 같은 모양)

| 낱말 모양 (`?` 없음이 먼저) | 예 | IR |
|---|---|---|
| `*` 하나 | `user : *` | `exists` |
| `*`가 끝에만 | `url : login*` | `starts_with` `login` |
| `*`가 앞뒤에만 | `url : *login*` | `contains` `login` |
| `*`가 앞에만 | `file_name : *.exe` | **`ends_with`** `.exe` (v1) |
| 그 밖 — `*`가 가운데, 또는 `?`가 하나라도 | `signature : EXPLOIT*SMB*`, `host : web-??` | **`wildcard`** 무늬 = 낱말 그대로 (v1) |
| `*`만 둘 이상 (`**`) | `url : **` | 오류 — 존재는 `url : *` |
| `*`·`?` 없음 | `action : deny` | `eq` (`=`와 같다) |

- `*` = 코드 포인트 0개 이상, `?` = 코드 포인트 하나. `wildcard`는 **값 전체**에 맞춘다(IR 3.43) — 부분 일치는 무늬에 `*`를 적는다.
- 따옴표 없는 낱말에는 `\`를 쓸 수 없다. 글자 그대로의 `*`·`?`가 든 무늬는 §3.2의 `wildcard` 연산자에 따옴표로 쓴다.
- **따옴표 값은 짧은 표기가 아니다.** `url : "*login*"`은 글자 그대로의 별표를 찾는 `eq`다.
- 짧은 표기는 `:` 뒤에서만이다. `=`·`!=` 뒤의 맨 `*`는 오류, `?`는 글자다(`code = a?b`는 `eq "a?b"`).

### 3.2 연산자 표기

| 표기 | IR | 우변 |
|---|---|---|
| `url contains login` · `url contains "login page"` | `contains` | 글자 그대로 |
| `url starts_with /admin` | `starts_with` | 글자 그대로 |
| `file_name ends_with .exe` | `ends_with` (v1) | 글자 그대로 |
| `signature wildcard "ET * SMB?"` | `wildcard` (v1) | 무늬(IR 3.44) |
| `signature regex "ET (SCAN\|POLICY) .*"` | `regex` (v1) | 무늬(IR 3.45) |
| `signature ~ /ET (SCAN\|POLICY) .*/` | `regex` (v1) | 무늬, `/…/` 글(§4.3) |

- `contains`·`starts_with`·`ends_with`의 우변은 **글자를 해석하지 않는다**(`*`·`?`도 글자). 길이 1~1,024자(IR `Match.value`).
- `wildcard`·`regex`의 우변은 **IR 무늬 그대로**다 — 따옴표를 먼저 풀고(§4.2) 남은 글이 `pattern`이다. 길이 1~256 코드 포인트, 문법은
  IR 3.44(와일드카드 이스케이프 `\*` `\?` `\\`)·3.45(정규식 부분 문법).
- 정규식은 `/…/` 글로 쓰는 편이 쉽다(역슬래시를 두 번 쓰지 않는다): `host ~ /web[0-9]+\.lab/` = `host regex "web[0-9]+\\.lab"`.

### 3.3 왜 `field : /regex/`가 아니고 `field ~ /regex/`인가

Lucene은 `field:/regex/`다. 그러나 `/`로 시작하는 URL 경로가 맨 낱말로 흔히 쓰인다(`url : /login*` = `starts_with "/login"`,
v0부터). `:` 뒤 `/…/`를 정규식으로 바꾸면 그 질의들이 조용히 다른 뜻이 된다. 그래서 정규식에는 v0에서 쓰이지 않던 `~`를
쓴다(`~`는 v0에서 맨 낱말 글자였지만 연산자 자리에는 올 수 없었다 — §7). `field:/…/`는 v0 뜻(맨 낱말 `eq`·짧은 표기) 그대로다.

## 4. 글자와 이스케이프

### 4.1 따옴표 없는 낱말

공백과 `( ) [ ] { } : , = < > ! " ' \ ~`를 뺀 글자. `\`는 오류("역슬래시는 따옴표 안에서만"). 이 글자들이 든 값은 따옴표로 감싼다.

### 4.2 따옴표 (`"…"`, `'…'`)

- `\` 다음 한 글자를 그대로 넣는다(`\"` → `"`, `\\` → `\`, `\x` → `x`). 줄바꿈은 넣을 수 없다. 닫히지 않으면 오류(여는 따옴표 위치).
- 따옴표 안에서는 `*`·`?`를 해석하지 않는다(짧은 표기가 아니다). 단 `wildcard`·`regex` 연산자의 우변이면 따옴표를 푼 글이 **무늬**다 —
  그래서 무늬의 역슬래시는 따옴표 안에서 두 번 쓴다:

| 찾는 것 | 쓰는 법 | 무늬 |
|---|---|---|
| `report*.pdf`로 시작해 아무거나 (`*`는 와일드카드) | `file_name wildcard "report*.pdf*"` | `report*.pdf*` |
| 글자 `*`가 든 `a*b` | `file_name wildcard "a\\*b"` | `a\*b` |
| 점 하나(정규식) | `host regex "web\\.lab"` 또는 `host ~ /web\.lab/` | `web\.lab` |

### 4.3 정규식 글 (`/…/`)

`~` 바로 뒤(공백 허용)에서만 읽는다. 닫는 `/`까지가 무늬이고 **역슬래시를 풀지 않는다** — `\/`만 `/` 하나가 되고, 그 밖의 `\x`는
두 글자 그대로 무늬에 들어간다(`\.`·`\d`는 3.45 문법이 판단). 줄바꿈은 넣을 수 없다. 닫히지 않으면 오류(여는 `/` 위치).

## 5. 상한 (신뢰 경계)

| 상한 | 값 | 넘으면 |
|---|---|---|
| DSL 길이 | 8,192자 | `dsl-parse-error` |
| 필터 깊이·노드 수 | server `QueryLimits` (IR 4.13) | `query-too-complex` |
| `IN` 값 | 4,096개 | `dsl-parse-error` |
| 무늬 길이 | 1~256 코드 포인트 | `dsl-parse-error` |
| 무늬 상한 (반복 `{n,m}` m ≤ 100, 묶음 깊이 8, `\|` 31, 수량자 32, `*` 16) | IR 4.19 | `query-too-complex` |
| 질의 하나의 `wildcard`·`regex` 노드 | 8개 (짧은 표기에서 나온 것 포함) | `query-too-complex` |

DSL 파서는 무늬 문법·상한을 **IR 검사기와 같은 규칙**(IR 4.18·4.19)으로 먼저 본다 — 오류 위치를 DSL 글의 열로 줄 수 있게.
정규식은 선형 시간 실행기만 쓴다(IR 3.48, 역추적 금지).

## 6. 오류

RFC 9457 Problem. `errors[]` 한 항목 = `{ line, column, reason, snippet }`(snippet은 입력에서 온 발췌, 제어문자 제거·256자).

- `line`·`column`은 1부터. `column`은 줄 안의 **UTF-16 코드 단위** 위치다(브라우저 문자열 색인 + 1과 같다 — 검색창이 그대로 가리킨다).
- **무늬 오류의 열은 DSL 글 안의 그 글자다.** 맨 낱말·`/…/` 글은 무늬 글자와 DSL 글자가 한 줄로 맞고, 따옴표 글은 이스케이프를 푼
  글자를 원래 자리로 되짚는다(`"a\\*b"`의 무늬 `\`는 첫 `\`의 열). `reason`에 무늬 안 위치(코드 포인트 번호, IR 4.18)도 적는다.

| 상황 | 문제 유형 | 열 |
|---|---|---|
| 문법 오류 (빠진 연산자·값, 괄호, 따옴표·`/…/` 안 닫힘, `~` 뒤에 `/` 없음, `**`) | `data.query.dsl-parse-error` | 그 토큰(닫힘 오류는 여는 글자) |
| 모르는 필드 | `data.query.unknown-field` | 필드 이름 |
| 연산·값이 필드 타입과 안 맞음 (문자열 아닌 필드에 무늬 등) | `data.query.field-type-mismatch` | 연산자 또는 값 |
| 무늬 문법 (IR 3.44·3.45 — 짝 없는 `(`·`[`, 3.45 밖 문법 `\d`·`(?=`, 와일드카드의 다른 이스케이프 등) | `data.query.invalid-pattern` | 어긋난 글자. 무늬 끝에서야 아는 오류(닫히지 않은 `(`·`[`)는 마지막 글자 바로 뒤 |
| 깊이·노드 수 상한, 무늬 노드 9개째 | `data.query.query-too-complex` | 넘긴 토큰 |
| 무늬 안 상한(반복·묶음 깊이·가지·수량자·`*`) | `data.query.query-too-complex` | 넘긴 글자(무늬 오류와 같은 규칙) |

예 (화살표 = `column`):

```
signature ~ /ET (SCAN
            ^ 13: 정규식 글이 닫히지 않았다           (dsl-parse-error, 여는 '/' 13열)
signature ~ /ET (SCAN/
                     ^ 22: 무늬 끝: 닫히지 않은 `(`      (invalid-pattern — 글은 닫혔고 무늬가 틀렸다. 닫는 '/' 자리)
signature ~ /ET (SCAN|POLICY/
                            ^ 29: 무늬 끝: 닫히지 않은 `(`      (invalid-pattern — 무늬 끝에서 안 오류는 마지막 글자 바로 뒤)
signature ~ /ET \d+/
                ^ 17: 무늬 4번째 글자: \ 뒤에는 메타 글자만 온다   (invalid-pattern)
file_name : **
            ^ 13: 와일드카드만으로는 조건이 아니다. 존재는 'file_name : *'
dst_port ends_with 45
         ^ 10: dst_port은(는) int32 필드다. 부분 일치는 문자열 필드에만   (field-type-mismatch)
```

## 7. v0에서 바뀐 것

| 입력 | v0 | v1 | 이유 |
|---|---|---|---|
| `f : *suf` | 오류(접미 일치 없음) | `ends_with` | IR에 `ends_with`가 생겼다(S15) |
| `f : lo*in`, `f : *a*b*` | 오류(가운데 `*`) | `wildcard` | IR에 `wildcard`가 생겼다 |
| `f : a?c` | `eq "a?c"` (`?`는 글자) | `wildcard "a?c"` | Lucene과 같은 뜻(§1.4 "겹치는 것은 같은 뜻으로"). 글자 `?`는 `f = a?c` 또는 `f : "a?c"` |
| `f = ~x`, `f : x~` 등 맨 낱말 안 `~` | 글자 | 오류 — 따옴표로 감싼다 | `~`가 정규식 연산자가 됐다 |
| `f ends_with x`, `f wildcard x`, `f regex x`, `f ~ /x/` | 오류(모르는 연산자) | 새 연산 | |

나머지(비교·`IN`·범위·`_exists_`·`contains`·`starts_with`·짧은 표기 `pre*`·`*mid*`·`*`)는 v0 그대로다.

## 8. Lucene·Kibana 표기와 겹치는 범위

겹치는 것은 같은 뜻으로 받고, 없는 것은 비슷한 것으로 바꾸지 않고 **오류로 거절**한다(두 저장소 비교가 "못 해서 빨랐던" 경우에 오염되지 않게).

| 표기 | Lucene | v1 |
|---|---|---|
| `field:value`, `AND`·`OR`·`NOT`·괄호 | 같음 | 같음 |
| `field:[a TO b]`·`{a TO b}`·`[a TO *]` | 범위 | 같음 |
| `_exists_:field`, `field:*` | 존재 | 같음 |
| `field:pre*`·`field:*mid*`·`field:*suf` | 와일드카드 | 같음(`starts_with`·`contains`·`ends_with`) |
| `field:te?t`·`field:a*b` | 와일드카드 | 같음(`wildcard`, 값 전체) |
| `field:/regex/` | 정규식 | **다름** — v1은 `field ~ /regex/` (§3.3). `field:/x/`는 맨 낱말 |
| 대소문자를 가리는 무늬 | 분석기에 따라 | 없음. 늘 `case_sensitive: false` (필요해지면 표기를 더한다) |
| `+term`·`-term` | 필수·제외 | 없음. `AND`·`NOT` |
| `term~2`·`"a b"~5`·`^2` | 편집거리·근접·가중치 | 없음 |
| 필드 없는 맨 낱말, 암묵적 묶음 | `_all`·기본 연산자 | 없음(오류) |

## 9. 화면(J)에 넘기는 것

검색창 강조·도움말이 이 문서만 보고 만들 수 있게 토큰 종류를 적는다.

| 강조 종류 | 토큰 |
|---|---|
| 키워드 | `AND` `OR` `NOT` `IN` `TO` |
| 연산자 | `=` `!=` `<` `<=` `>` `>=` `:` `~` 와 `contains` `starts_with` `ends_with` `wildcard` `regex` |
| 필드 | 연산자 앞 낱말, `_exists_ :` 뒤 낱말 |
| 문자열 | 따옴표 글 |
| 무늬 | `:` 뒤 `*`·`?` 든 낱말(짧은 표기), `wildcard`·`regex` 우변, `/…/` 글 |
| 범위 괄호 | `[` `]` `{` `}` |

목 서버 `dsl.ts`는 v0의 `*` 짧은 표기(앞뒤·뒤)만 안다 — v1 분류표(§3.1)·연산자(§3.2)·`~ /…/`·오류 열(§6)에 맞춘다.
콘솔이 IR을 DSL로 되돌릴 때(`content/drilldown.ts` `irToDsl`)는 문자열 연산을 연산자 표기로 쓴다 — `field contains "…"`,
`field wildcard "…"`(무늬의 `\`·`"`는 따옴표 규칙 §4.2대로 앞에 `\`). 짧은 표기·`/…/`는 사람이 칠 때만 쓴다(값이 구조를 바꾸지 않게).

## 10. 판 규칙과 미결정

- 판은 이 문서 머리의 `판`이다. 같은 판 안에서는 **새 표기 추가만** 한다(ADR-0008).
- **v1은 v0에서 뜻이 바뀐 입력이 둘 있다**(§7: `:` 뒤 `?`, 맨 낱말 안 `~`). 둘 다 v0에서 쓰는 질의가 거의 없고(콘텐츠 팩·검색 프리셋에 없음),
  Lucene과 뜻을 맞추는 쪽으로만 바꿨다. 앞으로 뜻을 바꾸는 변경은 판을 올리고 §7에 적는다.

| # | 미결정 | 지금 |
|---|---|---|
| D1 | 대소문자를 가리는 표기(예: 연산자 뒤 `/…/c`, `contains_cs`) | 없음. 모든 문자열 연산 `case_sensitive: false` |
| D2 | 원문 자유 검색(필드 없는 맨 낱말) | 없음 — IR §10 I12 |
| D3 | 짧은 표기의 글자 `*`·`?` 이스케이프(Lucene `\*`) | 없음 — 연산자 표기 `wildcard "a\\*b"` |

