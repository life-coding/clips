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

# 콘솔 HTTP 포트(server platform.http.port). 514는 ingest 기본 리스너(server DefaultListeners).
readonly HTTP_PORT=8080

# 우리 서비스 단위. 정지 순서는 server → forwarder → realtime → ingest(operations.md §4.5 4단계).
readonly CLIPS_UNITS=(clips-server clips-forwarder clips-realtime clips-ingest)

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
