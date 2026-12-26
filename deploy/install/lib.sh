#!/usr/bin/env bash
# clips-install·clips-ctl이 함께 쓰는 상수와 함수(작업 OP1). /usr/share/clips-deploy/lib.sh로 설치되고 source로 읽는다.
# 디렉터리 배치는 docs/spec/operations.md §4.2, 비밀 값 규칙은 §4.7.
#
# 비밀 값 규칙: 비밀 값은 변수에만 담고 화면·로그에 쓰지 않는다. 명령 인자(argv, ps로 보인다)로도 넘기지 않는다 —
# printf(셸 내장)로 파일이나 표준 입력에만 쓴다. 이 파일을 읽는 스크립트는 set -x를 쓰지 않는다.

# shellcheck disable=SC2034 # 상수는 이 파일을 source하는 스크립트가 쓴다.

readonly CLIPS_SHARE=/usr/share/clips-deploy
readonly CLIPS_ETC=/etc/clips
readonly CLIPS_SECRETS=/etc/clips/secrets
readonly CLIPS_VAR=/var/lib/clips
readonly CLIPS_LOG_DIR=/var/log/clips
readonly CLIPS_OPT=/opt/clips
readonly CLIPS_USER=clips

# Journal 자리: 메모리(전용 tmpfs, run-clips-journal.mount)와 디스크.
readonly JOURNAL_TMPFS_ROOT=/run/clips/journal
readonly JOURNAL_DISK_ROOT=/var/lib/clips/journal
readonly JOURNAL_FILE=/etc/clips/journal.json

# 제품 DB. 이름에 제품명을 쓰지 않는다(ADR-0008). 흐름별 개발 DB(clips_<흐름>)와 다르다.
readonly PG_MAJOR=18
readonly PG_SERVICE=postgresql-18
readonly PG_BIN=/usr/pgsql-18/bin
readonly PG_DATA=/var/lib/pgsql/18/data
readonly PG_DATABASE=config
readonly PG_USER=config_svc
readonly CH_DATABASE=logs
readonly CH_USER=logs_svc
readonly CH_HTTP=http://127.0.0.1:8123
# 감사 본체(작업 P5, access.md §4.4.4 "권한"): 로그 DB와 **다른 DB**다 — 서비스 계정(logs_svc)의 GRANT ALL ON logs.*가 닿지 않게.
# 일반 계정(server가 씀)은 감사 표의 INSERT·SELECT만, 관리 계정은 DB·표 만들기와 보관 기간(TTL)만 — 관리 계정은 root만 쓴다(FX5).
readonly CH_AUDIT_DATABASE=audit
readonly CH_AUDIT_USER=audit_writer
readonly CH_AUDIT_ADMIN=audit_admin
# 감사 본체 표(FX5: MergeTree). 앞 판 표(ReplacingMergeTree)는 clips-upgrade가 기록을 옮기고 남겨 둔다 — 옛 판으로 되돌리면 그 표를 쓴다.
readonly CH_AUDIT_TABLE=audit_event_v2
readonly CH_AUDIT_OLD_TABLE=audit_event
# 감사 관리 계정 비밀번호(root 0600). server.env에 두지 않는다 — server가 뚫려도 보관 기간을 줄여 감사를 지우지 못하게.
readonly CLIPS_AUDIT_ADMIN_ENV=/etc/clips/secrets/audit-admin.env
# 감사 보관 일수 범위(access.md AC-R20). 하한은 root 쪽에서 강제한다 — 설정 값(PostgreSQL)은 server가 쓸 수 있는 자리라서.
readonly AUDIT_RETENTION_MIN=183
readonly AUDIT_RETENTION_MAX=3650

# 콘솔 HTTP 포트(server platform.http.port). 514는 ingest 기본 리스너(server DefaultListeners).
readonly HTTP_PORT=8080

# 우리 서비스 단위. 정지 순서는 server → forwarder → realtime → ingest(operations.md §4.5 4단계) — ingest를 가장 오래 받게 둔다.
readonly CLIPS_UNITS=(clips-server clips-forwarder clips-realtime clips-ingest)
# 기동 순서(§4.5 6단계): ingest(Journal 복구·ClickHouse DDL) → server(Flyway) → realtime → forwarder.
readonly CLIPS_START_ORDER=(clips-ingest clips-server clips-realtime clips-forwarder)
# 판마다 나란히 까는 RPM(/opt/clips/releases/<판>). clips-deploy는 한 판만 둔다(명령·단위는 옛 판도 띄울 수 있어야 한다 — README §4).
readonly CLIPS_RELEASE_PACKAGES=(clips-server clips-ingest clips-realtime clips-forwarder clips-tools)
# 프로세스 지표 포트(루프백). 건강 확인·자가 점검이 본다.
readonly CLIPS_METRICS_URLS=(http://127.0.0.1:9101/internal/metrics "http://127.0.0.1:8080/internal/metrics"
  http://127.0.0.1:9301/internal/metrics http://127.0.0.1:9401/internal/metrics)

readonly CLIPS_UPGRADE_DIR=/var/lib/clips/upgrade
readonly CLIPS_BACKUP_DIR=/var/lib/clips/backup
# 마지막 업그레이드·되돌림 결과(server의 시스템 정보 platform.system.upgrade_result_file이 읽는다, 0640 root:clips).
readonly CLIPS_UPGRADE_RESULT=/var/lib/clips/upgrade/last-result.json

# 판 이름(RPM 판-릴리스). 경로·sed·파일 이름에 들어간다 — 이 글자만 받는다.
readonly VERSION_PATTERN='^[0-9]+(\.[0-9]+)*-[0-9A-Za-z]+(\.[0-9A-Za-z]+)*$'

log() { printf '[%s] %s\n' "${LOG_TAG:-clips}" "$*"; }
warn() { printf '[%s] 경고: %s\n' "${LOG_TAG:-clips}" "$*" >&2; }
die() {
  printf '[%s] 오류: %s\n' "${LOG_TAG:-clips}" "$*" >&2
  exit 1
}

require_root() {
  [ "$(id -u)" -eq 0 ] || die "root로 실행한다(sudo)"
}

# KEY=값 줄만 받는 환경 파일 읽기. source하지 않는다 — 파일 내용이 셸 코드로 실행되지 않게.
# 값은 영숫자와 ._:/=+,- 만 받는다(프로파일·비밀 값이 모두 이 범위다). 읽은 값은 같은 이름의 셸 변수가 된다.
load_env_file() {
  local file="$1" line key value
  [ -f "$file" ] || die "$file이 없다"
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in '' | '#'*) continue ;; esac
    if [[ ! "$line" =~ ^([A-Z][A-Z0-9_]*)=([A-Za-z0-9._:/=+,-]*)$ ]]; then
      die "$file: 읽을 수 없는 줄이 있다(KEY=값 꼴, 값에 공백·따옴표 없음)"
    fi
    key="${BASH_REMATCH[1]}"
    value="${BASH_REMATCH[2]}"
    printf -v "$key" '%s' "$value"
  done <"$file"
}

# 암호학적 난수(/dev/urandom)에서 16진수 문자열. od는 정확히 N바이트만 읽는다 — 파이프가 SIGPIPE로 끊기지 않는다.
random_hex() {
  od -An -tx1 -N"$1" /dev/urandom | tr -d ' \n'
}

# 파일을 임시 이름으로 다 쓴 뒤 rename한다. 중간에 끊겨도 반쯤 쓴 설정 파일이 남지 않는다(OP-N8).
# 사용: install_atomic <소유자:그룹> <권한> <대상> < 내용
install_atomic() {
  local owner="$1" mode="$2" target="$3" tmp
  tmp="$(mktemp "${target}.tmp.XXXXXX")"
  cat >"$tmp"
  chown "$owner" "$tmp"
  chmod "$mode" "$tmp"
  mv -f "$tmp" "$target"
}

journal_json() {
  python3 -I "$CLIPS_SHARE/journal-json.py" "$@"
}

unit_active() {
  systemctl is-active --quiet "$1"
}

# 지금 판(current 링크가 가리키는 releases/<판>).
current_release() {
  local target
  target="$(readlink "$CLIPS_OPT/current" 2>/dev/null || true)"
  printf '%s' "${target##*/}"
}

# 프로세스 내부 지표 포트가 답할 때까지 기다린다(루프백). 0이면 답했다.
wait_http() {
  local url="$1" timeout="$2" waited=0
  while [ "$waited" -lt "$timeout" ]; do
    if curl -fsS -o /dev/null --max-time 2 "$url" 2>/dev/null; then
      return 0
    fi
    sleep 2
    waited=$((waited + 2))
  done
  return 1
}

# 판 이름 검사. 0이면 쓸 수 있다.
version_valid() {
  [[ "$1" =~ $VERSION_PATTERN ]]
}

# RPM 판 비교(rpm 내장 Lua — RHEL 9 rpm 4.16). 앞이 크면 1, 같으면 0, 작으면 -1을 출력한다. 인자는 version_valid를 지난 값만 준다.
rpm_vercmp() {
  rpm --eval "%{lua: print(rpm.vercmp('$1', '$2'))}"
}

# 출시 빌드인가: 릴리스가 0.<시각>.git<커밋>(SNAPSHOT 개발 빌드, build-bundle.sh)이 아니면 출시 빌드다. 출시 빌드는 서명이 있어야 한다.
release_build() {
  local release="${1#*-}"
  [[ "$release" != 0.* ]]
}

# 서비스 단위의 저널 보는 명령(T7: 프로세스마다 journald 이름 공간 — 100 MB × 5 상한).
journal_hint() {
  printf 'journalctl --namespace=%s -u %s -n 50' "$1" "$1"
}

# server 명령(clips-server backup·record-upgrade)을 지금 판으로 root가 부른다. 비밀 값은 0600 파일에서 읽어 **환경 변수로만** 넘긴다
# (명령 인자로 넘기면 ps로 보인다). 표준 입력·출력은 그대로 잇는다.
server_cli() {
  (
    load_env_file "$CLIPS_ETC/profile.env"
    load_env_file "$CLIPS_SECRETS/server.env"
    export DATA_ALERTING_SECRET_KEY PLATFORM_DB_POSTGRESQL_PASSWORD DATA_STORE_CLICKHOUSE_PASSWORD
    exec "$CLIPS_OPT/current/runtime/bin/java" -Xmx256m -XX:+ExitOnOutOfMemoryError -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
      -cp "$CLIPS_OPT/current/server/lib/*" dev.clipsplatform.bootstrap.ServerMain "$@" --config "$CLIPS_ETC/server.properties"
  )
}

# 판마다 나란히 둔 RPM 중 설치된 clips-server 판 목록(낮은 판부터, 한 줄에 하나). 판은 몇 개뿐이라 삽입 정렬로 충분하다.
installed_releases() {
  local versions=() sorted=() version i placed
  mapfile -t versions < <(rpm -q clips-server --qf '%{VERSION}-%{RELEASE}\n' 2>/dev/null | grep -E "$VERSION_PATTERN" || true)
  for version in "${versions[@]}"; do
    placed=0
    for i in "${!sorted[@]}"; do
      if [ "$(rpm_vercmp "$version" "${sorted[$i]}")" = -1 ]; then
        sorted=("${sorted[@]:0:$i}" "$version" "${sorted[@]:$i}")
        placed=1
        break
      fi
    done
    [ "$placed" -eq 1 ] || sorted+=("$version")
  done
  [ "${#sorted[@]}" -eq 0 ] || printf '%s\n' "${sorted[@]}"
}

# ---------------------------------------------------------------------------------------------------------------
# 감사 본체 계정(작업 P5, access.md §4.4.4 "권한", AC-N9). clips-install과 clips-upgrade가 함께 부른다 — 이전 판 장비가 업그레이드만으로
# 감사 계정·비밀번호·설정을 갖게. 모두 "없는 것만 만들고, 있으면 그대로"다. 비밀 값은 printf(내장)로 파일·헤더에만 쓴다.
# ---------------------------------------------------------------------------------------------------------------

# 감사 본체 계정의 비밀번호(작업 P5·FX5). 일반 계정 것은 server.env, 관리 계정 것은 root 전용 audit-admin.env에 둔다. 앞 판은 관리
# 계정 것도 server.env에 두었다 — 있으면 **같은 값으로** 옮기고 server.env에서 지운다(ClickHouse 계정 파일의 해시가 그대로 맞게).
# 없을 때만 새로 만든다. 값은 printf(내장)로 파일에만 쓴다.
ensure_audit_secrets() {
  local added="" body
  if [ -z "${PLATFORM_AUDIT_CLICKHOUSE_PASSWORD:-}" ]; then
    PLATFORM_AUDIT_CLICKHOUSE_PASSWORD="$(random_hex 16)"
    added+="PLATFORM_AUDIT_CLICKHOUSE_PASSWORD=$PLATFORM_AUDIT_CLICKHOUSE_PASSWORD"$'\n'
  fi
  if [ -f "$CLIPS_AUDIT_ADMIN_ENV" ]; then
    load_env_file "$CLIPS_AUDIT_ADMIN_ENV"
  fi
  if [ -z "${PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD:-}" ]; then
    PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD="$(random_hex 16)"
  fi
  if [ ! -f "$CLIPS_AUDIT_ADMIN_ENV" ] || ! grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' "$CLIPS_AUDIT_ADMIN_ENV"; then
    printf 'PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=%s\n' "$PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD" \
      | install_atomic root:root 0600 "$CLIPS_AUDIT_ADMIN_ENV"
    log "감사 관리 계정 비밀 값을 root 전용 파일에 두었다: $CLIPS_AUDIT_ADMIN_ENV (0600, 값은 출력하지 않는다)"
  fi
  if [ -n "$added" ] || grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' "$CLIPS_SECRETS/server.env"; then
    # 원래 줄(관리 계정 줄은 뺀다) + 새 줄을 한 번에 바꿔 쓴다(0600 root). server는 관리 계정 줄이 있으면 기동을 거절한다.
    body="$(grep -v '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' "$CLIPS_SECRETS/server.env" || true)"
    { [ -z "$body" ] || printf '%s\n' "$body"; printf '%s' "$added"; } | install_atomic root:root 0600 "$CLIPS_SECRETS/server.env"
    log "감사 계정 비밀 값을 맞췄다: $CLIPS_SECRETS/server.env (0600, 관리 계정 값은 두지 않는다)"
  fi
}

# 감사 관리 계정으로 문 하나(작업 P5). ch_query와 같이 자격 증명은 헤더 파일로만. 비밀번호는 audit-admin.env에서 읽는다.
ch_audit_admin_query() {
  local headers status
  if [ -z "${PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD:-}" ]; then
    load_env_file "$CLIPS_AUDIT_ADMIN_ENV"
  fi
  headers="$(mktemp /run/clips-install.XXXXXX)"
  printf 'X-ClickHouse-User: %s\nX-ClickHouse-Key: %s\n' "$CH_AUDIT_ADMIN" "$PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD" >"$headers"
  status=0
  # 기본 DB는 감사 DB다. DB를 만들 때만 CH_AUDIT_DB_ARG=''로 뺀다(없는 DB를 기본으로 줄 수 없다).
  curl -fsS --max-time 60 -H @"$headers" --data-binary "$1" "$CH_HTTP/${CH_AUDIT_DB_ARG-?database=$CH_AUDIT_DATABASE}"     || status=$?
  rm -f "$headers"
  return "$status"
}

# 감사 계정 키(작업 P5). 이 판 전의 server.properties에는 없다 — 없을 때만 덧붙인다(장비 값은 덮지 않는다). 값은 비밀이 아니다.
ensure_audit_keys() {
  local file="$CLIPS_ETC/server.properties"
  if grep -q '^platform\.audit\.clickhouse\.user=' "$file"; then
    return
  fi
  {
    cat "$file"
    printf '\n# 감사 본체(작업 P5, access.md §4.4.4): 로그 DB와 다른 DB, 일반 계정은 INSERT·SELECT만. 비밀번호는 secrets/server.env.\n'
    printf 'platform.audit.clickhouse.database=%s\nplatform.audit.clickhouse.user=%s\n' "$CH_AUDIT_DATABASE" "$CH_AUDIT_USER"
  } | install_atomic root:"$CLIPS_USER" 0640 "$file"
  log "감사 계정 설정을 더했다: $file"
}

# 감사 계정 users.d 파일 내용(SHA-256 해시만). 비밀번호 변수가 먼저 있어야 한다(ensure_audit_secrets).
render_audit_users() {
  local audit_hash audit_admin_hash
  audit_hash="$(printf '%s' "$PLATFORM_AUDIT_CLICKHOUSE_PASSWORD" | sha256sum | cut -d' ' -f1)"
  audit_admin_hash="$(printf '%s' "$PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD" | sha256sum | cut -d' ' -f1)"
  sed -e "s|@CH_AUDIT_DATABASE@|$CH_AUDIT_DATABASE|g" -e "s|@CH_AUDIT_USER@|$CH_AUDIT_USER|g" \
    -e "s|@CH_AUDIT_ADMIN@|$CH_AUDIT_ADMIN|g" -e "s|@CH_USER@|$CH_USER|g" -e "s|@CH_AUDIT_TABLE@|$CH_AUDIT_TABLE|g" \
    -e "s|@CH_AUDIT_OLD_TABLE@|$CH_AUDIT_OLD_TABLE|g" -e "s|@CH_AUDIT_PASSWORD_SHA256@|$audit_hash|g" -e "s|@CH_AUDIT_ADMIN_PASSWORD_SHA256@|$audit_admin_hash|g"     "$CLIPS_SHARE/clickhouse/11-audit-users.xml.in"
}

# 감사 DB를 관리 계정으로 만든다. 계정 파일을 막 바꿨으면 ClickHouse가 다시 읽을 때까지(몇 초) 기다린다.
ensure_audit_database() {
  local waited=0
  until CH_AUDIT_DB_ARG='' ch_audit_admin_query "CREATE DATABASE IF NOT EXISTS $CH_AUDIT_DATABASE" >/dev/null 2>&1; do
    [ "$waited" -lt 60 ] || die "ClickHouse 감사 DB를 만들지 못했다(감사 관리 계정 $CH_AUDIT_ADMIN, journalctl -u clickhouse-server)"
    sleep 2
    waited=$((waited + 2))
  done
  log "ClickHouse 감사 DB 준비: $CH_AUDIT_DATABASE(일반 계정 $CH_AUDIT_USER는 INSERT·SELECT만, 관리 계정 $CH_AUDIT_ADMIN)"
}

# 떠 있는 ClickHouse에 감사 계정을 붙인다(clips-upgrade — clips-install은 ensure_clickhouse가 같은 파일을 쓰고 재시작한다).
# users.d는 바뀌면 ClickHouse가 스스로 다시 읽으므로 재시작하지 않는다. 비밀 값은 secrets/server.env에서 읽는다.
ensure_audit_accounts() {
  local target=/etc/clickhouse-server/users.d/11-clips-audit-users.xml
  load_env_file "$CLIPS_SECRETS/server.env"
  ensure_audit_secrets
  render_audit_users >"$target.new"
  chown root:clickhouse "$target.new"
  chmod 0640 "$target.new"
  if cmp -s "$target.new" "$target" 2>/dev/null; then
    rm -f "$target.new"
  else
    mv -f "$target.new" "$target"
    log "ClickHouse 감사 계정 파일을 썼다: $target"
  fi
  ensure_audit_database
  ensure_audit_keys
}

# 감사 표 DDL(지금 판 schema). 없으면 이 판은 감사 표를 server가 다룬다(FX5 앞 판) — 빈 문자열.
audit_ddl_file() {
  local file="$CLIPS_OPT/current/schema/ddl/clickhouse/audit/$CH_AUDIT_TABLE.sql"
  [ -f "$file" ] && printf '%s' "$file"
}

# 감사 표를 만든다(IF NOT EXISTS, 관리 계정). README §2 규칙: '--' 줄을 버리고 끝 세미콜론을 뗀다.
ensure_audit_table() {
  local file sql
  file="$(audit_ddl_file)" || { log "지금 판에 $CH_AUDIT_TABLE DDL이 없다 — 감사 표는 그 판의 server가 다룬다"; return 0; }
  sql="$(grep -v '^[[:space:]]*--' "$file" | sed '$ s/;[[:space:]]*$//')"
  ch_audit_admin_query "$sql" >/dev/null || die "감사 표($CH_AUDIT_DATABASE.$CH_AUDIT_TABLE)를 만들지 못했다(감사 관리 계정 $CH_AUDIT_ADMIN)"
}

# 앞 판 감사 표(ReplacingMergeTree)의 기록을 새 표로 옮긴다(FX5). clips-upgrade가 서비스를 멈춘 동안 부른다.
# 다시 해도 같다: 새 표에 없는 (순번, 해시)만 넣는다 — 중간에 끊겼으면 다시 부르면 남은 것만 옮긴다. 옮긴 뒤 빠진 것이 없는지 센다.
# 앞 판 표는 지우지 않는다(옛 판으로 되돌릴 때 그 판 server가 쓴다. 보관 기간이 지나면 TTL이 비운다).
migrate_audit_table() {
  local exists left columns
  exists="$(ch_audit_admin_query "EXISTS TABLE $CH_AUDIT_OLD_TABLE")" || die "앞 판 감사 표를 확인하지 못했다"
  if [ "$exists" != 1 ]; then
    return 0
  fi
  columns='seq, event_id, occurred_at, tenant_id, site_id, actor_type, actor_id, on_behalf_of, source_ip, auth_method, action,'
  columns+=' resource_type, resource_id, resource_name, outcome, reason, change_before, change_after, masked_fields, request_id,'
  columns+=' job_id, prev_hash, hash'
  ch_audit_admin_query "INSERT INTO $CH_AUDIT_TABLE ($columns) SELECT $columns FROM $CH_AUDIT_OLD_TABLE
    WHERE (seq, hash) NOT IN (SELECT seq, hash FROM $CH_AUDIT_TABLE) ORDER BY seq LIMIT 1 BY seq, hash" >/dev/null \
    || die "앞 판 감사 기록을 옮기지 못했다 — 다시 실행하면 남은 것부터 옮긴다"
  left="$(ch_audit_admin_query "SELECT count() FROM $CH_AUDIT_OLD_TABLE WHERE (seq, hash) NOT IN (SELECT seq, hash FROM $CH_AUDIT_TABLE)")" \
    || die "옮긴 감사 기록을 세지 못했다"
  [ "$left" = 0 ] || die "앞 판 감사 기록 ${left}건이 새 표에 없다 — 다시 실행한다"
  log "앞 판 감사 기록을 옮겼다: $CH_AUDIT_OLD_TABLE → $CH_AUDIT_TABLE (앞 판 표는 되돌림용으로 남긴다)"
}

# 보관 일수(보안 설정, PostgreSQL)를 감사 표 TTL에 맞춘다(FX5 — server는 관리 계정이 없다). 하한 183·상한 3650을 여기서 강제한다.
# 설정 표가 아직 없으면(첫 기동 전) 표 정의의 기본값(365)을 둔다. PostgreSQL·ClickHouse에 닿지 못하면 실패로 끝낸다(타이머가 다시 한다).
apply_audit_retention() {
  local file days current wanted
  file="$(audit_ddl_file)" || { log "지금 판에 $CH_AUDIT_TABLE DDL이 없다 — 보관 기간은 그 판의 server가 맞춘다"; return 0; }
  days="$(runuser -u postgres -- "$PG_BIN/psql" -X -qtA -v ON_ERROR_STOP=1 -d "$PG_DATABASE" -c \
    "SELECT CASE WHEN to_regclass('platform.security_settings') IS NULL THEN '' ELSE
       (SELECT audit_retention_days::text FROM platform.security_settings WHERE id = true) END")" \
    || die "보관 일수를 PostgreSQL에서 읽지 못했다($PG_SERVICE)"
  if [ -z "$days" ]; then
    log "보안 설정이 아직 없다 — 감사 보관 기간은 표 정의의 기본값이다"
    return 0
  fi
  [[ "$days" =~ ^[0-9]{1,5}$ ]] || die "보관 일수를 읽을 수 없다"
  wanted="$days"
  if [ "$wanted" -lt "$AUDIT_RETENTION_MIN" ]; then
    warn "보안 설정의 감사 보관 일수 ${days}일이 하한보다 짧다 — ${AUDIT_RETENTION_MIN}일로 둔다"
    wanted="$AUDIT_RETENTION_MIN"
  elif [ "$wanted" -gt "$AUDIT_RETENTION_MAX" ]; then
    wanted="$AUDIT_RETENTION_MAX"
  fi
  current="$(ch_audit_admin_query "SELECT create_table_query FROM system.tables WHERE database = '$CH_AUDIT_DATABASE' AND name = '$CH_AUDIT_TABLE'" \
    | grep -oE 'toIntervalDay\([0-9]+\)|INTERVAL [0-9]+ DAY' | grep -oE '[0-9]+' | head -n 1)" \
    || die "감사 표의 보관 기간을 읽지 못했다(ClickHouse)"
  [ -n "$current" ] || die "감사 표의 보관 기간을 읽지 못했다(표가 없거나 TTL이 없다)"
  if [ "$current" != "$wanted" ]; then
    ch_audit_admin_query "ALTER TABLE $CH_AUDIT_TABLE MODIFY TTL toDateTime(occurred_at) + INTERVAL $wanted DAY" >/dev/null \
      || die "감사 보관 기간을 바꾸지 못했다"
    log "감사 보관 기간을 ${current}일 → ${wanted}일로 맞췄다"
  fi
}

# ---------------------------------------------------------------------------------------------------------------
# 내부 API 공유 토큰(FX10, spec/openapi/common.yaml internalToken). clips-install과 clips-upgrade가 함께 부른다 — 앞 판 장비가
# 업그레이드만으로 토큰을 갖게. 원본은 server.env 하나이고, 나머지 서비스 환경 파일에 같은 값을 넣는다(모두 root 0600 — systemd가 읽어
# 환경 변수로 넘긴다. clips 계정은 파일을 읽지 못한다). 다시 해도 같다: 있으면 그대로, 없거나 다르면 그 줄만 바꿔 쓴다.
# 값은 변수와 printf(내장)로만 다룬다 — 명령 인자(ps)·화면·로그에 내지 않는다.
# ---------------------------------------------------------------------------------------------------------------

readonly INTERNAL_TOKEN_KEY=PLATFORM_INTERNAL_TOKEN
# 토큰을 받는 서비스 환경 파일(systemd 단위의 EnvironmentFile). server.env가 원본이다.
readonly INTERNAL_TOKEN_ENV_FILES=(ingest.env realtime.env forwarder.env)

# 환경 파일에서 KEY의 값(없으면 빈 문자열). 내장 명령만 쓴다 — 값이 다른 프로세스의 인자로 나가지 않게.
env_file_value() {
  local file="$1" key="$2" line
  [ -f "$file" ] || return 0
  while IFS= read -r line || [ -n "$line" ]; do
    if [[ "$line" == "$key="* ]]; then
      printf '%s' "${line#*=}"
      return 0
    fi
  done <"$file"
}

# 환경 파일의 KEY 줄을 값으로 맞춘다(다른 줄은 그대로). 같으면 아무것도 하지 않는다. 0이면 바꾸지 않았다, 10이면 바꿨다.
# 사용: env_file_set <파일> <KEY> <값>. 값은 함수 인자로 넘기지만 셸 안이라 프로세스 인자가 되지 않는다.
env_file_set() {
  local file="$1" key="$2" value="$3" line body=""
  if [ "$(env_file_value "$file" "$key")" = "$value" ]; then
    return 0
  fi
  if [ -f "$file" ]; then
    while IFS= read -r line || [ -n "$line" ]; do
      [[ "$line" == "$key="* ]] || body+="$line"$'\n'
    done <"$file"
  fi
  printf '%s%s=%s\n' "$body" "$key" "$value" | install_atomic root:root 0600 "$file"
  return 10
}

ensure_internal_token() {
  local token name status
  token="$(env_file_value "$CLIPS_SECRETS/server.env" "$INTERNAL_TOKEN_KEY")"
  if [ -z "$token" ]; then
    # 32바이트 난수 → 16진수 64자(받는 쪽 규칙: 32~256자 보이는 ASCII). 고정 기본값이 없다.
    token="$(random_hex 32)"
    status=0
    env_file_set "$CLIPS_SECRETS/server.env" "$INTERNAL_TOKEN_KEY" "$token" || status=$?
    [ "$status" -eq 10 ] || die "내부 API 토큰을 $CLIPS_SECRETS/server.env에 쓰지 못했다"
    log "내부 API 토큰을 만들었다: $CLIPS_SECRETS/server.env (0600, 값은 출력하지 않는다)"
  fi
  for name in "${INTERNAL_TOKEN_ENV_FILES[@]}"; do
    status=0
    env_file_set "$CLIPS_SECRETS/$name" "$INTERNAL_TOKEN_KEY" "$token" || status=$?
    case "$status" in
      0) ;;
      10) log "내부 API 토큰을 넣었다: $CLIPS_SECRETS/$name (0600)" ;;
      *) die "내부 API 토큰을 $CLIPS_SECRETS/$name에 쓰지 못했다" ;;
    esac
  done
}
