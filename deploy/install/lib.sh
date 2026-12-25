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
