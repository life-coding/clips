# 검색 DSL (v1)

> **이 문서가 검색 DSL 문법의 계약이다** (S17). 검색창에 사람이 입력하는 필터 문자열 → 필터 IR([`spec/ir`](../ir/README.md)).
> 읽는 쪽: server `data-query` `DslParser`(H), 목 서버 `web/mock-server/src/dsl.ts`(J), 콘솔 검색창의 강조·도움말(J).
> v0 문법은 H1이 server `services/server/data-query/README.md` §1에 적었다. v1은 그것을 이리 옮기고 S15의 무늬 연산(`ends_with`·`wildcard`·`regex`)을
> 쓸 수 있게 넓힌다. v0에서 뜻이 바뀐 것은 §7에 모았다.

| 항목 | 값 |
|---|---|
| 판 | v1 (2026-12-11, S17) + 맨 값 추가 (2026-12-25, J42 — §11) |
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
primary     := "(" or ")" | predicate | bare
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
bare        := term | quoted                                — 뒤에 연산자가 오지 않는 낱말(§11, J42)
```

- `AND`가 `OR`보다 강하게 묶는다. `a AND b OR c` = `(a AND b) OR c`.
- 키워드(`AND`·`OR`·`NOT`·`IN`·`TO`)와 `textop`은 **대소문자를 가리지 않는다**. 좌변이 있는 자리의 우변은 값이므로 `action = AND`처럼 키워드도 값이 된다.
- **묶음 연산자를 생략할 수 없다.** `action = deny dst_port = 445`는 오류(암묵적 AND 없음) — 빠뜨린 조건이 조용히 다른 뜻이 되지 않게.
- **필드 없는 맨 값**(§11, J42): 낱말·따옴표 글 뒤에 연산자(`cmp`·`IN`·`:`·`textop`·`~`)가 오지 않으면 맨 값이다. 값의 **모양**(IP·대역·해시·메일·도메인·그 밖)으로
  후보 필드 묶음을 골라 OR로 찾는다. 원문 전체에서 낱말을 찾는 자유 검색은 **아니다**(그것은 IR §10 I12, 나중 결정).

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
| 필드 없는 맨 낱말 | `_all`·기본 필드 | **다름** — 값 모양으로 필드 묶음을 고른다(§11). 원문 자유 검색이 아니다 |
| 암묵적 묶음 (`a b`) | 기본 연산자 | 없음(오류) |

## 9. 화면(J)에 넘기는 것

검색창 강조·도움말이 이 문서만 보고 만들 수 있게 토큰 종류를 적는다.

| 강조 종류 | 토큰 |
|---|---|
| 키워드 | `AND` `OR` `NOT` `IN` `TO` |
| 연산자 | `=` `!=` `<` `<=` `>` `>=` `:` `~` 와 `contains` `starts_with` `ends_with` `wildcard` `regex` |
| 필드 | 연산자 앞 낱말, `_exists_ :` 뒤 낱말 |
| 맨 값 (§11) | 뒤에 연산자가 없는 낱말·따옴표 글. 어느 필드에서 찾았는지는 `POST /api/v1/query/parse`의 `bare_values` |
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
| D2 | 원문 자유 검색(원문 전체에서 낱말) | 없음 — IR §10 I12. 맨 값(§11)은 모양으로 필드를 고르는 것이라 이것과 다르다 |
| D3 | 짧은 표기의 글자 `*`·`?` 이스케이프(Lucene `\*`) | 없음 — 연산자 표기 `wildcard "a\\*b"` |

## 11. 맨 값 — 필드 없이 값만 넣기 (J42)

> 쉬운 요약: `10.1.2.3`만 넣으면 출발지·목적지·NAT IP에서, `example.com`만 넣으면 호스트 이름·URL에서, `alice`만 넣으면 사용자 칸에서
> 찾는다. 어느 필드에서 찾았는지 화면이 알약으로 보이고, 하나를 고르면 `src_ip = 10.1.2.3`처럼 바꾼다(SS-R19, 결정 G6).

### 11.1 언제 맨 값인가

`primary` 자리의 낱말(`term`) 또는 따옴표 글(`quoted`) **바로 뒤 토큰이 연산자가 아니면** 맨 값이다. 연산자 = `=` `!=` `<` `<=` `>` `>=`
`:` `~` 와 낱말 `IN` `contains` `starts_with` `ends_with` `wildcard` `regex`(대소문자 무시). `_exists_ :`는 지금 그대로다.

| 입력 | 뜻 |
|---|---|
| `10.1.2.3` | 맨 값 |
| `alice AND action = deny` | 맨 값 `alice` AND 조건 |
| `NOT 10.1.2.3`, `(a OR b)` | 맨 값도 `NOT`·괄호·`AND`·`OR`의 한 자리다 |
| `"2001:db8::1"`, `"john smith"` | 따옴표 글도 맨 값이다. IPv6는 `:` 때문에 따옴표로 감싼다(§2와 같다) |
| `alice bob` | 오류 — 묶음 연산자 생략(§1). 맨 값이 생겨도 암묵적 AND는 없다 |
| `user = alice` | 맨 값이 아니다(필드 조건) |

필드 이름처럼 보이는 낱말도 뒤에 연산자가 없으면 맨 값이다(`user` = 사용자 칸에서 `user`를 찾는다).

### 11.2 모양 고르기

**규칙 표는 [`bare-values.json`](bare-values.json)이 계약이다.** `shapes`를 위에서부터 보고 **처음 맞는 모양 하나**만 쓴다(여러 모양을 섞지 않는다 —
같은 입력이 늘 같은 IR이 된다). 모양 판정은 따옴표를 푼 값 글 전체에 한다(앞뒤 공백 포함 — 공백이 있으면 아래 어느 모양도 아니라 `word`다).

| 순서 | 모양 | 규칙 (값 전체가 맞아야 한다) |
|---|---|---|
| 1 | `cidr` | `주소/길이`. 주소는 아래 `ipv4` 또는 `ipv6`, 길이는 10진수(앞 0 없음, `0`은 허용) `0..32`(IPv4)·`0..128`(IPv6) |
| 2 | `ipv4` | 점 넷으로 나눈 10진수 넷, 각 `0..255`, 1~3자리, **앞 0 없음**(`0`은 허용). `010.1.2.3`은 IPv4가 아니다(8진 해석 혼동 방지) |
| 3 | `ipv6` | RFC 4291 표기: 16진 묶음(1~4자리, 대소문자 무시), `::` 축약 한 번, 끝 IPv4 점 표기 허용. zone(`%…`)은 안 된다 |
| 4 | `md5` | 16진 글자(대소문자 무시) **정확히 32자** |
| 5 | `sha256` | 16진 글자 **정확히 64자**. (40자 SHA-1은 공통·카테고리 필드가 없어 모양으로 두지 않는다 — `word`가 된다) |
| 6 | `email` | `@`가 정확히 하나. 앞(1~64자)은 `A-Z a-z 0-9 . _ % + -`, 뒤는 `domain` 모양 |
| 7 | `domain` | 길이 ≤ 253. `.`로 나눈 낱말 2개 이상, 각 1~63자 `A-Z a-z 0-9 -`(처음·끝이 `-`가 아님), **마지막 낱말은 ASCII 글자만 2~63자**. 파일 이름(`notepad.exe`)도 이 모양이다 — 알약이 "도메인"으로 보이고 사용자가 바꾼다 |
| 8 | `number` | `-`(선택) + 10진수, 그 뒤 `.` + 10진수가 0번 이상(`445`, `-1`, `1.5`, `256.1.1.1`). **거절한다**(§11.4) |
| 9 | `word` | 그 밖 전부(따옴표 글의 공백·글자 그대로 포함) |

### 11.3 IR 표현

모양의 후보 필드 가운데 **지금 필드 목록에 있는 것만** 표 순서대로 쓴다(범위·스키마에 따라 필드 목록이 다르다 — §2의 `GET /api/v1/logs/fields`). 필드 하나면 그 노드
하나, 둘 이상이면 `or`다. 새 IR 노드는 없다(Q3 "IP 장기 이력" 예제 [`q03`](../ir/examples/search/q03-ip-history.json)과 같은 모양).

| `match` | 필드 하나의 노드 |
|---|---|
| `eq` | `{"op":"eq","field":F,"value":<F 타입으로 읽은 리터럴>}` — §2 규칙 그대로(값 글을 바꾸지 않는다. `ip`는 쓴 대로, 문자열은 대소문자 접기를 필드 collation이 맡는다) |
| `contains` | `{"op":"contains","field":F,"value":값}` (`case_sensitive: false`, §3) |
| `cidr_range` | `{"op":"range","field":F,"from":첫 주소,"to":끝 주소,"include_to":true}` — 호스트 비트를 0으로 맞춘 네트워크 주소 ~ 호스트 비트를 1로 채운 주소. 주소 글은 IPv4 점 표기, IPv6는 **RFC 5952 §4**(소문자, 앞 0 없음, 가장 긴 0 묶음 연속 둘 이상을 `::` — 길이가 같으면 앞쪽, IPv4-mapped도 16진 묶음으로) |

왜 `cidr` 리터럴(IR 3.8)이 아니라 `range`인가: `cidr`는 엔진 구현 전(`pending-search/q28`)이라 지금 쓰면 ClickHouse·Lucene이 거절한다. 같은 뜻의 `range`는 두 엔진이 이미 한다.
엔진이 `cidr`를 하게 되면 판을 올리지 않고 바꿀 수 있다(결과가 같다).

노드 수는 펼친 수로 센다(§5 노드 수 상한 — `or` 하나 + 필드 수).

### 11.4 거절 (모호할 때)

| 상황 | 문제 유형 | 열 | 이유 |
|---|---|---|---|
| `number` 모양 (`445`) | `dsl-parse-error` | 맨 값 첫 글자 | 포트·건수·코드값 어느 것인지 고를 수 없다. `bare-values.json`의 `reason` 문구로 "필드를 적으라"고 안내한다 |
| 따옴표 없는 맨 값에 `*`·`?` (`admin*`) | `dsl-parse-error` | 맨 값 첫 글자 | 무늬는 필드가 있어야 뜻이 정해진다(§3.1). 글자 그대로면 따옴표로 감싼다 |
| 빈 따옴표 (`""`), 1,024자 초과 | `dsl-parse-error` | 맨 값 첫 글자 | IR 문자열 리터럴 상한(`max_value_length`) |
| 모양은 맞지만 후보 필드가 지금 필드 목록에 하나도 없다 | `dsl-parse-error` | 맨 값 첫 글자 | 조용히 "결과 없음"이 되지 않게. 문구에 모양 이름(`label`)을 적는다 |
| 키워드만 (`AND`, `NOT`) | `dsl-parse-error` | 그 토큰 | 지금과 같다(키워드는 값 자리에서만 값이다 — §1) |

모양은 맞는데 후보 필드 하나의 타입이 값과 안 맞는 일은 없다 — 표의 필드는 모양에 맞는 타입(`ip`·`string`)만 둔다(spec/verify가 검사한다).

### 11.5 어느 필드에서 찾았나 — `bare_values`

`POST /api/v1/query/parse`(FC1) 응답의 `bare_values[]`가 맨 값 하나마다 `{ value, shape, line, column, length, fields[] }`를 돌려준다.
`column`·`length`는 원문(따옴표 포함)의 UTF-16 코드 단위 위치·길이다(§6과 같은 단위) — 검색창이 그 자리를 `필드 = 값`으로 바꿀 때 쓴다.
검색(`POST /api/v1/logs/search`)은 같은 파서라 같은 IR을 실행하지만 `bare_values`를 돌려주지 않는다(검색 응답은 결과 스트림이다).

### 11.6 세 구현과 골든

| 구현 | 하는 일 |
|---|---|
| server `DslParser` (Java, H) | 해석·IR·`bare_values` |
| 목 서버 `web/mock-server/src/dsl.ts` (J) | 같은 해석(화면 개발·테스트) |
| `spec/verify` (Go) | 모양 판정·표의 필드가 공통·카테고리 계층에 있고 타입이 맞는지 |

셋 다 [`examples/bare-values.golden.json`](examples/bare-values.golden.json)을 읽어 검사한다 — `classify`(값 → 모양)는 셋 모두, `parse`(DSL → IR·`bare_values`·오류)는
Java와 목 서버. 규칙을 바꾸면 골든을 먼저 고친다.

