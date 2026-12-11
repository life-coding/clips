#!/usr/bin/env bash
# run-catalog.sh — 검색·통계 질의 목록을 curl로 돌려 결과를 CSV에 한 줄씩 적는다 (작업 I1, 질의 목록).
#
# 사람용 안내: docs/poc/query-catalog.md. 목록의 원본은 queries.json이고, 이 스크립트는 그것을
# 셸이 읽기 쉽게 펼친 queries.tsv를 읽는다(`bench catalog export`가 만든다. 손으로 고치지 않는다).
# 어플라이언스에 Go·docker·jq가 없다고 가정해 bash(4 이상)·curl·awk·grep·sed·GNU date만 쓴다.
set -uo pipefail

# CSV 머리글. 열의 뜻은 docs/poc/query-catalog.md §5. bench catalog report가 이 이름으로 읽는다.
readonly CSV_HEADER='ts,env,engine,loaded_events,ingest_eps,scenario,variant,round,user,part,client_ms,took_ms,store_took_ms,rows,count,empty,cache,error'
# spec/openapi/common.yaml Cursor: 1~4096자.
readonly MAX_CURSOR=4096
# 데이터에서 고른 값의 길이 상한. 서버 응답은 믿지 않는다 — 요청 본문이 끝없이 커지지 않게 한다.
readonly MAX_PICK_LEN=512
# 오류 칸에 남길 서버 응답 앞부분 길이. 길면 CSV가 읽기 어려워진다.
readonly MAX_ERR_LEN=160
# 응답에서 첫 행을 찾을 때 읽는 앞부분 상한(통계 응답은 작다).
readonly MAX_ROW_SCAN=1048576

usage() {
  cat <<'EOF'
사용법: run-catalog.sh --engine <clickhouse|lucene> --env <환경 이름> --out <결과.csv> [선택]

필수
  --engine NAME      질의를 보낼 엔진(요청 본문의 engine)
  --env NAME         결과에 적을 환경 이름(예: appliance-raid5). 영문·숫자·._- 만
  --out FILE         결과 CSV. 없으면 머리글을 쓰고, 있으면 뒤에 붙인다

선택
  --server URL       clips-server 주소 (기본 http://127.0.0.1:8080)
  --eps N            지금 걸린 수신 부하(초당 이벤트). 사람이 입력한다. 모르면 비운다
  --loaded N         적재 건수. 비우면 시작할 때 전체 구간 건수를 서버에 물어 적는다
  --repeat N         변형마다 잴 횟수 (기본 5)
  --warmup N         변형마다 먼저 돌리고 'w1'..로 적는 횟수 (기본 1). 통계에서 뺀다
  --only IDS         돌릴 시나리오 ID, 쉼표로 (예: Q1.entry,Q2). 비우면 전부
  --periods IDS      돌릴 기간, 쉼표로 (예: 1h,24h)
  --volumes IDS      돌릴 결과량, 쉼표로 (common,rare)
  --anchor A         기간의 끝. auto(시작할 때 가장 최근 이벤트 시각, 기본) | now(매 회차 지금) | RFC 3339 시각
  --data-from T      '전체 구간'의 시작. auto(가장 오래된 이벤트, 기본) | RFC 3339 시각
  --timeout SEC      요청 하나의 제한 시간 (기본 300)
  --cold-cmd CMD     변형마다 첫 실행 직전에 bash -c로 돌릴 명령(캐시 비우기 등). 그 실행은 cache=cold
  --catalog FILE     queries.tsv 경로 (기본: 이 스크립트 옆)

다른 동작
  --list                       시나리오와 변형 목록을 보여 주고 끝낸다(서버 불필요)
  --print-curl ID VARIANT      그 변형의 요청을 복사해 쓸 curl 명령으로 보여 준다(값 고르기에 서버 필요)
EOF
}

die() { printf 'run-catalog: %s\n' "$*" >&2; exit 2; }
note() { printf 'run-catalog: %s\n' "$*" >&2; }

SERVER=http://127.0.0.1:8080
ENGINE=""
ENV_NAME=""
EPS=""
LOADED=""
REPEAT=5
WARMUP=1
ONLY=""
PERIODS=""
VOLUMES=""
OUT=""
ANCHOR=auto
DATA_FROM=auto
TIMEOUT=300
COLD_CMD=""
CATALOG="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/queries.tsv"
MODE=run
PRINT_SCN=""
PRINT_VAR=""

need() { [ "$1" -ge 2 ] || die "$2 뒤에 값이 필요하다"; }
while [ $# -gt 0 ]; do
  case "$1" in
    --server) need $# "$1"; SERVER=$2; shift 2 ;;
    --engine) need $# "$1"; ENGINE=$2; shift 2 ;;
    --env) need $# "$1"; ENV_NAME=$2; shift 2 ;;
    --eps) need $# "$1"; EPS=$2; shift 2 ;;
    --loaded) need $# "$1"; LOADED=$2; shift 2 ;;
    --repeat) need $# "$1"; REPEAT=$2; shift 2 ;;
    --warmup) need $# "$1"; WARMUP=$2; shift 2 ;;
    --only) need $# "$1"; ONLY=$2; shift 2 ;;
    --periods) need $# "$1"; PERIODS=$2; shift 2 ;;
    --volumes) need $# "$1"; VOLUMES=$2; shift 2 ;;
    --out) need $# "$1"; OUT=$2; shift 2 ;;
    --anchor) need $# "$1"; ANCHOR=$2; shift 2 ;;
    --data-from) need $# "$1"; DATA_FROM=$2; shift 2 ;;
    --timeout) need $# "$1"; TIMEOUT=$2; shift 2 ;;
    --cold-cmd) need $# "$1"; COLD_CMD=$2; shift 2 ;;
    --catalog) need $# "$1"; CATALOG=$2; shift 2 ;;
    --list) MODE=list; shift ;;
    --print-curl) [ $# -ge 3 ] || die "--print-curl 뒤에 ID와 VARIANT가 필요하다"; MODE=curl; PRINT_SCN=$2; PRINT_VAR=$3; shift 3 ;;
    -h | --help) usage; exit 0 ;;
    *) die "모르는 인자다: $1 (--help 참고)" ;;
  esac
done

[ "${BASH_VERSINFO[0]}" -ge 4 ] || die "bash 4 이상이 필요하다(연관 배열)"
[ -r "$CATALOG" ] || die "질의 목록을 읽을 수 없다: $CATALOG"

# --- 목록 읽기 ----------------------------------------------------------------
# queries.tsv 형식(bench catalog export가 정한다). 빈 칸은 '-'로 온다 — read가 이어진 탭을 하나로
# 합치기 때문이다.
#   T 기간 초            V 결과량 정렬         P 고르기 필드 타입 변환 기본값
#   Q 고르기 본문        S 시나리오 Q참조 화면 사용자수 이름
#   C 시나리오 변형 기간 결과량 부분 api 페이지 본문
declare -A PERIOD_SEC=() VOLUME_ORDER=() PICK_FIELDS=() PICK_TYPE=() PICK_TRANSFORM=() PICK_DEFAULT=() PICK_QUERY=()
declare -A SCN_REF=() SCN_SCREEN=() SCN_USERS=() SCN_NAME=() VARIANT_CALLS=()
VARIANTS=()
SCENARIOS=()
CALL_PART=()
CALL_API=()
CALL_PAGE=()
CALL_BODY=()
while IFS=$'\t' read -r kind f1 f2 f3 f4 f5 f6 f7 f8; do
  case "$kind" in
    '' | '#'*) ;;
    T) PERIOD_SEC[$f1]=$f2 ;;
    V) VOLUME_ORDER[$f1]=$f2 ;;
    P)
      PICK_FIELDS[$f1]="${PICK_FIELDS[$f1]:-}$f2 "
      PICK_TYPE[$f1.$f2]=$f3
      PICK_TRANSFORM[$f1.$f2]=$f4
      PICK_DEFAULT[$f1.$f2]=$f5
      ;;
    Q) PICK_QUERY[$f1]=$f2 ;;
    S)
      SCENARIOS+=("$f1")
      SCN_REF[$f1]=$f2
      SCN_SCREEN[$f1]=$f3
      SCN_USERS[$f1]=$f4
      SCN_NAME[$f1]=$f5
      ;;
    C)
      key="$f1|$f2"
      if [ -z "${VARIANT_CALLS[$key]+x}" ]; then
        VARIANTS+=("$f1|$f2|$f3|$f4")
        VARIANT_CALLS[$key]=""
      fi
      CALL_PART+=("$f5")
      CALL_API+=("$f6")
      CALL_PAGE+=("$f7")
      CALL_BODY+=("$f8")
      VARIANT_CALLS[$key]+="$((${#CALL_BODY[@]} - 1)) "
      ;;
    *) die "질의 목록의 모르는 줄 종류: $kind" ;;
  esac
done <"$CATALOG"
[ ${#VARIANTS[@]} -gt 0 ] || die "질의 목록이 비어 있다: $CATALOG"

if [ "$MODE" = list ]; then
  printf '%-10s %-22s %-11s %s\n' "시나리오" "변형" "화면" "이름"
  for v in "${VARIANTS[@]}"; do
    IFS='|' read -r scn var _ _ <<<"$v"
    printf '%-10s %-22s %-11s %s\n' "$scn" "$var" "${SCN_SCREEN[$scn]}" "${SCN_NAME[$scn]}"
  done
  exit 0
fi

# --- 인자 검사 ----------------------------------------------------------------
# 셸·CSV·JSON에 그대로 들어가는 값이라 모양을 좁혀 둔다(coding-rules §3.2 주입).
is_uint() { [[ $1 =~ ^[0-9]+$ ]]; }
[[ $ENGINE =~ ^[a-z][a-z0-9-]{0,31}$ ]] || die "--engine이 필요하다(spec/openapi EngineName 모양: 소문자로 시작)"
server_re='^https?://[][A-Za-z0-9.:_-]+(/[A-Za-z0-9._/-]*)?$' # 대괄호는 IPv6 주소용
[[ $SERVER =~ $server_re ]] || die "--server가 http(s) 주소가 아니다: $SERVER"
SERVER=${SERVER%/}
is_uint "$TIMEOUT" && [ "$TIMEOUT" -ge 1 ] || die "--timeout은 1 이상 정수다"
if [ "$MODE" = run ]; then
  [[ $ENV_NAME =~ ^[A-Za-z0-9._-]{1,64}$ ]] || die "--env가 필요하다(영문·숫자·._- 64자 이하)"
  [ -n "$OUT" ] || die "--out이 필요하다"
  [ -z "$EPS" ] || [[ $EPS =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "--eps는 숫자다"
  [ -z "$LOADED" ] || is_uint "$LOADED" || die "--loaded는 정수다"
  is_uint "$REPEAT" && [ "$REPEAT" -ge 1 ] && [ "$REPEAT" -le 1000 ] || die "--repeat는 1~1000이다"
  is_uint "$WARMUP" && [ "$WARMUP" -le 100 ] || die "--warmup은 0~100이다"
fi
command -v curl >/dev/null || die "curl이 필요하다"
case "$(date +%N 2>/dev/null)" in
  '' | *N*) die "GNU date가 필요하다(date +%N으로 나노초를 읽는다)" ;;
esac

WORK=$(mktemp -d "${TMPDIR:-/tmp}/run-catalog.XXXXXX") || die "임시 디렉터리를 만들지 못했다"
trap 'rm -rf "$WORK"' EXIT

# --- 작은 도구 ----------------------------------------------------------------
# replace_all은 문자열 s 안의 pat을 모두 rep로 바꿔 RESULT에 둔다. bash의 ${s//p/r}은 bash 5.2부터
# 바꿀 말 안의 &를 특수 문자로 읽어(patsub_replacement) 데이터에서 온 값이 망가질 수 있어 쓰지 않는다.
replace_all() {
  local s=$1 pat=$2 rep=$3 out=""
  while [[ $s == *"$pat"* ]]; do
    out+="${s%%"$pat"*}$rep"
    s=${s#*"$pat"}
  done
  RESULT="$out$s"
}

iso_of() { date -u -d "@$1" +%Y-%m-%dT%H:%M:%SZ; }
sec_of() { date -u -d "$1" +%s 2>/dev/null; }
# stamp는 지금(ns)을 STAMP에 둔다. bash 5의 EPOCHREALTIME은 프로세스($(...) 포함)를 띄우지 않아
# 화면 시간에 섞이는 스크립트 비용이 작다. bash 4는 date를 쓴다.
stamp() {
  if [ -n "${EPOCHREALTIME:-}" ]; then
    STAMP=${EPOCHREALTIME/[.,]/}000
  else
    STAMP=$(date +%s%N)
  fi
}

# interval_for는 기간 길이(초)에 맞는 히스토그램 간격이다.
# web/apps/poc-console/src/search/histogram.ts INTERVALS와 같은 규칙이다(화면을 그대로 재현한다).
interval_for() {
  if [ "$1" -le 7200 ]; then echo 1m
  elif [ "$1" -le 43200 ]; then echo 5m
  elif [ "$1" -le 604800 ]; then echo 1h
  else echo 1d
  fi
}

# clean은 CSV 한 칸에 넣을 수 있게 쉼표·따옴표·줄바꿈·제어문자를 지우고 길이를 자른다.
# 서버 응답(오류 본문)이 CSV 줄을 깨거나 위조하지 않게 한다(coding-rules §3.2 로그 출력).
clean() { printf '%s' "$1" | tr -d '\000-\037\177",' | cut -c1-"$MAX_ERR_LEN"; }

# send는 요청 하나를 보내기만 한다(화면 시간을 재는 구간에서 돈다). $1=api(search|stats) $2=IR 본문
# $3=응답 파일. 상태·시간은 $3.w, curl 종료 코드는 $3.rc에 남기고 해석은 load_post가 나중에 한다 —
# 해석(grep·awk)을 재는 구간에 넣으면 스크립트 비용이 화면 시간에 섞인다.
send() {
  local path=/api/v1/logs/search
  [ "$1" = stats ] && path=/api/v1/stats/query
  printf '{"ir":%s,"engine":"%s"}' "$2" "$ENGINE" >"$3.req"
  curl -sS -o "$3" -w '%{http_code} %{time_total}' --max-time "$TIMEOUT" \
    -H 'Content-Type: application/json' --data-binary "@$3.req" "$SERVER$path" >"$3.w" 2>"$3.err"
  echo $? >"$3.rc"
}

# load_post는 send의 결과를 읽어 POST_EXIT(curl 종료 코드), POST_CODE(HTTP 상태),
# POST_MS(client 시간: curl이 잰 요청 시작 ~ 본문 끝, ms)에 둔다.
load_post() {
  local out
  out=$(cat "$1.w" 2>/dev/null)
  POST_EXIT=$(cat "$1.rc" 2>/dev/null)
  is_uint "$POST_EXIT" || POST_EXIT=99
  POST_CODE=${out%% *}
  POST_MS=$(awk -v t="${out##* }" 'BEGIN { printf "%.1f", t * 1000 }')
}

post() { send "$@"; load_post "$3"; }

# post_error는 post 결과가 실패면 오류 문장을 RESULT에 두고 1을 돌려준다.
post_error() {
  RESULT=""
  if [ "$POST_EXIT" -ne 0 ]; then
    # 18: 본문이 끝나기 전에 끊김(서버가 스트리밍 중 실패를 알리는 방법, data-query.yaml), 28: 제한 시간
    RESULT="curl $POST_EXIT: $(clean "$(head -c 300 "$1.err" 2>/dev/null)")"
    return 1
  fi
  if [[ ! $POST_CODE =~ ^2[0-9][0-9]$ ]]; then
    RESULT="HTTP $POST_CODE: $(clean "$(head -c 300 "$1" 2>/dev/null)")"
    return 1
  fi
  return 0
}

# meta_of는 응답의 meta 객체(중첩 없음)를 RESULT에 둔다. 행 안의 문자열은 따옴표가 \"로 이스케이프돼
# 있어 '"meta":{'와 섞이지 않는다.
meta_of() { RESULT=$(grep -o '"meta":{[^}]*}' "$1" 2>/dev/null | head -n 1); }

# num_in은 JSON 조각 $1에서 키 $2의 숫자 값을 찍는다. null이거나 없으면 아무것도 찍지 않는다.
num_in() { printf '%s' "$1" | sed -n "s/.*\"$2\":\(-\{0,1\}[0-9][0-9.eE+-]*\).*/\1/p" | head -n 1; }

# first_row는 통계 응답의 첫 행 값을 JSON 표기 그대로 한 줄에 하나씩 찍는다(문자열은 따옴표 포함).
# 행 값은 스칼라 또는 null이다(data-query.yaml StatsResult). 배열·객체가 오면 거기서 멈춘다.
first_row() {
  grep -o '"rows":\[\[.*' "$1" 2>/dev/null | head -c "$MAX_ROW_SCAN" | awk '
    { s = s $0 }
    END {
      i = index(s, "[[")
      if (i == 0) exit
      i += 2; n = length(s)
      while (i <= n) {
        c = substr(s, i, 1)
        if (c == " ") { i++; continue }
        if (c == "]" || c == "[" || c == "{") exit
        if (c == ",") { i++; continue }
        if (c == "\"") {
          j = i + 1
          while (j <= n) {
            d = substr(s, j, 1)
            if (d == "\\") { j += 2; continue }
            if (d == "\"") break
            j++
          }
          print substr(s, i, j - i + 1); i = j + 1; continue
        }
        j = i
        while (j <= n) { d = substr(s, j, 1); if (d == "," || d == "]" || d == " ") break; j++ }
        print substr(s, i, j - i); i = j
      }
    }'
}

# --- 기간과 기준 시각 ---------------------------------------------------------
# 검색 하나로 가장 최근(또는 가장 오래된) event_time을 읽는다. 10년 범위면 적재 데이터를 다 덮는다.
edge_event_time() { # $1 = desc|asc
  local now from to body
  now=$(date -u +%s)
  from=$(iso_of $((now - 3650 * 86400)))
  to=$(iso_of $((now + 86400)))
  body='{"version":"v0","time_range":{"field":"event_time","from":"'$from'","to":"'$to'"},"sort":[{"field":"event_time","order":"'$1'"}],"fields":["event_time"],"limit":1}'
  post search "$body" "$WORK/edge"
  post_error "$WORK/edge" || { note "가장 $1 이벤트 시각을 읽지 못했다: $RESULT"; return 1; }
  grep -o '"event_time":"[^"]*"' "$WORK/edge" | head -n 1 | sed 's/.*:"\(.*\)"/\1/'
}

resolve_anchor() {
  local t s
  case "$ANCHOR" in
    now) END_SEC="" ;; # 매 회차 지금으로 다시 잡는다(period_range)
    auto)
      t=$(edge_event_time desc) || die "--anchor auto: 데이터가 없거나 서버에 닿지 않는다. --anchor now 또는 시각을 준다"
      [ -n "$t" ] || die "--anchor auto: 적재된 이벤트가 없다"
      s=$(sec_of "$t") || die "event_time을 해석하지 못했다: $(clean "$t")"
      END_SEC=$((s + 1)) # 끝은 열린 구간이라 마지막 이벤트가 들어가게 1초 더한다
      ;;
    *) s=$(sec_of "$ANCHOR") || die "--anchor 시각을 해석하지 못했다: $ANCHOR"; END_SEC=$s ;;
  esac
  case "$DATA_FROM" in
    auto)
      t=$(edge_event_time asc) || t=""
      if [ -n "$t" ] && s=$(sec_of "$t"); then
        START_ALL=$s
      else
        note "가장 오래된 이벤트 시각을 읽지 못해 '전체 구간'을 30일로 잡는다"
        START_ALL=""
      fi
      ;;
    *) s=$(sec_of "$DATA_FROM") || die "--data-from 시각을 해석하지 못했다: $DATA_FROM"; START_ALL=$s ;;
  esac
}

# period_range는 기간 id로 FROM·TO·RECV_FROM·RECV_TO·INTERVAL을 정한다.
# event_time 기간의 끝은 기준 시각(END_SEC, 비면 지금)이고, recv_time 기간의 끝은 언제나 지금이다 —
# 과거 날짜로 채운 데이터는 event_time은 과거지만 recv_time은 넣은 때라서다(tools/internal/queryset Anchors).
period_range() {
  local now end sec start rstart
  now=$(date -u +%s)
  end=${END_SEC:-$((now + 1))}
  sec=${PERIOD_SEC[$1]:-}
  is_uint "$sec" || die "질의 목록에 기간 $1 정의가 없다"
  if [ "$sec" -eq 0 ]; then
    start=${START_ALL:-$((end - 30 * 86400))}
    rstart=$((now - (end - start)))
  else
    start=$((end - sec))
    rstart=$((now - sec))
  fi
  [ "$start" -lt "$end" ] || start=$((end - 1))
  FROM=$(iso_of "$start")
  TO=$(iso_of "$end")
  RECV_FROM=$(iso_of "$rstart")
  RECV_TO=$(iso_of $((now + 1)))
  INTERVAL=$(interval_for $((end - start)))
}

# --- 값 고르기 ----------------------------------------------------------------
# 결과량 축(흔한 값·드문 값)의 값은 그 기간의 데이터에서 고른다: 고르기 필드로 묶어 건수 순(흔한 값은
# 많은 순, 드문 값은 적은 순)으로 첫 줄. 고르지 못하면 목록의 기본값을 쓰고 notes 파일에 남긴다.
declare -A PICKED=()
resolve_pick() { # $1=고르기 id $2=기간 $3=결과량. 결과: PICKED[id.field|기간|결과량]
  local pick=$1 per=$2 vol=$3 order body tokens=() f i=0 tok typ transform ok=1 why=""
  [ -n "${PICKED[$pick.${PICK_FIELDS[$pick]%% *}|$per|$vol]+x}" ] && return 0
  order=${VOLUME_ORDER[$vol]:-}
  [ -n "$order" ] || die "결과량 $vol 정의가 없다"
  replace_all "${PICK_QUERY[$pick]}" '{{from}}' "$FROM"
  replace_all "$RESULT" '{{to}}' "$TO"
  replace_all "$RESULT" '{{order}}' "$order"
  body=$RESULT
  post stats "$body" "$WORK/pick"
  if post_error "$WORK/pick"; then
    mapfile -t tokens < <(first_row "$WORK/pick")
  else
    why=$RESULT
  fi
  for f in ${PICK_FIELDS[$pick]}; do
    tok=${tokens[$i]:-null}
    typ=${PICK_TYPE[$pick.$f]}
    i=$((i + 1))
    if [ "$tok" = null ] || [ ${#tok} -gt $MAX_PICK_LEN ]; then ok=0; break; fi
    if [ "$typ" = int64 ]; then
      tok=${tok#\"}; tok=${tok%\"}
      [[ $tok =~ ^-?[0-9]+$ ]] || { ok=0; break; }
    else
      [[ $tok == \"*\" ]] || tok="\"$tok\""
      transform=${PICK_TRANSFORM[$pick.$f]}
      if [ "$transform" != - ] && [ -n "$transform" ]; then
        tok=${tok:1:${#tok}-2}
        # 이스케이프나 ASCII 밖 글자가 든 값은 글자 단위로 자르면 JSON·UTF-8이 깨질 수 있어 기본값을 쓴다.
        [[ $tok == *\\* ]] && { ok=0; break; }
        [ -z "$(printf '%s' "$tok" | LC_ALL=C tr -d ' -~')" ] || { ok=0; break; }
        case $transform in
          middle) [ ${#tok} -gt 3 ] && tok=${tok:1:8} ;;
          # prefix(I3): 앞에서 최대 6글자 — 시작 일치(starts_with)용.
          prefix) tok=${tok:0:6} ;;
          # suffix(I4): 뒤에서 최대 6글자 — 끝 일치(ends_with)용.
          suffix) [ ${#tok} -gt 6 ] && tok=${tok: -6} ;;
          # wildcard·regex(I4): 값의 한 조각을 무늬로 감싼다(값 전체 일치라 앞뒤에 아무 글자). 무늬 글자를 해석하지 않게
          # 조각은 영문·숫자만 받는다 — 없으면 기본값.
          wildcard | regex)
            # 공격명에는 점·밑줄이 흔하다(Daum.Access) — 값에서 가장 긴 영문·숫자 덩어리(3글자 이상, 앞 8글자)를 조각으로 쓴다.
            tok=$(printf '%s' "$tok" | grep -oE '[A-Za-z0-9]{3,}' | awk '{ if (length($0) > n) { n = length($0); s = $0 } } END { print substr(s, 1, 8) }')
            [[ $tok =~ ^[A-Za-z0-9]{3,8}$ ]] || { ok=0; break; }
            if [ "$transform" = wildcard ]; then tok="*$tok*"; else tok=".*$tok.*"; fi
            ;;
          *) ok=0; break ;;
        esac
        tok="\"$tok\""
      fi
    fi
    PICKED[$pick.$f|$per|$vol]=$tok
  done
  if [ "$ok" -eq 0 ] || [ ${#tokens[@]} -eq 0 ]; then
    [ -n "$why" ] || why="그 기간에 값이 없다"
    for f in ${PICK_FIELDS[$pick]}; do PICKED[$pick.$f|$per|$vol]=${PICK_DEFAULT[$pick.$f]}; done
    NOTES+=("값 고르기 $pick($per, $vol) 실패 → 기본값을 썼다: $why")
  fi
  for f in ${PICK_FIELDS[$pick]}; do NOTES+=("값 $pick.$f($per, $vol) = ${PICKED[$pick.$f|$per|$vol]}"); done
}

# render는 본문의 {{...}} 자리를 채워 RESULT에 둔다. FROM 등은 period_range가 먼저 정한다.
render() { # $1=본문 $2=기간 $3=결과량
  local s=$1 name rest
  replace_all "$s" '{{from}}' "$FROM"
  replace_all "$RESULT" '{{to}}' "$TO"
  replace_all "$RESULT" '{{recv_from}}' "$RECV_FROM"
  replace_all "$RESULT" '{{recv_to}}' "$RECV_TO"
  replace_all "$RESULT" '{{interval}}' "$INTERVAL"
  s=$RESULT
  while [[ $s == *'"{{pick:'* ]]; do
    rest=${s#*\"\{\{pick:}
    name=${rest%%\}\}\"*}
    [[ $name =~ ^[a-z0-9_]+\.[a-z0-9_]+$ ]] || die "질의 목록의 고르기 자리가 이상하다: $name"
    resolve_pick "${name%%.*}" "$2" "$3"
    replace_all "$s" "\"{{pick:$name}}\"" "${PICKED[$name|$2|$3]}"
    s=$RESULT
  done
  RESULT=$s
}

# --- 실행 ---------------------------------------------------------------------
# with_cursor는 IR 앞에 page.cursor를 끼운다. 커서는 불투명 문자열이지만 서버 응답이라 믿지 않고
# JSON 문자열에 그대로 넣어도 되는 글자인지만 본다.
with_cursor() { RESULT="{\"page\":{\"cursor\":\"$2\"},${1#\{}"; }

# walk_to_page는 page-1번 다음 페이지를 따라가 마지막 커서를 RESULT에 둔다(시간에 넣지 않는다).
walk_to_page() { # $1=api $2=본문 $3=페이지 $4=응답 파일
  local k body=$2 cur=""
  for ((k = 1; k < $3; k++)); do
    post "$1" "$body" "$4"
    post_error "$4" || { RESULT="$k번째 페이지: $RESULT"; return 1; }
    cur=$(grep -o '"next_cursor":"[^"]*"' "$4" | head -n 1 | sed 's/.*:"\(.*\)"/\1/')
    if [ -z "$cur" ]; then RESULT="페이지가 $3개보다 적다($k쪽에서 끝)"; return 1; fi
    if [ ${#cur} -gt $MAX_CURSOR ] || [[ ! $cur =~ ^[A-Za-z0-9_=+/.:~-]+$ ]]; then
      RESULT="커서 모양이 이상하다"; return 1
    fi
    with_cursor "$2" "$cur"
    body=$RESULT
  done
  RESULT=$body
}

# parse_one은 send가 남긴 응답을 해석해 결과 한 줄(part|client_ms|took|store|rows|count|error)을 $3에 쓴다.
parse_one() { # $1=part $2=api $3=결과 파일 $4=응답 파일
  local resp=$4 took store rows count="" err=""
  load_post "$resp"
  if ! post_error "$resp"; then
    printf '%s|%s|||||%s\n' "$1" "$POST_MS" "$RESULT" >"$3"
    return
  fi
  meta_of "$resp"
  [ -n "$RESULT" ] || err="응답에 meta가 없다"
  took=$(num_in "$RESULT" took_ms)
  store=$(num_in "$RESULT" store_took_ms)
  rows=$(num_in "$RESULT" returned_rows)
  # 건수(count)와 고유값 개수(Q10)는 1행 1열 표다. 그 값을 count 칸에 적는다.
  if [ "$2" = stats ] && [ "$1" = count ]; then
    count=$(first_row "$resp" | head -n 1)
    [[ $count =~ ^[0-9]+(\.[0-9]+)?$ ]] || count=""
  fi
  printf '%s|%s|%s|%s|%s|%s|%s\n' "$1" "$POST_MS" "$took" "$store" "$rows" "$count" "$err" >"$3"
}

# run_screen은 사용자 한 명의 화면 한 번이다. $1 디렉터리에 호출별 결과(res.N)와 화면 결과(screen)를 남긴다.
# 화면 한 번이 다 뜨는 시간 = 첫 요청을 보낸 때부터 마지막 응답 본문을 끝까지 받은 때까지(동시 화면은
# 가장 늦은 호출, 한 호출 화면은 그 호출). 커서를 얻으려고 앞 페이지를 읽는 시간과 응답 해석 시간은 넣지 않는다.
# 이 시간에는 curl 프로세스를 띄우는 비용(리눅스에서 호출마다 수 ms 이하)이 들어 있다. 호출별 client_ms는 curl이 잰 값이라 이 비용이 없다.
run_screen() { # $1=결과 디렉터리, 나머지=호출 번호들
  local dir=$1 idx start end n=0 body page
  shift
  mkdir -p "$dir/http"
  local bodies=() apis=() parts=()
  for idx in "$@"; do
    body=${RENDERED[$idx]}
    page=${CALL_PAGE[$idx]}
    if [ "$page" != - ] && [ "$page" -gt 1 ]; then
      if ! walk_to_page "${CALL_API[$idx]}" "$body" "$page" "$dir/http/walk"; then
        printf '%s||||||%s\n' "${CALL_PART[$idx]}" "$(clean "$RESULT")" >"$dir/res.$n"
        printf 'screen||||||%s\n' "$(clean "$RESULT")" >"$dir/screen"
        return
      fi
      body=$RESULT
    fi
    bodies+=("$body")
    apis+=("${CALL_API[$idx]}")
    parts+=("${CALL_PART[$idx]}")
    n=$((n + 1))
  done
  stamp
  start=$STAMP
  for ((idx = 0; idx < n; idx++)); do
    # 호출이 하나면 백그라운드로 돌리지 않는다(프로세스 하나를 덜 띄워 스크립트 비용을 줄인다).
    if [ "$n" -eq 1 ]; then
      send "${apis[$idx]}" "${bodies[$idx]}" "$dir/http/$idx"
    else
      send "${apis[$idx]}" "${bodies[$idx]}" "$dir/http/$idx" &
    fi
  done
  wait
  stamp
  end=$STAMP
  for ((idx = 0; idx < n; idx++)); do
    parse_one "${parts[$idx]}" "${apis[$idx]}" "$dir/res.$idx" "$dir/http/$idx"
  done
  awk -v s="$start" -v e="$end" 'BEGIN { printf "screen|%.1f|||||\n", (e - s) / 1e6 }' >"$dir/screen"
}

# emit은 사용자 한 명의 한 회차 결과를 CSV 줄로 바꿔 붙이고 결과 디렉터리를 지운다.
# screen 줄: client_ms = 화면이 다 뜬 시간, took·store = 가장 느린 호출의 값, rows = 목록(list·export)
# 또는 한 호출 화면의 그 호출 값, count = 건수 호출의 값, empty = 어느 호출이든 0건이면 yes.
emit() { # $1=결과 디렉터리 $2=사용자 $3=고정 칸(ts..round) $4=cache
  awk -F'|' -v pre="$3" -v user="$2" -v cache="$4" '
    FILENAME ~ /screen$/ { sms = $2; serr = $7; next }
    {
      n++; e = ""
      if ($6 != "") { if ($6 + 0 == 0) e = "yes" } else if ($5 != "" && $5 + 0 == 0) e = "yes"
      if (e == "yes") anyEmpty = "yes"
      if ($3 != "" && (took == "" || $3 + 0 > took + 0)) took = $3
      if ($4 != "" && (store == "" || $4 + 0 > store + 0)) store = $4
      if ($1 == "list" || $1 == "export") rows = $5
      if (n == 1) { firstRows = $5; firstClient = $2 }
      if ($6 != "") cnt = $6
      if ($7 != "") perr = perr (perr == "" ? "" : "; ") $1 ": " $7
      line[n] = pre "," user "," $1 "," $2 "," $3 "," $4 "," $5 "," $6 "," e "," cache "," $7
    }
    END {
      if (rows == "" && n == 1) rows = firstRows
      # 호출이 하나인 화면은 curl이 잰 시간이 곧 화면 시간이다(스크립트 비용이 없다).
      if (n == 1 && serr == "" && firstClient != "") sms = firstClient
      err = (serr != "" ? serr : perr)
      print pre "," user ",screen," sms "," took "," store "," rows "," cnt "," anyEmpty "," cache "," err
      for (i = 1; i <= n; i++) print line[i]
    }' "$1"/res.* "$1/screen" >>"$OUT"
  rm -rf "$1"
}

# 변형 하나를 한 번 돈다. 사용자가 여럿이면(Q11) 같은 때에 화면을 연다.
run_round() { # $1=시나리오 $2=변형 $3=기간 $4=결과량 $5=회차 $6=cache
  local scn=$1 var=$2 per=$3 vol=$4 users=${SCN_USERS[$1]} u idx ts prefix
  ts=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  period_range "$per"
  # 값 고르기는 여기(부모 셸)에서 한다. 백그라운드 화면 안에서 고르면 고른 값 기억(PICKED)이 사라진다.
  RENDERED=()
  for idx in ${VARIANT_CALLS[$scn|$var]}; do
    render "${CALL_BODY[$idx]}" "$per" "$vol"
    RENDERED[idx]=$RESULT
  done
  for ((u = 1; u <= users; u++)); do
    # shellcheck disable=SC2086 # 호출 번호 목록을 낱말로 나눈다
    run_screen "$WORK/u$u" ${VARIANT_CALLS[$scn|$var]} &
  done
  wait
  prefix="$ts,$ENV_NAME,$ENGINE,$LOADED,$EPS,$scn,$var,$5"
  for ((u = 1; u <= users; u++)); do emit "$WORK/u$u" "$u" "$prefix" "$6"; done
}

selected() { # $1=쉼표 목록(빈 값은 전부) $2=값
  [ -z "$1" ] && return 0
  [[ ",$1," == *",$2,"* ]]
}

# print_curl은 변형 하나의 요청을 사람이 복사해 쓸 curl 명령으로 찍는다. 주소는 $SERVER 변수로 남긴다.
print_curl() { # $1=시나리오 $2=변형 $3=기간 $4=결과량
  local idx path page amp=""
  period_range "$3"
  printf '# %s %s — %s\n# 기간 %s ~ %s (event_time)\n' "$1" "$2" "${SCN_NAME[$1]}" "$FROM" "$TO"
  printf 'SERVER=%s\n' "$SERVER"
  if [ "${SCN_SCREEN[$1]}" = concurrent ]; then
    printf '# 화면은 아래 요청을 같은 때에 보낸다(줄 끝 &, 마지막 wait). 화면 시간 = 맨 앞 date부터 wait 뒤 date까지.\n'
    printf 'start=$(date +%%s%%N)\n'
    amp=" &"
  fi
  for idx in ${VARIANT_CALLS[$1|$2]}; do
    render "${CALL_BODY[$idx]}" "$3" "$4"
    path=/api/v1/logs/search
    [ "${CALL_API[$idx]}" = stats ] && path=/api/v1/stats/query
    replace_all "{\"ir\":$RESULT,\"engine\":\"$ENGINE\"}" "'" "'\''"
    page=${CALL_PAGE[$idx]}
    printf '# %s\n' "${CALL_PART[$idx]}"
    if [ "$page" != - ] && [ "$page" -gt 1 ]; then
      printf '# %s번째 페이지: 이 요청을 보내고 응답의 "next_cursor" 값을 본문 ir 안에 "page":{"cursor":"..."}로 넣어 다시 보내기를 %s번 한 뒤, 마지막 요청의 시간을 잰다.\n' \
        "$page" "$((page - 1))"
    fi
    printf "curl -sS -o /dev/null -w %s -X POST \"\$SERVER%s\" -H 'Content-Type: application/json' --data-binary '%s'%s\n" \
      "'%{http_code} %{time_total}s\n'" "$path" "$RESULT" "$amp"
  done
  if [ -n "$amp" ]; then
    printf 'wait; echo "화면 시간: $(( ($(date +%%s%%N) - start) / 1000000 )) ms"\n'
  fi
}

NOTES=()
RENDERED=()

if [ "$MODE" = curl ]; then
  [ -n "${VARIANT_CALLS[$PRINT_SCN|$PRINT_VAR]+x}" ] || die "그런 변형이 없다: $PRINT_SCN $PRINT_VAR (--list 참고)"
  resolve_anchor
  for v in "${VARIANTS[@]}"; do
    IFS='|' read -r scn var per vol <<<"$v"
    [ "$scn|$var" = "$PRINT_SCN|$PRINT_VAR" ] && print_curl "$scn" "$var" "$per" "$vol"
  done
  [ ${#NOTES[@]} -eq 0 ] || printf '# %s\n' "${NOTES[@]}"
  exit 0
fi

# --- 측정 ---------------------------------------------------------------------
if [ ! -s "$OUT" ]; then
  mkdir -p "$(dirname "$OUT")" || die "결과 디렉터리를 만들지 못했다: $OUT"
  printf '%s\n' "$CSV_HEADER" >"$OUT" || die "결과 파일에 쓸 수 없다: $OUT"
elif [ "$(head -n 1 "$OUT")" != "$CSV_HEADER" ]; then
  die "$OUT의 머리글이 이 스크립트와 다르다. 새 파일을 준다"
fi

resolve_anchor
if [ -z "$LOADED" ]; then
  period_range all
  post stats '{"version":"v0","time_range":{"field":"event_time","from":"'"$FROM"'","to":"'"$TO"'"},"aggregation":{"kind":"count"}}' "$WORK/loaded"
  if post_error "$WORK/loaded"; then
    LOADED=$(first_row "$WORK/loaded" | head -n 1)
    is_uint "$LOADED" || LOADED=""
  else
    note "적재 건수를 세지 못했다: $RESULT"
  fi
fi
note "엔진 $ENGINE, 적재 ${LOADED:-?}건, 기간 끝 ${END_SEC:+$(iso_of "$END_SEC")}${END_SEC:-매 회차 지금}, 결과 $OUT"

total=0
for v in "${VARIANTS[@]}"; do
  IFS='|' read -r scn var per vol <<<"$v"
  selected "$ONLY" "$scn" && selected "$PERIODS" "$per" || continue
  [ "$vol" = - ] || selected "$VOLUMES" "$vol" || continue
  total=$((total + 1))
  note "$scn $var — ${SCN_NAME[$scn]}"
  for ((r = 1; r <= WARMUP + REPEAT; r++)); do
    round=$((r - WARMUP))
    [ $r -le "$WARMUP" ] && round="w$r"
    cache=warm
    if [ $r -eq 1 ]; then
      cache=first
      if [ -n "$COLD_CMD" ]; then
        bash -c "$COLD_CMD" || note "--cold-cmd가 실패했다(종료 코드 $?). cache=cold 표시는 그대로 둔다"
        cache=cold
      fi
    fi
    run_round "$scn" "$var" "$per" "$vol" "$round" "$cache"
  done
done
[ "$total" -gt 0 ] || die "고른 조건에 맞는 변형이 없다(--only·--periods·--volumes 확인)"
if [ ${#NOTES[@]} -gt 0 ]; then
  printf '# %s %s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$ENV_NAME" "$ENGINE" >>"$OUT.notes"
  printf '%s\n' "${NOTES[@]}" >>"$OUT.notes"
fi
note "끝: 변형 $total개. 결과 $OUT, 고른 값 ${OUT}.notes. 표로 보기: bench catalog report -in $OUT -out report.md"
