#!/usr/bin/env bash
# I1 측정 패키지 실행기. 패키지 폴더에서 이 파일 하나를 돌리면 D1(ingest 언어)·D3(저장소)
# 측정을 하고 리포트(report.md)를 만든다. 인터넷이 필요 없다.
#
#   ./run-bench.sh                 # bench.conf 그대로
#   BENCH_CONF=my.conf ./run-bench.sh
#
# 결과 폴더 ($DATA_DIR/results/<시각>/):
#   report.md                      bench report가 만든 리포트
#   r<N>/env.json                  측정 환경
#   r<N>/bench.conf.used           실제로 쓴 설정
#   r<N>/d1/<go|java>/{max,steady}.{result,watch}.json, *.gen-<장비>.json
#   r<N>/d3/<clickhouse|lucene>/<기간>.{load,watch,fresh,query}.json, restart.json
#   r<N>/logs/                     프로세스 로그
#
# 왜 셸인가: 어플라이언스에 Go·jq가 없을 수 있다. 값 읽기·계산은 패키지의 bench가 한다.
set -euo pipefail

PKG=$(cd "$(dirname "$0")" && pwd)
CONF=${BENCH_CONF:-$PKG/bench.conf}
[ -f "$CONF" ] || { echo "설정 파일이 없다: $CONF" >&2; exit 2; }
# shellcheck source=/dev/null
. "$CONF"

: "${DATA_DIR:?DATA_DIR가 필요하다}" "${REPEAT:=2}" "${PHASES:=d1 d3}" "${DISK:=auto}"
: "${CH_MODE:=binary}" "${CH_HTTP_PORT:=28123}" "${CH_NATIVE_PORT:=29000}" "${CH_URL:=}" "${CH_USER:=bench}"
: "${STORE_MEM_MB:=4096}" "${INGEST_JAVA_HEAP_MB:=1024}" "${SERVER_HEAP_MB:=1024}"
: "${D1_LANGS:=go java}" "${D1_MAX_SECONDS:=60}" "${D1_MAX_EPS:=0}" "${D1_STEADY_EPS:=20000}" "${D1_STEADY_SECONDS:=60}"
: "${D3_ENGINES:=clickhouse lucene}" "${D3_SPANS:=1 30 90}" "${EVENTS_PER_DAY:=1000000}" "${D3_LOAD_EPS:=2000}"
: "${QUERY_ITERATIONS:=20}" "${QUERY_WARMUP:=2}" "${Q11_USERS:=5}" "${Q11_WIDGETS:=10}" "${Q11_ROUNDS:=5}"
: "${FRESH_SECONDS:=30}" "${RESTART_TEST:=1}" "${LOGGEN_WORKERS:=2}" "${DRAIN_TIMEOUT:=900}"
# I4: 저장 경로별 수신(ingest-go → ClickHouse / → Lucene), 카운터 레코드 채우기, 질의 뒤 훅.
: "${D1S_STORES:=clickhouse lucene}" "${D1S_STEADY_EPS:=20000}" "${D1S_STEADY_SECONDS:=300}"
# SERVER_HOST: 질의 API가 받을 주소. WSL에서 Windows 쪽 도구(화면 불러오기, i4-hook.sh)가 부르려면 0.0.0.0(WSL 가상망에서만 닿는다).
: "${SERVER_HOST:=127.0.0.1}"
: "${D3_COUNTERS:=0}" "${COUNTER_DEVICES:=2}" "${COUNTER_INTERVAL:=300s}" "${D3_HOOK:=}"
# C8: Journal 저장 모드 비교(performance=tmpfs / durable=디스크). 단계 eps 0은 제한 없음(최대).
: "${JM_MODES:=performance durable}" "${JM_STEPS:=5000 10000 20000 0}" "${JM_SECONDS:=120}"
: "${JM_TMPFS:=/dev/shm/clips-bench-jm}" "${JM_LOSS:=1}" "${JM_LOSS_EPS:=10000}" "${JM_LOSS_SECONDS:=60}" "${JM_DB_DOWN_SECONDS:=20}"
# JM_STORE=0: 저장 소비자 없이 수신 + Journal만 잰다. 이 PC처럼 저장소가 먼저 막혀 e2e 숫자가 모드 차이를 가릴 때 쓴다(결과는 jm-recv/).
: "${JM_STORE:=1}"

BIN=$PKG/bin
BENCH=$BIN/bench
[ -d "$PKG/jdk" ] && export JAVA_HOME=$PKG/jdk PATH=$PKG/jdk/bin:$PATH

# 장비 종류별 리스너와 씨앗 장비.
# ingest-go(D4~)는 리스너가 장비 종류를 모른다 — 줄의 장비를 씨앗 장비가 정한다(docs/spec/ingest-config.md §4.2).
# 모두 127.0.0.1에서 보내므로 NGFW·IPS는 syslog 호스트 이름(loggen이 RFC 5424 HOSTNAME에 "<장비 종류>-NN"을 적는다,
# 장비 수 = --device-cardinality)으로, 봉투가 없는 DDOS는 출발지 IP로 가른다. IPS 줄에는 봉투가 없어 loggen이 붙이게 한다.
# ingest-java(E)는 아직 옛 모델(리스너 device_type)이라 그 칸을 함께 둔다 — ingest-go는 경고를 남기고 무시한다.
DEVICES=(NGFW DDOS IPS)
declare -A DEV_PORT=([NGFW]=15601 [DDOS]=15602 [IPS]=15604)
declare -A DEV_ID=([NGFW]=1 [DDOS]=2 [IPS]=3)
declare -A DEV_LOGGEN_ARGS=([NGFW]="" [DDOS]="" [IPS]="--syslog-header always")
LOGGEN_DEVICES=4 # loggen --device-cardinality. 호스트 이름 <종류>-01..04
declare -A DEV_MODULES=([NGFW]=traffic_allow,traffic_deny,security_ips [DDOS]=dpxIps,Attack_Start,Attack_End
  [IPS]=Aips_Event)
SERVER_PORT=18080
LUCENE_PORT=19201
declare -A METRICS_PORT=([go]=9101 [java]=9102)

declare -A PIDS=()
log() { printf '%s %s\n' "$(date -u +%H:%M:%S)" "$*" | tee -a "$RUN/run.log" >&2; }
die() { log "오류: $*"; exit 1; }

# ---- 프로세스 ----

start_proc() { # 이름 로그파일 명령...
  local name=$1 logf=$2; shift 2
  "$@" >"$logf" 2>&1 &
  PIDS[$name]=$!
  log "시작 $name (pid ${PIDS[$name]})"
}

stop_proc() { # 이름 [신호]
  local name=$1 sig=${2:-TERM} pid=${PIDS[$1]:-}
  [ -n "$pid" ] || return 0
  kill "-$sig" "$pid" 2>/dev/null || true
  for _ in $(seq 1 60); do kill -0 "$pid" 2>/dev/null || break; sleep 0.5; done
  kill -KILL "$pid" 2>/dev/null || true
  wait "$pid" 2>/dev/null || true
  unset "PIDS[$name]"
}

cleanup() {
  local n
  for n in "${!PIDS[@]}"; do stop_proc "$n"; done
}
trap cleanup EXIT
trap 'exit 130' INT TERM

wait_http() { # URL 제한초
  local url=$1 limit=${2:-120} i
  for i in $(seq 1 "$((limit * 2))"); do
    curl -fsS -o /dev/null --max-time 2 "$url" 2>/dev/null && return 0
    sleep 0.5
  done
  return 1
}

# ---- ClickHouse ----
# 비밀번호는 실행마다 새로 만들고 파일(600)로만 넘긴다. 명령줄·로그에 쓰지 않는다.

CH_HDR=
ch_setup_secret() {
  CH_HDR=$DATA_DIR/.ch-headers
  umask 077
  if [ "$CH_MODE" = binary ]; then
    CH_PASS=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
    CH_URL=http://127.0.0.1:$CH_HTTP_PORT
  else
    [ -n "${BENCH_CH_PASSWORD:-}" ] || die "external 모드는 환경 변수 BENCH_CH_PASSWORD가 필요하다"
    [ -n "$CH_URL" ] || die "external 모드는 CH_URL이 필요하다"
    CH_PASS=$BENCH_CH_PASSWORD
  fi
  printf 'X-ClickHouse-User: %s\nX-ClickHouse-Key: %s\n' "$CH_USER" "$CH_PASS" >"$CH_HDR"
  umask 022
  export BENCH_CH_SECRET=$CH_PASS            # ingest가 password_env로 읽는다
  export DATA_STORE_CLICKHOUSE_PASSWORD=$CH_PASS  # server가 읽는다
}

ch_start() {
  [ "$CH_MODE" = binary ] || { wait_http "$CH_URL/ping" 30 || die "ClickHouse($CH_URL)에 닿지 않는다"; return; }
  [ -x "$BIN/clickhouse" ] || die "bin/clickhouse가 없다. 패키지를 --clickhouse로 만들거나 CH_MODE=external"
  local d=$DATA_DIR/clickhouse
  rm -rf "$d"; mkdir -p "$d/data" "$d/tmp" "$d/user_files" "$d/log"
  local sha
  sha=$(printf '%s' "$CH_PASS" | sha256sum | cut -d' ' -f1)
  cat >"$d/config.xml" <<EOF
<clickhouse>
  <logger><level>warning</level><log>$d/log/server.log</log><errorlog>$d/log/error.log</errorlog><size>100M</size><count>2</count></logger>
  <http_port>$CH_HTTP_PORT</http_port>
  <tcp_port>$CH_NATIVE_PORT</tcp_port>
  <listen_host>127.0.0.1</listen_host>
  <path>$d/data/</path>
  <tmp_path>$d/tmp/</tmp_path>
  <user_files_path>$d/user_files/</user_files_path>
  <max_server_memory_usage>$((STORE_MEM_MB * 1024 * 1024))</max_server_memory_usage>
  <mark_cache_size>268435456</mark_cache_size>
  <uncompressed_cache_size>268435456</uncompressed_cache_size>
  <user_directories><users_xml><path>$d/users.xml</path></users_xml></user_directories>
  <trace_log remove="1"/><text_log remove="1"/><metric_log remove="1"/><asynchronous_metric_log remove="1"/>
</clickhouse>
EOF
  cat >"$d/users.xml" <<EOF
<clickhouse>
  <profiles><default/></profiles>
  <quotas><default/></quotas>
  <users>
    <$CH_USER>
      <password_sha256_hex>$sha</password_sha256_hex>
      <networks><ip>127.0.0.1</ip><ip>::1</ip></networks>
      <profile>default</profile><quota>default</quota>
    </$CH_USER>
  </users>
</clickhouse>
EOF
  chmod 600 "$d/users.xml"
  ch_launch
}

# ch_launch는 ch_start가 쓴 설정으로 서버만 띄운다. 데이터는 그대로다(C8 DB 재시작 시험).
ch_launch() {
  # watchdog을 끈다: 켜 두면 받은 pid가 감시 부모(약 118 MiB, CPU 0)이고 서버는 그 자식이라
  # bench watch가 서버가 아닌 부모를 잰다(I1 WSL 1차 §3.2).
  CLICKHOUSE_WATCHDOG_ENABLE=0 start_proc clickhouse "$RUN/logs/clickhouse.log" "$BIN/clickhouse" server --config-file="$DATA_DIR/clickhouse/config.xml"
  wait_http "$CH_URL/ping" 60 || die "ClickHouse가 뜨지 않았다(logs/clickhouse.log)"
}

ch_stop() { [ "$CH_MODE" = binary ] && stop_proc clickhouse; return 0; }

chq() { # SQL [DB]
  local db=${2:-default}
  curl -fsS --max-time 600 -H "@$CH_HDR" --data-binary "$1" "$CH_URL/?database=$db"
}

ch_fresh_db() { # DB — 측정용 DB만 지우고 만든다(이름이 bench_로 시작해야 한다)
  case $1 in bench_*) ;; *) die "측정 DB 이름은 bench_로 시작해야 한다: $1" ;; esac
  chq "DROP DATABASE IF EXISTS $1 SYNC" >/dev/null
  chq "CREATE DATABASE $1" >/dev/null
  local t; t=$(mktemp -d)
  # schema/ddl/clickhouse/README.md §2: '--' 줄을 버리고 ";\n"으로 가르면 문 하나씩이다.
  grep -v '^--' "$PKG/schema/ddl/clickhouse/create.sql" | awk -v dir="$t" 'BEGIN{RS=";\n"} NF{f=sprintf("%s/%04d.sql",dir,NR); printf "%s", $0 > f; close(f)}'
  local s
  for s in "$t"/*.sql; do chq "$(cat "$s")" "$1" >/dev/null; done
  rm -rf "$t"
}

ch_count() { chq "SELECT count() FROM merge(currentDatabase(), '^log_')" "$1"; }
ch_bytes() { chq "SELECT sum(bytes_on_disk) FROM system.parts WHERE database = currentDatabase() AND active" "$1"; }

# ---- ingest·store-lucene·server ----

write_ingest_conf() { # 파일 언어 journal CH_DB(비면 저장 소비자 없음)
  local f=$1 lang=$2 journal=$3 db=$4 store="" l="" dev
  if [ -n "$db" ]; then
    store=",
    \"data.store.clickhouse.url\": \"$CH_URL\",
    \"data.store.clickhouse.database\": \"$db\",
    \"data.store.clickhouse.user\": \"$CH_USER\",
    \"data.store.clickhouse.password_env\": \"BENCH_CH_SECRET\""
  fi
  # C8: JM_JOURNAL_MODE·JM_JOURNAL_SPILL로 저장 모드를 고른다. 주지 않으면 지금까지처럼 durable이다 —
  # 다른 단계(d1·d1s·d3)의 숫자가 이 작업 전과 같은 조건으로 남게 한다.
  local jmode=${JM_JOURNAL_MODE:-durable} jspill=""
  [ "$jmode" = performance ] && jspill="
    \"data.journal.spill_root\": \"${JM_JOURNAL_SPILL:?performance 모드에는 JM_JOURNAL_SPILL이 필요하다}\","
  local d="" match i hosts
  for dev in "${DEVICES[@]}"; do
    [ -n "$l" ] && l="$l,"
    l="$l
    {\"id\": \"$(echo "$dev" | tr 'A-Z' 'a-z')-tcp\", \"protocol\": \"tcp\", \"bind\": \"127.0.0.1\", \"port\": ${DEV_PORT[$dev]}, \"device_type\": \"$dev\"}"
    if [ "$dev" = DDOS ]; then
      match='"source_ips": ["127.0.0.1"]'
    else
      hosts=""
      for ((i = 1; i <= LOGGEN_DEVICES; i++)); do
        [ -n "$hosts" ] && hosts="$hosts, "
        hosts="$hosts$(printf '"%s-%02d"' "$dev" "$i")"
      done
      match="\"ident_mode\": \"hostname_first\", \"allowed_sources\": [\"127.0.0.1\"], \"source_ips\": [], \"hostnames\": [$hosts]"
    fi
    [ -n "$d" ] && d="$d,"
    d="$d
    {\"id\": ${DEV_ID[$dev]}, \"name\": \"bench-$(echo "$dev" | tr 'A-Z' 'a-z')\", \"device_type\": \"$dev\", $match}"
  done
  # 씨앗 장비는 ingest-go만 읽는다(ingest-java 설정 형식에는 없는 칸이다).
  local devices=""
  [ "$lang" = go ] && devices=",
  \"devices\": [$d
  ]"
  cat >"$f" <<EOF
{
  "settings": {
    "data.journal.root": "$journal",
    "data.journal.mode": "$jmode",$jspill
    "data.ingest.metrics_addr": "127.0.0.1:${METRICS_PORT[$lang]}"$store
  },
  "listeners": [$l
  ]$devices
}
EOF
}

start_ingest() { # 언어 conf
  local lang=$1 conf=$2
  if [ "$lang" = go ]; then
    start_proc ingest "$RUN/logs/ingest-go-$TAG.log" "$BIN/ingest-go" -config "$conf"
  else
    JAVA_OPTS="-Xms${INGEST_JAVA_HEAP_MB}m -Xmx${INGEST_JAVA_HEAP_MB}m" \
      start_proc ingest "$RUN/logs/ingest-java-$TAG.log" "$PKG/java/ingest-java/bin/ingest-java" -config "$conf"
  fi
  INGEST_METRICS=http://127.0.0.1:${METRICS_PORT[$lang]}/internal/metrics
  wait_http "$INGEST_METRICS" 120 || die "ingest-$lang가 뜨지 않았다(logs/)"
}

start_lucene() { # journal index
  JAVA_OPTS="-Xms${STORE_MEM_MB}m -Xmx${STORE_MEM_MB}m" \
    start_proc lucene "$RUN/logs/store-lucene-$TAG.log" "$PKG/java/store-lucene/bin/store-lucene" \
    "--data.journal.primary_root=$1" "--data.store.lucene.index_dir=$2" \
    "--data.store.lucene.port=$LUCENE_PORT" "--data.store.lucene.retention=P120D"
  LUCENE_METRICS=http://127.0.0.1:$LUCENE_PORT/internal/metrics
  wait_http "$LUCENE_METRICS" 120 || die "store-lucene이 뜨지 않았다(logs/)"
}

start_server() { # 엔진 [CH_DB]
  local conf=$DATA_DIR/server.properties
  cat >"$conf" <<EOF
platform.http.host=$SERVER_HOST
platform.http.port=$SERVER_PORT
data.query.engines=$1
data.query.engines.lucene.url=http://127.0.0.1:$LUCENE_PORT
data.store.clickhouse.url=$CH_URL
data.store.clickhouse.database=${2:-bench_unused}
data.store.clickhouse.user=$CH_USER
EOF
  JAVA_OPTS="-Xms${SERVER_HEAP_MB}m -Xmx${SERVER_HEAP_MB}m" \
    start_proc server "$RUN/logs/server-$TAG.log" "$PKG/java/clips-server/bin/clips-server" --config "$conf"
  SERVER=http://127.0.0.1:$SERVER_PORT
  # 질의 경로가 POST뿐이라 TCP 연결로 기동을 본다.
  local i
  for i in $(seq 1 240); do
    curl -s -o /dev/null --max-time 2 "$SERVER/" && return 0
    kill -0 "${PIDS[server]}" 2>/dev/null || die "server가 죽었다(logs/server-$TAG.log)"
    sleep 0.5
  done
  die "server가 뜨지 않았다"
}

# ---- 부하 ----

# loggen을 장비 종류마다 하나씩 동시에 돌린다. eps는 4로 나눈다.
#   run_loggen 접두어 live <초> <총eps|0>
#   run_loggen 접두어 backfill <시작> <끝> <총건수>
run_loggen() {
  local prefix=$1 mode=$2 dev pids=() args
  for dev in "${DEVICES[@]}"; do
    args=(--proto tcp --addr "127.0.0.1:${DEV_PORT[$dev]}" --module "${DEV_MODULES[$dev]}"
      --workers "$LOGGEN_WORKERS" --json --schema "$PKG/schema/log-schema.json" --device-cardinality "$LOGGEN_DEVICES")
    # shellcheck disable=SC2206 # 장비 종류별 추가 인자는 빈칸으로 나눈 단어 목록이다
    [ -n "${DEV_LOGGEN_ARGS[$dev]}" ] && args+=(${DEV_LOGGEN_ARGS[$dev]})
    if [ "$mode" = live ]; then
      args+=(--duration "${3}s")
      [ "$4" -gt 0 ] && args+=(--eps "$(($4 / ${#DEVICES[@]}))")
    else
      args+=(--start "$3" --end "$4" --count "$(($5 / ${#DEVICES[@]}))")
    fi
    "$BIN/loggen" "${args[@]}" >"$prefix.gen-$dev.json" 2>>"$RUN/logs/loggen.log" &
    pids+=($!)
  done
  # I4: 같은 구간의 카운터·상태 레코드(log_metrics, DDOS 장비 — 봉투 없는 DDOS는 출발지 IP로 가른다).
  # 요약을 gen-COUNTERS.json에 두어 sent_of(보낸 건수 합)에 함께 들어간다.
  # 공격 길이(30~90분)는 주기 이상이어야 한다(loggen 검사) — COUNTER_INTERVAL을 30분보다 길게 주지 않는다.
  if [ "$mode" = backfill ] && [ "$D3_COUNTERS" = 1 ]; then
    "$BIN/loggen" counters --proto tcp --addr "127.0.0.1:${DEV_PORT[DDOS]}" --schema "$PKG/schema/log-schema.json" \
      --devices "$COUNTER_DEVICES" --interval "$COUNTER_INTERVAL" --attack-min 30m --attack-max 90m \
      --start "$3" --end "$4" --json \
      >"$prefix.gen-COUNTERS.json" 2>>"$RUN/logs/loggen.log" &
    pids+=($!)
  fi
  local p rc=0
  for p in "${pids[@]}"; do wait "$p" || rc=1; done
  [ $rc -eq 0 ] || { log "loggen 실패(logs/loggen.log)"; return 1; }
}

# 배경 부하: 질의·회복 측정 동안 정속으로 건다. 서브셸이라 EXIT 트랩(정리)을 풀어 둔다 —
# 안 풀면 서브셸이 끝날 때 부모의 측정 대상 프로세스를 죽인다.
BG=
bg_loggen() { # 접두어 최대초
  ( trap - EXIT INT TERM; run_loggen "$1" live "$2" "$D3_LOAD_EPS" || true ) &
  BG=$!
}

# loggen은 SIGTERM에도 그때까지의 요약을 쓴다.
bg_stop() {
  [ -n "$BG" ] || return 0
  pkill -TERM -P "$BG" 2>/dev/null || true
  wait "$BG" 2>/dev/null || true
  BG=
}

# generated_events_total은 끝까지 나간 이벤트만 센다. loggen은 수신이 느리면 나아가는 동안 기다리고,
# 연결이 끊기면 다시 연결해 남은 이벤트만 보낸다. 끝내 못 보낸 건수는 stream.failed_events_total(건 단위)에
# 따로 있다. 다 들어갔는지는 목표 건수(target)로 따로 본다.
sent_of() { # 접두어 → 끝까지 나간 건수
  local files gen
  files=$(ls "$1".gen-*.json | paste -sd,)
  gen=$("$BENCH" metric -file "$files" -suffix generated_events_total)
  echo "${gen%.*}"
}

errs_of() { # 접두어 → 전송 실패 배치 수
  local files err
  files=$(ls "$1".gen-*.json | paste -sd,)
  err=$("$BENCH" metric -file "$files" -suffix send_errors_total)
  echo "${err%.*}"
}

# 저장 완료를 기다린다. 기대 건수에 닿거나, 소비자 지연이 0이고 건수가 15초 동안 그대로면 끝.
# 결과: DRAINED(true|false), DRAIN_SECONDS, STORED
wait_drain() { # 기대건수 건수함수 [지연URL]
  local want=$1 countf=$2 lagurl=${3:-} start last="" same=0 lag
  start=$(date +%s)
  DRAINED=false
  while :; do
    STORED=$($countf)
    if [ "$STORED" -ge "$want" ]; then
      # 건수만 보면 일찍 끝난다: ClickHouse 행 수는 펼친 행(expand)까지, Lucene은 문서 수라 보낸 이벤트보다 많을 수 있다.
      # 저장 소비자의 밀린 레코드가 1,000 아래로 내려올 때까지 더 기다린다 — 안 그러면 다음 단계(검색 가능 지연·질의)가
      # 밀린 300만 건을 안고 시작한다(I4 첫 30d: 두 엔진 모두 지연 측정이 비었다).
      lag=0
      if [ -n "$lagurl" ]; then
        lag=$("$BENCH" metric -url "$lagurl" -suffix "[store].lag_records" -agg max 2>/dev/null || echo null)
        [ "$lag" = null ] && lag=0
      fi
      if [ "${lag%.*}" -lt 1000 ]; then DRAINED=true; break; fi
      [ $(($(date +%s) - start)) -ge "$DRAIN_TIMEOUT" ] && break
      sleep 1
      continue
    fi
    lag=0
    if [ -n "$lagurl" ]; then
      lag=$("$BENCH" metric -url "$lagurl" -suffix "[store].lag_records" -agg max 2>/dev/null || echo null)
      [ "$lag" = null ] && lag=0
    fi
    if [ "$STORED" = "$last" ] && [ "${lag%.*}" -eq 0 ]; then
      same=$((same + 1))
      [ $same -ge 15 ] && { DRAINED=true; break; }
    else
      same=0
    fi
    last=$STORED
    [ $(($(date +%s) - start)) -ge "$DRAIN_TIMEOUT" ] && break
    sleep 1
  done
  DRAIN_SECONDS=$(($(date +%s) - start))
}

# loggen TCP 전송의 기다림·재연결·실패 수(모든 장비 합)를 step JSON 조각으로 낸다. 옛 loggen이라
# 값이 없으면 null이다(리포트가 "기록 없음"으로 다룬다).
stream_of() { # 접두어 → "failed_events": .., "reconnects": .., ...
  local files k v out=""
  files=$(ls "$1".gen-*.json | paste -sd,)
  for k in failed_events reconnects retries truncated_frames slow_writes; do
    v=$("$BENCH" metric -file "$files" -suffix "stream.${k}_total")
    out="$out${out:+, }\"$k\": ${v%.*}"
  done
  echo "$out"
}

# 열 번째 인자는 반드시 ${10}으로 쓴다. $10은 "$1 다음에 0"이라 파일 경로가 JSON에 들어가
# 결과 파일 전체가 깨진다(I1 WSL 재측정 2026-12-03: 적재 표·D1 지속 eps가 비었다).
# tools/bench/i1_test.go가 이 함수를 그대로 돌려 JSON으로 읽히는지 본다.
write_step() { # 파일 seconds sent stored_before target_eps store_bytes journal_bytes [target send_errors stream조각]
  cat >"$1" <<EOF
{"seconds": $2, "drain_seconds": $DRAIN_SECONDS, "drained": $DRAINED, "sent": $3, "stored": $STORED,
 "stored_before": $4, "target_eps": $5, "store_bytes": ${6:-0}, "journal_bytes": ${7:-0},
 "target": ${8:-0}, "send_errors": ${9:-0}${10:+, ${10}}}
EOF
}

start_watch() { # 출력 추가인자...
  local out=$1; shift
  local dargs=()
  [ -n "$WATCH_DISK" ] && dargs=(-disk "$WATCH_DISK")
  start_proc watch "$RUN/logs/watch.log" "$BENCH" watch -out "$out" "${dargs[@]}" "$@"
}

du_bytes() { du -sb "$1" 2>/dev/null | cut -f1 || echo 0; }

# ---- D1: ingest 언어 ----

phase_d1() {
  local lang dir db journal t0 before sent
  for lang in $D1_LANGS; do
    TAG=d1-$lang
    dir=$RUN/d1/$lang; mkdir -p "$dir"
    db=bench_d1_$lang; journal=$DATA_DIR/journal-d1-$lang
    log "D1 $lang: 준비"
    rm -rf "$journal"; mkdir -p "$journal"
    ch_fresh_db "$db"
    write_ingest_conf "$DATA_DIR/ingest-$lang.json" "$lang" "$journal" "$db"
    start_ingest "$lang" "$DATA_DIR/ingest-$lang.json"
    cnt() { ch_count "$db"; }

    log "D1 $lang: 최대 부하 ${D1_MAX_SECONDS}s"
    before=$(cnt)
    start_watch "$dir/max.watch.json" -target "ingest=$INGEST_METRICS" -pid "ingest=${PIDS[ingest]}"
    run_loggen "$dir/max" live "$D1_MAX_SECONDS" "$D1_MAX_EPS" || die "loggen"
    sent=$(sent_of "$dir/max")
    wait_drain $((before + sent)) cnt "$INGEST_METRICS"
    stop_proc watch
    write_step "$dir/max.result.json" "$D1_MAX_SECONDS" "$sent" "$before" "$D1_MAX_EPS" 0 0 0 "$(errs_of "$dir/max")" "$(stream_of "$dir/max")"
    log "D1 $lang: 최대 부하 보냄 $sent, 저장 $((STORED - before)), 밀림 해소 ${DRAIN_SECONDS}s"

    log "D1 $lang: 정속 ${D1_STEADY_EPS} eps ${D1_STEADY_SECONDS}s"
    before=$STORED
    start_watch "$dir/steady.watch.json" -target "ingest=$INGEST_METRICS" -pid "ingest=${PIDS[ingest]}"
    run_loggen "$dir/steady" live "$D1_STEADY_SECONDS" "$D1_STEADY_EPS" || die "loggen"
    sent=$(sent_of "$dir/steady")
    wait_drain $((before + sent)) cnt "$INGEST_METRICS"
    stop_proc watch
    write_step "$dir/steady.result.json" "$D1_STEADY_SECONDS" "$sent" "$before" "$D1_STEADY_EPS" 0 0 0 "$(errs_of "$dir/steady")" "$(stream_of "$dir/steady")"

    stop_proc ingest
    rm -rf "$journal"
    chq "DROP DATABASE IF EXISTS $db SYNC" >/dev/null
  done
}

# ---- D1S: 저장 경로별 수신 (I4) ----
# ingest-go 하나로 받고 저장소만 바꾼다: ClickHouse(ingest 안의 저장 소비자가 INSERT) / Lucene(store-lucene이 Journal을 읽어 색인).
# D1(언어 비교)과 같은 최대·정속 부하에 정속은 더 길게(기본 5분) — "오래 버티는 속도"와 유실을 본다.
# 결과: d1s/<저장소>/{max,steady}.{result,watch}.json — 정해진 이름이라 bench report는 읽지 않는다(I4 리포트가 직접 읽는다).

phase_d1s() {
  local store dir db journal index before sent storepid
  for store in $D1S_STORES; do
    TAG=d1s-$store
    dir=$RUN/d1s/$store; mkdir -p "$dir"
    db=bench_d1s; journal=$DATA_DIR/journal-d1s; index=$DATA_DIR/lucene-index-d1s
    log "D1S $store: 준비"
    rm -rf "$journal" "$index"; mkdir -p "$journal" "$index"
    if [ "$store" = clickhouse ]; then
      ch_start
      ch_fresh_db "$db"
      write_ingest_conf "$DATA_DIR/ingest-d1s.json" go "$journal" "$db"
      start_ingest go "$DATA_DIR/ingest-d1s.json"
      storepid=${PIDS[clickhouse]:-}
      cnt() { ch_count bench_d1s; }
      LAGURL=$INGEST_METRICS
    else
      ch_stop
      write_ingest_conf "$DATA_DIR/ingest-d1s.json" go "$journal" ""
      # ingest가 먼저다 — store-lucene은 writer가 스트림을 연 뒤(Journal 세대 파일이 생긴 뒤)에만 소비를 시작한다(C7).
      start_ingest go "$DATA_DIR/ingest-d1s.json"
      start_lucene "$journal" "$index"
      storepid=${PIDS[lucene]}
      cnt() { local v; v=$("$BENCH" metric -url "$LUCENE_METRICS" -suffix "[store_insert].events_total"); [ "$v" = null ] && v=0; echo "${v%.*}"; }
      LAGURL=$LUCENE_METRICS
    fi
    local wargs=(-target "ingest=$INGEST_METRICS" -pid "ingest=${PIDS[ingest]}")
    [ -n "$storepid" ] && wargs+=(-pid "store=$storepid" -sum "storecost=store,ingest")
    [ "$store" = lucene ] && wargs+=(-target "lucene=$LUCENE_METRICS")

    log "D1S $store: 최대 부하 ${D1_MAX_SECONDS}s"
    before=$(cnt)
    start_watch "$dir/max.watch.json" "${wargs[@]}"
    run_loggen "$dir/max" live "$D1_MAX_SECONDS" "$D1_MAX_EPS" || die "loggen"
    sent=$(sent_of "$dir/max")
    wait_drain $((before + sent)) cnt "$LAGURL"
    stop_proc watch
    write_step "$dir/max.result.json" "$D1_MAX_SECONDS" "$sent" "$before" "$D1_MAX_EPS" 0 "$(du_bytes "$journal")" 0 "$(errs_of "$dir/max")" "$(stream_of "$dir/max")"
    log "D1S $store: 최대 부하 보냄 $sent, 저장 $((STORED - before)), 밀림 해소 ${DRAIN_SECONDS}s"

    log "D1S $store: 정속 ${D1S_STEADY_EPS} eps ${D1S_STEADY_SECONDS}s"
    before=$STORED
    start_watch "$dir/steady.watch.json" "${wargs[@]}"
    run_loggen "$dir/steady" live "$D1S_STEADY_SECONDS" "$D1S_STEADY_EPS" || die "loggen"
    sent=$(sent_of "$dir/steady")
    wait_drain $((before + sent)) cnt "$LAGURL"
    stop_proc watch
    write_step "$dir/steady.result.json" "$D1S_STEADY_SECONDS" "$sent" "$before" "$D1S_STEADY_EPS" 0 "$(du_bytes "$journal")" 0 "$(errs_of "$dir/steady")" "$(stream_of "$dir/steady")"
    log "D1S $store: 정속 보냄 $sent, 저장 $((STORED - before)), 밀림 해소 ${DRAIN_SECONDS}s"

    stop_proc ingest; stop_proc lucene
    if [ "$store" = clickhouse ]; then chq "DROP DATABASE IF EXISTS $db SYNC" >/dev/null; ch_stop; fi
    rm -rf "$journal" "$index"
  done
}

# ---- D3: 저장소 ----

phase_d3() {
  local eng dir db journal index span prev now from to count before t0 sent sbytes
  for eng in $D3_ENGINES; do
    TAG=d3-$eng
    dir=$RUN/d3/$eng; mkdir -p "$dir"
    db=bench_d3; journal=$DATA_DIR/journal-d3; index=$DATA_DIR/lucene-index
    rm -rf "$journal" "$index"; mkdir -p "$journal" "$index"
    log "D3 $eng: 준비"
    if [ "$eng" = clickhouse ]; then
      ch_start
      ch_fresh_db "$db"
      write_ingest_conf "$DATA_DIR/ingest-d3.json" go "$journal" "$db"
      cnt() { ch_count bench_d3; }
      bytesf() { ch_bytes bench_d3; }
      LAGURL=
    else
      # Lucene 측정 중에는 ClickHouse를 내린다(메모리를 같은 조건으로).
      ch_stop
      write_ingest_conf "$DATA_DIR/ingest-d3.json" go "$journal" ""
      # ingest가 먼저다 — store-lucene은 writer가 스트림을 연 뒤(Journal 세대 파일이 생긴 뒤)에만 소비를 시작한다(C7).
      # 전에는 store-lucene을 먼저 띄워 C7 뒤로 D3 Lucene이 시작하지 못했다(I4에서 찾음).
      start_ingest go "$DATA_DIR/ingest-d3.json"
      start_lucene "$journal" "$index"
      cnt() { local v; v=$("$BENCH" metric -url "$LUCENE_METRICS" -suffix "[store_insert].events_total"); [ "$v" = null ] && v=0; echo "${v%.*}"; }
      bytesf() { du_bytes "$index"; }
      LAGURL=$LUCENE_METRICS
    fi
    [ "$eng" = clickhouse ] && start_ingest go "$DATA_DIR/ingest-d3.json"
    [ -n "$LAGURL" ] || LAGURL=$INGEST_METRICS
    start_server "$eng" "$db"

    prev=0
    for span in $D3_SPANS; do
      now=$(date -u +%s)
      # 보관 기간(트래픽 90일) 끝에 걸리지 않게 가장 오래된 끝을 1시간 안쪽으로 둔다(F9 event_time_out_of_range).
      from=$(date -u -d "@$((now - span * 86400 + 3600))" +%Y-%m-%dT%H:%M:%SZ)
      to=$(date -u -d "@$((now - prev * 86400))" +%Y-%m-%dT%H:%M:%SZ)
      count=$(((span - prev) * EVENTS_PER_DAY))
      log "D3 $eng ${span}d: $from ~ $to 에 $count 건 채움"
      before=$(cnt)
      start_watch "$dir/${span}d.loadwatch.json" -target "ingest=$INGEST_METRICS"
      t0=$(date +%s.%N)
      run_loggen "$dir/${span}d.load" backfill "$from" "$to" "$count" || die "loggen"
      sent=$(sent_of "$dir/${span}d.load")
      local secs; secs=$(awk -v a="$t0" -v b="$(date +%s.%N)" 'BEGIN{printf "%.3f", b-a}')
      wait_drain $((before + sent)) cnt "$LAGURL"
      stop_proc watch
      sbytes=$(bytesf)
      local errs; errs=$(errs_of "$dir/${span}d.load")
      write_step "$dir/${span}d.load.json" "$secs" "$sent" "$before" 0 "${sbytes:-0}" "$(du_bytes "$journal")" "$count" "$errs" "$(stream_of "$dir/${span}d.load")"
      log "D3 $eng ${span}d: 저장 $STORED, 디스크 ${sbytes}B, 밀림 해소 ${DRAIN_SECONDS}s"
      # 목표와 맞춘다. loggen이 끝내 못 보낸 건(재연결·시간 상한 초과)이나 연결이 끊길 때 버퍼에 있던 건이면
      # 목표보다 적게 들어간다. 수신이 느린 것만으로는 모자라지 않는다(loggen이 기다린다).
      [ $((STORED - before)) -lt "$count" ] && log "경고: D3 $eng ${span}d 목표 $count건 중 $((count - STORED + before))건이 저장되지 않았다(loggen 전송 실패 배치 $errs, $(stream_of "$dir/${span}d.load"); logs/ 확인)"

      log "D3 $eng ${span}d: 수신 부하 ${D3_LOAD_EPS} eps 아래에서 질의"
      local qsecs=$((FRESH_SECONDS + 7200))
      local storepid=${PIDS[clickhouse]:-${PIDS[lucene]:-}}
      local wargs=(-target "ingest=$INGEST_METRICS" -pid "ingest=${PIDS[ingest]}" -pid "server=${PIDS[server]}")
      # 저장 비용 = 저장소 프로세스(+자손) + ingest-go. ClickHouse 쪽 저장 소비자는 ingest-go 안에 있다.
      [ -n "$storepid" ] && wargs+=(-pid "store=$storepid" -sum "storecost=store,ingest")
      [ "$eng" = lucene ] && wargs+=(-target "lucene=$LUCENE_METRICS")
      start_watch "$dir/${span}d.watch.json" "${wargs[@]}"
      bg_loggen "$dir/${span}d.bg" "$qsecs"
      sleep 5
      "$BENCH" freshness -server "$SERVER" -engine "$eng" -duration "${FRESH_SECONDS}s" \
        -label "$eng-${span}d" -out "$dir/${span}d.fresh.json" 2>>"$RUN/logs/bench.log"
      "$BENCH" query -server "$SERVER" -engine "$eng" -examples "$PKG/spec/ir/examples" \
        -event-anchor now -iterations "$QUERY_ITERATIONS" -warmup "$QUERY_WARMUP" \
        -q11-users "$Q11_USERS" -q11-widgets "$Q11_WIDGETS" -q11-rounds "$Q11_ROUNDS" \
        -label "$eng-${span}d" -out "$dir/${span}d.query.json" 2>>"$RUN/logs/bench.log"
      # I4: 같은 수신 부하 아래에서 사람이 정한 측정을 더 돌린다(질의 목록 행렬·화면 불러오기). 실패해도 다음 단계로 간다.
      if [ -n "$D3_HOOK" ]; then
        log "D3 $eng ${span}d: 훅 $D3_HOOK"
        HOOK_SERVER=$SERVER HOOK_ENGINE=$eng HOOK_SPAN=$span HOOK_OUT=$dir HOOK_LOADED=$(cnt) HOOK_LOAD_EPS=$D3_LOAD_EPS \
          HOOK_CH_URL=${CH_URL:-} HOOK_CH_HDR=${CH_HDR:-} HOOK_CH_DB=$db \
          bash -c "$D3_HOOK" >>"$RUN/logs/hook.log" 2>&1 || log "경고: 훅 실패(logs/hook.log)"
      fi
      bg_stop
      stop_proc watch
      prev=$span
    done

    if [ "$RESTART_TEST" = 1 ]; then restart_test "$eng" "$dir" "$journal" "$index"; fi
    stop_proc server; stop_proc ingest; stop_proc lucene
    [ "$eng" = clickhouse ] && { chq "DROP DATABASE IF EXISTS $db SYNC" >/dev/null; ch_stop; }
    rm -rf "$journal" "$index"
  done
}

# 저장 프로세스를 kill -9 하고 다시 띄워, 지표 응답까지와 검색 지연 회복까지를 잰다.
# ClickHouse 쪽 저장 소비자는 ingest 안에 있으므로 ingest를, Lucene은 store-lucene을 죽인다.
restart_test() { # 엔진 dir journal index
  local eng=$1 dir=$2 t0 up name
  log "D3 $eng: 재시작 회복"
  bg_loggen "$dir/restart.bg" 600
  sleep 20
  t0=$(date +%s.%N)
  local killed; killed=$(date -u +%Y-%m-%dT%H:%M:%S.%NZ)
  if [ "$eng" = clickhouse ]; then
    name=ingest-go; stop_proc ingest KILL; start_ingest go "$DATA_DIR/ingest-d3.json"
    # 수신도 같이 죽었으므로 송신기를 새로 붙인다. loggen도 다시 연결하지만 배치마다 재연결 상한(기본 10번)이
    # 있어 재기동이 길면 그동안 실패를 센다 — 회복 시점을 송신기 쪽 상태와 떼어 놓으려고 새로 띄운다.
    bg_stop; bg_loggen "$dir/restart.bg2" 600
  else
    name=store-lucene; stop_proc lucene KILL; start_lucene "$3" "$4"
  fi
  up=$(awk -v a="$t0" -v b="$(date +%s.%N)" 'BEGIN{printf "%.1f", b-a}')
  "$BENCH" freshness -server "$SERVER" -engine "$eng" -duration 180s -until-lag 5s -newer-than "$killed" \
    -label "$eng-restart" -out "$dir/restart.fresh.json" 2>>"$RUN/logs/bench.log" || true
  local caught reached
  caught=$("$BENCH" metric -file "$dir/restart.fresh.json" -suffix elapsed_seconds)
  reached=$(grep -q '"reached": true' "$dir/restart.fresh.json" && echo true || echo false)
  printf '{"process": "%s", "up_seconds": %s, "caught_up_seconds": %s, "caught_up": %s}\n' \
    "$name" "${up:-0}" "$caught" "$reached" >"$dir/restart.json"
  bg_stop
}

# ---- JM: Journal 저장 모드 비교 (C8) ----
# 같은 PC·같은 부하로 performance(tmpfs + 디스크 spill)와 durable(디스크)을 e2e(수신 → ClickHouse 저장)로 잰다.
# 단계(JM_STEPS)마다: 수신·저장 eps, 적체 추이, 버린 건수, 수신 → 검색 가능 지연, ingest·ClickHouse CPU·메모리,
# 디스크 쓰기 바이트, 장치 flush(fsync가 디스크에 내린 캐시 비우기) 횟수.
# 이어서(JM_LOSS=1) 모드마다 ① ingest 정상 종료 ② ingest kill -9 ③ ClickHouse 재시작을 부하 중에 일으켜 유실을 센다.
# 결과: jm/<모드>/<단계>.{gen-*,watch,fresh,io,result}.json, jm/<모드>/loss-<시나리오>.json
# 리포트는 jm-summary.py가 만든다(docs/poc/journal-mode-compare.md).

# 장치 하나의 /proc/diskstats 칸: 쓰기 완료 수, 쓴 섹터, flush 완료 수. flush 칸이 없는 커널(4.18 이전)은 null.
disk_snap() { # 장치 → "writes sectors flushes"
  awk -v d="$1" '$3 == d { print $8, $10, (NF >= 20 ? $19 : "null") }' /proc/diskstats
}

# 프로세스(자손 포함 아님)의 디스크 쓰기 바이트(/proc/<pid>/io write_bytes). tmpfs 쓰기는 블록 장치로 가지 않아 세지 않는다 —
# 그래서 "디스크에 실제로 쓴 양"만 남는다. 못 읽으면 null.
io_snap() { # pid
  awk '/^write_bytes:/ { print $2; f = 1 } END { if (!f) print "null" }' "/proc/$1/io" 2>/dev/null || echo null
}

# 수신 → 검색 가능 지연 표본: 1초마다 ClickHouse에서 가장 최근에 저장된 행의 recv_time(ingest가 받은 시각)이
# 지금보다 얼마나 뒤졌는지. bench freshness와 같은 정의(가장 최신 행의 늦음)지만 질의 서버(Java)를 거치지 않는다 —
# 이 측정은 Journal 모드 차이를 보려는 것이라 질의 경로를 빼서 잡음을 줄인다. 줄 형식: "<epoch초> <ms>".
FRESH=
fresh_start() { # 출력 DB
  ( trap - EXIT INT TERM
    while :; do
      v=$(chq "SELECT dateDiff('millisecond', max(recv_time), now64(6)) FROM merge(currentDatabase(), '^log_') WHERE recv_time > now64(6) - INTERVAL 300 SECOND" "$2" 2>/dev/null || echo err)
      echo "$(date +%s) $v" >>"$1"
      sleep 1
    done ) &
  FRESH=$!
}
fresh_stop() { [ -n "$FRESH" ] && { kill "$FRESH" 2>/dev/null || true; wait "$FRESH" 2>/dev/null || true; }; FRESH=; }

jm_paths() { # 모드 → JM_JOURNAL(root), JM_JOURNAL_SPILL
  JM_JOURNAL_MODE=$1
  if [ "$1" = performance ]; then
    JM_JOURNAL=$JM_TMPFS/journal; JM_JOURNAL_SPILL=$DATA_DIR/journal-jm-spill
  else
    JM_JOURNAL=$DATA_DIR/journal-jm; JM_JOURNAL_SPILL=
  fi
}
jm_clean() { rm -rf "$JM_TMPFS" "$DATA_DIR/journal-jm" "$DATA_DIR/journal-jm-spill"; mkdir -p "$JM_JOURNAL" ${JM_JOURNAL_SPILL:+"$JM_JOURNAL_SPILL"}; }

# 저장을 끄면 "저장 완료" 대신 Journal에 지속된 건수(head_next_offset)를 센다.
jm_count() {
  if [ "$JM_STORE" = 1 ]; then ch_count bench_jm; return; fi
  local v; v=$("$BENCH" metric -url "$INGEST_METRICS" -suffix "journal.streams[0].head_next_offset"); [ "$v" = null ] && v=0; echo "${v%.*}"
}

# 단계 하나: 부하 JM_SECONDS초 → 저장 완료까지 기다림. 모든 값은 같은 구간(부하 시작 ~ 저장 완료)에서 잰다.
jm_step() { # dir 단계eps
  local dir=$1 eps=$2 name before sent d0 d1 i0 i1 c0 c1 t0 t1
  name=$([ "$eps" -gt 0 ] && echo "$eps" || echo max)
  before=$(jm_count)
  d0=$(disk_snap "$WATCH_DISK"); i0=$(io_snap "${PIDS[ingest]}"); c0=$(io_snap "${PIDS[clickhouse]}"); t0=$(date +%s.%N)
  start_watch "$dir/$name.watch.json" -target "ingest=$INGEST_METRICS" -pid "ingest=${PIDS[ingest]}" -pid "clickhouse=${PIDS[clickhouse]}"
  [ "$JM_STORE" = 1 ] && fresh_start "$dir/$name.fresh.txt" bench_jm
  run_loggen "$dir/$name" live "$JM_SECONDS" "$eps" || die "loggen"
  fresh_stop
  sent=$(sent_of "$dir/$name")
  # 저장을 끄면 store 소비자가 없어도 필수 소비자로 적체가 잡혀(줄지 않는다) 적체를 보지 않고 건수만 본다.
  wait_drain $((before + sent)) jm_count "$([ "$JM_STORE" = 1 ] && echo "$INGEST_METRICS")"
  stop_proc watch
  d1=$(disk_snap "$WATCH_DISK"); i1=$(io_snap "${PIDS[ingest]}"); c1=$(io_snap "${PIDS[clickhouse]}"); t1=$(date +%s.%N)
  # 디스크 칸은 "쓰기수 섹터 flush" 순서다. 섹터는 512바이트(커널 고정 단위).
  set -- $d0; local w0=$1 s0=$2 f0=$3
  set -- $d1
  printf '{"elapsed_seconds": %s, "disk_device": "%s", "disk_writes": %s, "disk_write_bytes": %s, "disk_flushes": %s, "ingest_write_bytes": %s, "clickhouse_write_bytes": %s}\n' \
    "$(awk -v a="$t0" -v b="$t1" 'BEGIN{printf "%.1f", b-a}')" "$WATCH_DISK" "$(($1 - w0))" "$((($2 - s0) * 512))" \
    "$([ "$3" = null ] || [ "$f0" = null ] && echo null || echo $(($3 - f0)))" \
    "$([ "$i1" = null ] || [ "$i0" = null ] && echo null || echo $((i1 - i0)))" \
    "$([ "$c1" = null ] || [ "$c0" = null ] && echo null || echo $((c1 - c0)))" >"$dir/$name.io.json"
  write_step "$dir/$name.result.json" "$JM_SECONDS" "$sent" "$before" "$eps" "$([ "$JM_STORE" = 1 ] && ch_bytes bench_jm || echo 0)" "$(du_bytes "$JM_JOURNAL")" 0 "$(errs_of "$dir/$name")" "$(stream_of "$dir/$name")"
  log "JM $JM_JOURNAL_MODE $name: 보냄 $sent, 저장 $((STORED - before)), 밀림 해소 ${DRAIN_SECONDS}s"
}

phase_jm() {
  local mode dir eps
  for mode in $JM_MODES; do
    TAG=jm-$mode
    local db=bench_jm sub=jm
    [ "$JM_STORE" = 1 ] || { db=""; sub=jm-recv; }
    dir=$RUN/$sub/$mode; mkdir -p "$dir"
    jm_paths "$mode"; jm_clean
    log "JM $mode: 준비 (root $JM_JOURNAL${JM_JOURNAL_SPILL:+, spill $JM_JOURNAL_SPILL}, 저장 ${db:-끔})"
    [ -n "$db" ] && ch_fresh_db bench_jm
    write_ingest_conf "$DATA_DIR/ingest-jm.json" go "$JM_JOURNAL" "$db"
    start_ingest go "$DATA_DIR/ingest-jm.json"
    for eps in $JM_STEPS; do jm_step "$dir" "$eps"; done
    # 세그먼트별 크기·레코드 수(압축 뒤 이벤트당 바이트 → 전원 장애 때 잃을 수 있는 시간 계산의 재료)
    [ -x "$BIN/journal-cli" ] && "$BIN/journal-cli" ls -mode "$JM_JOURNAL_MODE" -root "$JM_JOURNAL" ${JM_JOURNAL_SPILL:+-spill "$JM_JOURNAL_SPILL"} >"$dir/journal-ls.txt" 2>&1 || true
    [ -x "$BIN/journal-cli" ] && "$BIN/journal-cli" stat -mode "$JM_JOURNAL_MODE" -root "$JM_JOURNAL" ${JM_JOURNAL_SPILL:+-spill "$JM_JOURNAL_SPILL"} >"$dir/journal-stat.txt" 2>&1 || true
    stop_proc ingest
    [ -n "$db" ] && chq "DROP DATABASE IF EXISTS bench_jm SYNC" >/dev/null
    if [ "$JM_LOSS" = 1 ] && [ -n "$db" ]; then
      local sc
      for sc in graceful kill9 dbrestart; do jm_loss "$dir" "$sc"; done
    fi
    jm_clean; rm -rf "$JM_TMPFS"
  done
  unset JM_JOURNAL_MODE JM_JOURNAL_SPILL
}

# 유실 시험 하나. 빈 Journal·빈 DB에서 JM_LOSS_EPS로 JM_LOSS_SECONDS초 보내고, 20초째에 장애를 일으킨다.
# 판정은 두 단계로 나눈다:
#   journal → DB: Journal에 지속된 레코드(head_next_offset) 중 DB에 없는 offset 수. **0이어야 한다**(ST-K3 "수신 확인한 로그").
#   보냄 → journal: loggen이 소켓에 쓴 건수 - Journal 레코드. TCP에는 응용 수준 확인이 없어 ingest가 죽는 순간
#                   커널·ingest 메모리에 있던 것은 "수신 확인 전"이다. 정상 종료에서는 0이어야 하고 kill -9에서는 생길 수 있다.
jm_loss() { # dir 시나리오
  local dir=$1 sc=$2 out=$1/loss-$2 sent head stats
  TAG=jm-$JM_JOURNAL_MODE-$sc
  jm_clean
  ch_fresh_db bench_jm
  write_ingest_conf "$DATA_DIR/ingest-jm.json" go "$JM_JOURNAL" bench_jm
  start_ingest go "$DATA_DIR/ingest-jm.json"
  log "JM $JM_JOURNAL_MODE 유실 시험 $sc"
  ( trap - EXIT INT TERM; run_loggen "$out" live "$JM_LOSS_SECONDS" "$JM_LOSS_EPS" || true ) &
  local lg=$!
  sleep 20
  case $sc in
    graceful) stop_proc ingest TERM; TAG=$TAG-after; start_ingest go "$DATA_DIR/ingest-jm.json" ;;
    kill9) stop_proc ingest KILL; TAG=$TAG-after; start_ingest go "$DATA_DIR/ingest-jm.json" ;;
    # 정상 종료로 멈추고 JM_DB_DOWN_SECONDS 뒤 같은 데이터로 다시 띄운다. 그동안 수신은 Journal에 쌓여야 한다.
    dbrestart) stop_proc clickhouse TERM; sleep "$JM_DB_DOWN_SECONDS"; ch_launch ;;
  esac
  wait "$lg" || true
  sent=$(sent_of "$out")
  wait_drain "$sent" jm_count "$INGEST_METRICS"
  head=$("$BENCH" metric -url "$INGEST_METRICS" -suffix "journal.streams[0].head_next_offset")
  # 한 Journal 디렉터리를 계속 쓰므로 세대는 하나다. expand_index = 0인 행이 Journal 레코드 하나다.
  stats=$(chq "SELECT uniqExact(journal_generation, journal_offset), count(), min(journal_offset), max(journal_offset), uniqExact(journal_generation) FROM merge(currentDatabase(), '^log_') WHERE expand_index = 0 FORMAT TSV" bench_jm)
  set -- $stats
  printf '{"mode": "%s", "scenario": "%s", "sent": %s, "journal_records": %s, "db_unique": %s, "db_rows": %s, "db_min_offset": %s, "db_max_offset": %s, "generations": %s, "drained": %s, "drain_seconds": %s, %s}\n' \
    "$JM_JOURNAL_MODE" "$sc" "$sent" "${head%.*}" "$1" "$2" "$3" "$4" "$5" "$DRAINED" "$DRAIN_SECONDS" "$(stream_of "$out")" >"$out.json"
  log "JM $JM_JOURNAL_MODE $sc: 보냄 $sent, Journal ${head%.*}, DB 고유 $1(행 $2)"
  stop_proc ingest
  chq "DROP DATABASE IF EXISTS bench_jm SYNC" >/dev/null
}

# ---- 시작 ----

for tool in curl awk sha256sum du od; do command -v $tool >/dev/null || { echo "$tool이 필요하다" >&2; exit 2; }; done
mkdir -p "$DATA_DIR/results"
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
TOP=$DATA_DIR/results/$STAMP
mkdir -p "$TOP"
RESULT_DIRS=()
for r in $(seq 1 "$REPEAT"); do
  RUN=$TOP/r$r
  mkdir -p "$RUN/logs"
  cp "$CONF" "$RUN/bench.conf.used"
  "$BENCH" env -data-dir "$DATA_DIR" -out "$RUN/env.json"
  WATCH_DISK=$DISK
  [ "$WATCH_DISK" = auto ] && WATCH_DISK=$("$BENCH" env -data-dir "$DATA_DIR" -print-disk)
  log "실행 $r/$REPEAT 시작 (디스크 ${WATCH_DISK:-모름}) → $RUN"
  ch_setup_secret
  for ph in $PHASES; do
    case $ph in
      d1) ch_start; phase_d1; ch_stop ;;
      d3) phase_d3 ;;
      d1s) phase_d1s ;;
      jm) ch_start; phase_jm; ch_stop ;;
      *) die "모르는 단계: $ph" ;;
    esac
  done
  rm -f "$CH_HDR"
  RESULT_DIRS+=(-results "$RUN")
  log "실행 $r 끝"
done
# 재현성은 처음 두 번만 비교한다.
"$BENCH" report "${RESULT_DIRS[@]:0:4}" -out "$TOP/report.md"
log "리포트: $TOP/report.md"
