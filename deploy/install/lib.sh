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
# 일반 계정(server가 씀)은 audit_event의 INSERT·SELECT만, 관리 계정은 DB·표 만들기와 보관 기간(TTL)만.
readonly CH_AUDIT_DATABASE=audit
readonly CH_AUDIT_USER=audit_writer
readonly CH_AUDIT_ADMIN=audit_admin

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

# 감사 본체 계정의 비밀번호(작업 P5). 이 판 전에 설치한 장비의 server.env에는 없다 — 없을 때만 만들어 덧붙인다(있는 값은 그대로).
ensure_audit_secrets() {
  local added=""
  if [ -z "${PLATFORM_AUDIT_CLICKHOUSE_PASSWORD:-}" ]; then
    PLATFORM_AUDIT_CLICKHOUSE_PASSWORD="$(random_hex 16)"
    added+="PLATFORM_AUDIT_CLICKHOUSE_PASSWORD=$PLATFORM_AUDIT_CLICKHOUSE_PASSWORD"$'\n'
  fi
  if [ -z "${PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD:-}" ]; then
    PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD="$(random_hex 16)"
    added+="PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=$PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD"$'\n'
  fi
  if [ -n "$added" ]; then
    # 원래 줄 + 새 줄을 한 번에 바꿔 쓴다(0600 root). 값은 printf(내장)로만 — argv에 나가지 않는다.
    { cat "$CLIPS_SECRETS/server.env"; printf '%s' "$added"; } | install_atomic root:root 0600 "$CLIPS_SECRETS/server.env"
    log "감사 계정 비밀 값을 만들었다: $CLIPS_SECRETS/server.env (0600, 값은 출력하지 않는다)"
  fi
}

# 감사 관리 계정으로 문 하나(작업 P5). ch_query와 같이 자격 증명은 헤더 파일로만.
ch_audit_admin_query() {
  local headers status
  headers="$(mktemp /run/clips-install.XXXXXX)"
  printf 'X-ClickHouse-User: %s\nX-ClickHouse-Key: %s\n' "$CH_AUDIT_ADMIN" "$PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD" >"$headers"
  status=0
  curl -fsS --max-time 30 -H @"$headers" --data-binary "$1" "$CH_HTTP/" || status=$?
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
    printf 'platform.audit.clickhouse.database=%s\nplatform.audit.clickhouse.user=%s\nplatform.audit.clickhouse.admin_user=%s\n' \
      "$CH_AUDIT_DATABASE" "$CH_AUDIT_USER" "$CH_AUDIT_ADMIN"
  } | install_atomic root:"$CLIPS_USER" 0640 "$file"
  log "감사 계정 설정을 더했다: $file"
}

# 감사 계정 users.d 파일 내용(SHA-256 해시만). 비밀번호 변수가 먼저 있어야 한다(ensure_audit_secrets).
render_audit_users() {
  local audit_hash audit_admin_hash
  audit_hash="$(printf '%s' "$PLATFORM_AUDIT_CLICKHOUSE_PASSWORD" | sha256sum | cut -d' ' -f1)"
  audit_admin_hash="$(printf '%s' "$PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD" | sha256sum | cut -d' ' -f1)"
  sed -e "s|@CH_AUDIT_DATABASE@|$CH_AUDIT_DATABASE|g" -e "s|@CH_AUDIT_USER@|$CH_AUDIT_USER|g"     -e "s|@CH_AUDIT_ADMIN@|$CH_AUDIT_ADMIN|g" -e "s|@CH_USER@|$CH_USER|g"     -e "s|@CH_AUDIT_PASSWORD_SHA256@|$audit_hash|g" -e "s|@CH_AUDIT_ADMIN_PASSWORD_SHA256@|$audit_admin_hash|g"     "$CLIPS_SHARE/clickhouse/11-audit-users.xml.in"
}

# 감사 DB를 관리 계정으로 만든다. 계정 파일을 막 바꿨으면 ClickHouse가 다시 읽을 때까지(몇 초) 기다린다.
ensure_audit_database() {
  local waited=0
  until ch_audit_admin_query "CREATE DATABASE IF NOT EXISTS $CH_AUDIT_DATABASE" >/dev/null 2>&1; do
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
