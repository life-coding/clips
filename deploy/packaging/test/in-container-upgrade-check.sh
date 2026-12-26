#!/usr/bin/env bash
# upgrade-test.sh가 컨테이너 안에서 부른다(작업 OP2 완료 기준). 판 B1이 깔린 장비에서:
#   설정 백업(화면 API·명령) → B2로 업그레이드(서명 검사·성공, 일반 계정 번들 디렉터리를 검사 뒤 바꿈·SIGHUP) → B3(깨진 판)로
#   업그레이드 → 건강 확인 실패 → 자동 되돌림 → 한 번 더, 되돌림 도중 끊김(반쯤 복원) → 다시 실행이 되돌림부터 끝냄 →
#   수동 되돌림(--rollback, B2 → B1, 도중 끊김 → 다시 실행, PostgreSQL 덤프 복원) → 백업 복원(미리 보기 → 실행 → 세션 끊김 →
#   다시 로그인) → 로그 상한 → 비밀 값이 로그에 없음. 실패하면 0이 아닌 코드로 끝난다.
#
#   in-container-upgrade-check.sh <B1 판> <B2 판> <B3 판>
set -euo pipefail
set +x

readonly B1="$1" B2="$2" B3="$3"
readonly BASE=http://127.0.0.1:8080
readonly PSQL=(runuser -u postgres -- /usr/pgsql-18/bin/psql -X -qtA -v ON_ERROR_STOP=1 -d config)
readonly COOKIES=/root/cookies

fail() { printf '[upgrade-check] 실패: %s\n' "$*" >&2; exit 1; }
ok() { printf '[upgrade-check] OK  %s\n' "$*"; }

# 비밀 값은 0600 파일에만 둔다. JSON은 python으로 만든다(따옴표·명령 인자에 비밀이 나가지 않게).
json_file() {
  local out="$1"
  shift
  python3 -I -c 'import json, sys, os
pairs = sys.argv[2:]
body = {}
for i in range(0, len(pairs), 2):
    value = pairs[i + 1]
    if value.startswith("@"):
        value = open(value[1:], encoding="utf-8").read().strip()
    body[pairs[i]] = value
fd = os.open(sys.argv[1], os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
os.write(fd, json.dumps(body).encode())
os.close(fd)' "$out" "$@"
}

api() {
  local method="$1" path="$2" body="${3:-}" out="${4:-/root/api.out}"
  local args=(-sS -o "$out" -w '%{http_code}' -b "$COOKIES" -c "$COOKIES" -H "Origin: $BASE" -X "$method")
  if [ -n "$body" ]; then
    args+=(-H 'Content-Type: application/json' --data-binary "@$body")
  fi
  curl "${args[@]}" "$BASE$path"
}

field() {
  python3 -I -c 'import json, sys
value = json.load(open(sys.argv[1]))
for key in sys.argv[2:]:
    value = value[int(key)] if isinstance(value, list) else value[key]
print(value if value is not None else "null")' "$@"
}

login() {
  json_file /root/login.json login_id admin password @/root/admin-password
  [ "$(api POST /api/v1/session /root/login.json)" = 200 ] || fail "로그인: $(head -c 300 /root/api.out)"
}

wait_ready() {
  for _ in $(seq 1 90); do
    if curl -fsS -o /dev/null --max-time 2 "$BASE/internal/metrics" 2>/dev/null; then return 0; fi
    sleep 2
  done
  fail "server가 뜨지 않았다"
}

# 로그 파일에 문구가 나올 때까지 기다린다(초). 0이면 나왔다.
wait_log() {
  local _
  for _ in $(seq 1 "$3"); do
    if grep -q -- "$2" "$1" 2>/dev/null; then return 0; fi
    sleep 1
  done
  return 1
}

# clips-upgrade를 뒤에서 돌리고 되돌림이 시작되면(문구 "되돌린다") 프로세스 무리째 SIGKILL — 되돌림 도중 ssh가 끊겨 죽은 것과 같다.
# 그다음 되돌림이 반쯤 된 상태를 만든다: 서비스 멈춤, DB는 지운 뒤 빈 것(덤프 복원 전), /etc/clips는 옮긴 뒤(사본 풀기 전).
# 사용: cut_rollback <로그> <clips-upgrade 인자…>
cut_rollback() {
  local log="$1" pid unit
  shift
  set -m # 뒤 작업을 제 프로세스 무리로 — 무리째 죽인다(tee·자식 포함).
  clips-upgrade "$@" >"$log" 2>&1 &
  pid=$!
  set +m
  wait_log "$log" '되돌린다' 600 || { tail -40 "$log"; fail "되돌림이 시작되지 않았다: $*"; }
  kill -KILL -- "-$pid"
  wait "$pid" 2>/dev/null || true
  for unit in clips-server clips-forwarder clips-realtime clips-ingest; do systemctl stop "$unit" || true; done
  runuser -u postgres -- /usr/pgsql-18/bin/dropdb --if-exists config
  runuser -u postgres -- /usr/pgsql-18/bin/createdb -O config_svc -E UTF8 -T template0 config
  rm -rf /root/etc-clips-cut
  mv /etc/clips /root/etc-clips-cut
  grep -q '^PHASE=rolling-back$' /var/lib/clips/upgrade/state.env || fail "되돌림을 시작하고도 상태가 rolling-back이 아니다: $(cat /var/lib/clips/upgrade/state.env)"
}

# 끊긴 되돌림을 다시 실행한 뒤 장비가 온전한가: 상태 파일·임시 자리 정리, /etc/clips 비밀 파일 권한.
check_after_resume() {
  [ ! -e /var/lib/clips/upgrade/state.env ] || fail "되돌림을 끝내고도 state.env가 남았다"
  [ ! -e /etc/clips.restore ] || fail "/etc/clips.restore가 남았다"
  [ "$(stat -c '%a %U' /etc/clips/secrets/server.env)" = "600 root" ] || fail "복원한 server.env 권한"
  [ "$(stat -c '%a %U' /etc/clips/secrets)" = "700 root" ] || fail "복원한 secrets 권한"
  [ "$(stat -c '%a %U %G' /etc/clips)" = "750 root clips" ] || fail "복원한 /etc/clips 권한"
  rm -rf /root/etc-clips-cut
}

device_count() {
  "${PSQL[@]}" -c "SELECT count(*) FROM device.device WHERE name = '$1'"
}

add_device() {
  "${PSQL[@]}" -c "INSERT INTO device.device (id, tenant_id, site_id, name, device_type_code, ident_mode, enabled, revision,
    created_at, updated_at) VALUES (nextval('device.device_id_seq'), 0, 0, '$1', 1, 'ip', true, 1, now(), now())" >/dev/null
}

# ---- 0. 첫 로그인 → 비밀번호 바꾸기(최상위 관리자만 백업 경로를 쓴다 — system.yaml §6)
python3 -I -c 'import secrets, sys; print("Op2-" + secrets.token_urlsafe(18))' >/root/admin-password
python3 -I -c 'import secrets; print(secrets.token_urlsafe(24))' >/root/backup-password
chmod 600 /root/admin-password /root/backup-password
json_file /root/first.json login_id admin password @/var/lib/clips/server/initial-admin-password
[ "$(api POST /api/v1/session /root/first.json)" = 200 ] || fail "1회용 비밀번호 로그인"
json_file /root/change.json current_password @/var/lib/clips/server/initial-admin-password new_password @/root/admin-password
[ "$(api PUT /api/v1/session/password /root/change.json)" = 200 ] || fail "비밀번호 바꾸기: $(head -c 300 /root/api.out)"
rm -f /root/first.json /root/change.json
ok "관리자 로그인(비밀번호 변경)"

# ---- 1. 시스템 정보(판·프로파일·Journal 모드·시스템 시간대)
[ "$(api GET /api/v1/system/info)" = 200 ] || fail "시스템 정보"
[ "$(field /root/api.out version)" = "$B1" ] || fail "시스템 정보 판: $(cat /root/api.out)"
[ "$(field /root/api.out profile)" = S ] || fail "프로파일"
[ "$(field /root/api.out journal_mode)" = performance ] || fail "Journal 모드"
[ "$(field /root/api.out time_zone id)" = Asia/Seoul ] || fail "시스템 시간대"
ok "시스템 정보: 판 $B1, 프로파일 S, Journal performance, 시간대 Asia/Seoul $(field /root/api.out time_zone utc_offset)"

# ---- 2. 설정 백업: 화면 API로 만들기·받기, 명령(clips-server backup create)으로 만들기
add_device dev-before-backup
json_file /root/create.json password @/root/backup-password
[ "$(api POST /api/v1/system/backups /root/create.json)" = 201 ] || fail "백업 만들기: $(head -c 300 /root/api.out)"
backup_id="$(field /root/api.out id)"
[ "$(curl -sS -o /root/backup.cbk -w '%{http_code}' -b "$COOKIES" "$BASE/api/v1/system/backups/$backup_id/file")" = 200 ] \
  || fail "백업 받기"
head -c 6 /root/backup.cbk | grep -q CFGBK1 || fail "백업 파일 머리"
[ "$(stat -c '%U %a' "/var/lib/clips/backup/$backup_id.cbk")" = "clips 600" ] || fail "보관 파일 권한"
# 명령 경로: clips-backup create는 터미널에서 암호를 묻는다 — 시험은 같은 server 명령을 표준 입력으로 부른다.
# shellcheck source=deploy/install/lib.sh
(. /usr/share/clips-deploy/lib.sh && server_cli backup create --out /root/cli.cbk </root/backup-password >/dev/null)
chown -R clips:clips /var/lib/clips/backup
[ -s /root/cli.cbk ] || fail "명령 백업 파일"
clips-backup list >/root/backup-list.txt || fail "clips-backup list 실행"
grep -q "$backup_id" /root/backup-list.txt || fail "clips-backup list에 $backup_id가 없다"
ok "설정 백업: API $backup_id, 받기·명령 백업·목록"

# ---- 2b. 감사 계정이 없던 이전 판 장비로 만든다(작업 P5): B1도 이 소스로 만들었으므로 감사 계정 파일·비밀번호·설정 키를 걷어 낸다.
#      그러면 B1 server는 저장소 계정(logs_svc)으로 감사를 쓰고 경고한다 — P5 이전 판과 같은 상태다. 업그레이드만으로 감사 계정을 갖는지 본다.
#      (빈 감사 DB는 남는다 — 지울 계정이 없다. 업그레이드는 IF NOT EXISTS라 같은 결과다.)
ch_as() { # <계정> <비밀 값 키> <문> — 자격 증명은 헤더 파일로만
  local headers value
  value="$(grep -h "^$2=" /etc/clips/secrets/server.env /etc/clips/secrets/audit-admin.env 2>/dev/null | head -n 1 | cut -d= -f2-)"
  headers="$(mktemp /run/check.XXXXXX)"
  printf 'X-ClickHouse-User: %s
X-ClickHouse-Key: %s
' "$1" "$value" >"$headers"
  curl -sS --max-time 30 -H @"$headers" --data-binary "$3" http://127.0.0.1:8123/ || true
  rm -f "$headers"
}
# 앞 판 감사 표(FX5 전: ReplacingMergeTree, 정렬 키 시각)를 기록 세 건과 함께 만든다.
# 업그레이드가 이 기록을 새 표(audit_event_v2)로 옮기고 앞 판 표는 남겨 두는지 본다. 계정 파일을 걷어 내기 전에 만든다.
old_ddl="CREATE TABLE IF NOT EXISTS audit.audit_event (seq UInt64, event_id String, occurred_at DateTime64(3, 'UTC'), tenant_id UInt32,
  site_id Nullable(UInt32), actor_type LowCardinality(String), actor_id String, on_behalf_of Nullable(String), source_ip Nullable(String),
  auth_method Nullable(String), action LowCardinality(String), resource_type Nullable(String), resource_id Nullable(String),
  resource_name Nullable(String), outcome LowCardinality(String), reason Nullable(String), change_before Nullable(String),
  change_after Nullable(String), masked_fields Array(String), request_id Nullable(String), job_id Nullable(String), prev_hash String,
  hash String) ENGINE = ReplacingMergeTree PARTITION BY toYYYYMM(occurred_at) ORDER BY (tenant_id, occurred_at, event_id)
  TTL toDateTime(occurred_at) + INTERVAL 365 DAY"
ch_as audit_admin PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD "$old_ddl" | grep -q Exception && fail "앞 판 감사 표 만들기"
old_row() { printf '{"seq":%s,"event_id":"old-%s","occurred_at":"%s","tenant_id":0,"actor_type":"system","actor_id":"t","action":"platform:system:upgrade","outcome":"success","masked_fields":[],"prev_hash":"p%s","hash":"h%s"}\n' "$1" "$1" "$(date -u +%Y-%m-%dT%H:%M:%S.000Z)" "$1" "$1"; }
{ old_row 900001; old_row 900002; old_row 900003; } >/root/old-audit.json
ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "INSERT INTO audit.audit_event FORMAT JSONEachRow $(cat /root/old-audit.json)" \
  | grep -q Exception && fail "앞 판 감사 기록 넣기"
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT count() FROM audit.audit_event")" = 3 ] || fail "앞 판 감사 기록 수"
rm -f /etc/clickhouse-server/users.d/11-clips-audit-users.xml /etc/clips/secrets/audit-admin.env
sed -i '/^PLATFORM_AUDIT_CLICKHOUSE_/d' /etc/clips/secrets/server.env
sed -i '/^platform\.audit\./d' /etc/clips/server.properties
systemctl restart clickhouse-server
until curl -fsS -o /dev/null --max-time 2 http://127.0.0.1:8123/ping 2>/dev/null; do sleep 1; done
systemctl restart clips-server
wait_ready
grep -q '^PLATFORM_AUDIT_' /etc/clips/secrets/server.env && fail "이전 판 흉내: 감사 비밀 값이 남았다"
journalctl -u clips-server --namespace='*' --no-pager -o cat | tail -n 400 | grep -q '감사 본체를 저장소 계정으로 쓴다'   || fail "이전 판 흉내: B1 server가 저장소 계정 경고를 내지 않았다"
login
ok "이전 판 흉내: 감사 계정 없음(B1 server는 저장소 계정 + 경고)"
upgrade_since="$(date '+%Y-%m-%d %H:%M:%S')"
token_before="$(sed -n 's/^PLATFORM_INTERNAL_TOKEN=//p' /etc/clips/secrets/server.env)"
[[ "$token_before" =~ ^[0-9a-f]{64}$ ]] || fail "B1 설치가 내부 API 토큰을 만들지 않았다"

# ---- 3. B2로 업그레이드(서명된 번들, **일반 계정이 쓸 수 있는 번들 디렉터리**) → 성공
#      사전 점검(서명·체크섬)이 끝난 뒤 원래 자리의 RPM을 일반 계정으로 바꾸고, 접속 끊김(SIGHUP)을 프로세스 무리에 보낸다.
#      검사한 사본으로 깔고 SIGHUP을 무시하므로 그대로 성공해야 한다.
add_device dev-before-b2
id tester >/dev/null 2>&1 || useradd -m tester
rm -rf /home/tester/bundle
install -d -o tester -g tester /home/tester/bundle
tar -C /home/tester/bundle -xf /root/bundles/b2.tar
chown -R tester:tester /home/tester/bundle
b2_dir="$(find /home/tester/bundle -mindepth 1 -maxdepth 1 -type d -name 'clips-bundle-*')"
set -m
clips-upgrade "$b2_dir" --trusted-key /root/bundle-key.gpg --yes --health-timeout 300 >/root/b2.log 2>&1 &
# shellcheck disable=SC2031 # $!는 바로 위 뒤 작업의 pid다(cut_rollback 안의 $!와 다른 셸 범위).
upgrade_pid=$!
set +m
wait_log /root/b2.log '사전 점검 통과' 300 || { tail -40 /root/b2.log; fail "B2 사전 점검"; }
# shellcheck disable=SC2016 # $1·$f는 tester 셸이 펼친다.
runuser -u tester -- sh -c 'for f in "$1"/repo/clips-*.rpm; do printf x >"$f"; done' _ "$b2_dir"
kill -HUP -- "-$upgrade_pid"
wait "$upgrade_pid" || { tail -40 /root/b2.log; fail "B2 업그레이드(검사 뒤 원래 자리가 바뀜·SIGHUP)"; }
grep -q '번들 디렉터리를 root 전용 자리로 복사했다' /root/b2.log || fail "번들 디렉터리를 복사하지 않았다"
[ -z "$(find /var/tmp -maxdepth 1 -name 'clips-upgrade.*')" ] || fail "번들 사본이 남았다"
rm -rf /home/tester/bundle
ok "번들 디렉터리: 검사한 사본으로 깐다(검사 뒤 원래 자리를 바꿔도 그대로), SIGHUP에 멈추지 않는다"
[ "$(readlink /opt/clips/current)" = "releases/$B2" ] || fail "B2 링크: $(readlink /opt/clips/current)"
rpm -q "clips-server-$B1" "clips-server-$B2" >/dev/null || fail "옛 판이 나란히 남아 있지 않다"
[ -d "/opt/clips/releases/$B1/server" ] || fail "옛 판 디렉터리"
for unit in clips-ingest clips-server clips-realtime clips-forwarder; do systemctl is-active --quiet "$unit" || fail "B2 뒤 $unit"; done
wait_ready
login
[ "$(api GET /api/v1/system/info)" = 200 ] || fail "B2 시스템 정보"
[ "$(field /root/api.out version)" = "$B2" ] || fail "B2 판: $(cat /root/api.out)"
[ "$(field /root/api.out last_upgrade outcome)" = succeeded ] || fail "마지막 업그레이드 결과: $(cat /root/api.out)"
[ "$(field /root/api.out last_backup id)" != null ] || fail "최근 백업"
[ "$(device_count dev-before-b2)" = 1 ] || fail "업그레이드가 설정을 잃었다"
grep -q '^platform.backup.dir=/var/lib/clips/backup$' /etc/clips/server.properties || fail "설정 이관(새 키)"
# 업그레이드 감사: 전달기(P4)가 아웃박스에서 본체(ClickHouse)로 옮기고 지우므로 둘 중 한 곳에 있다. 전달은 1초 주기라 잠시 기다린다.
upgrade_audited=0
for _ in $(seq 1 30); do
  outbox="$("${PSQL[@]}" -c "SELECT count(*) FROM platform.audit_outbox WHERE action = 'platform:system:upgrade' AND outcome = 'success'")"
  stored="$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD     "SELECT count() FROM audit.audit_event_v2 WHERE action = 'platform:system:upgrade' AND outcome = 'success' AND seq < 900000")"
  if [ "${outbox:-0}" -ge 1 ] || { [[ "$stored" =~ ^[0-9]+$ ]] && [ "$stored" -ge 1 ]; }; then upgrade_audited=1; break; fi
  sleep 1
done
[ "$upgrade_audited" = 1 ] || fail "업그레이드 감사"
ok "업그레이드 $B1 → $B2 성공(서명 확인, 옛 판 나란히, 설정 유지, 결과·감사)"

# 업그레이드만으로 감사 계정이 붙었다(작업 P5): 비밀 값(0600)·설정 키·계정 파일, B2 server는 전용 계정으로 떴고 그 계정은 지우지 못한다.
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_PASSWORD=' /etc/clips/secrets/server.env || fail "업그레이드가 감사 비밀번호를 만들지 않았다"
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/audit-admin.env || fail "업그레이드가 감사 관리 비밀번호를 만들지 않았다"
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/server.env && fail "감사 관리 비밀번호가 server.env에 있다"
[ "$(stat -c '%a %U' /etc/clips/secrets/audit-admin.env)" = "600 root" ] || fail "audit-admin.env 권한"
grep -q '^platform\.audit\.clickhouse\.admin_user=' /etc/clips/server.properties && fail "server 설정에 감사 관리 계정이 남았다"
systemctl is-enabled --quiet clips-audit-upkeep.timer || fail "업그레이드가 감사 정리 타이머를 켜지 않았다"
[ "$(stat -c '%a %U' /etc/clips/secrets/server.env)" = "600 root" ] || fail "업그레이드 뒤 server.env 권한"
grep -q '^platform\.audit\.clickhouse\.user=audit_writer$' /etc/clips/server.properties || fail "업그레이드가 감사 설정 키를 더하지 않았다"
[ -f /etc/clickhouse-server/users.d/11-clips-audit-users.xml ] || fail "업그레이드가 감사 계정 파일을 쓰지 않았다"
grep -q '계정 전용(추가만)' < <(journalctl -u clips-server --namespace='*' --since "$upgrade_since" --no-pager -o cat)   || fail "B2 server가 감사 전용 계정으로 뜨지 않았다"
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "EXISTS TABLE audit.audit_event_v2")" = 1 ] || fail "감사 표가 없다"
for statement in "ALTER TABLE audit.audit_event_v2 DELETE WHERE 1" "TRUNCATE TABLE audit.audit_event_v2" "DROP TABLE audit.audit_event_v2" \
  "ALTER TABLE audit.audit_event_v2 MODIFY TTL toDateTime(occurred_at) + INTERVAL 1 DAY"; do
  ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "$statement" | grep -q 'ACCESS_DENIED' || fail "감사 계정이 거부되지 않았다: $statement"
done
ok "업그레이드만으로 감사 계정: 비밀 값 0600(관리 계정은 root 전용 파일)·설정 키·계정 파일·타이머, B2 server는 audit_writer, 지우기 거부"

# 내부 API 토큰(FX10): 업그레이드는 있는 토큰을 바꾸지 않고, 네 서비스 환경 파일(0600 root)이 같은 값이다. 값은 업그레이드 로그에 없다.
for name in server ingest realtime forwarder; do
  [ "$(stat -c '%a %U' "/etc/clips/secrets/$name.env")" = "600 root" ] || fail "업그레이드 뒤 $name.env 권한"
  [ "$(sed -n 's/^PLATFORM_INTERNAL_TOKEN=//p' "/etc/clips/secrets/$name.env")" = "$token_before" ] || fail "업그레이드 뒤 $name.env의 내부 토큰이 다르다"
done
# 백업(etc-clips.tar)에는 비밀 파일이 들어 있으므로 로그 파일만 본다.
if { find /var/log -maxdepth 1 -name 'clips-upgrade*.log' -print0; find /var/lib/clips/upgrade -name '*.log' -print0; } \
  | xargs -0 -r grep -qF -f <(printf '%s\n' "$token_before"); then fail "내부 토큰이 업그레이드 로그에 있다"; fi
ok "업그레이드 뒤 내부 API 토큰: 그대로·네 파일 같은 값·로그에 없음"

# 앞 판 감사 표의 기록을 새 표로 옮겼다(FX5): 3행, 앞 판 표는 그대로. 다시 옮겨도(끊긴 뒤 다시 실행) 늘지 않는다.
moved() { ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT count() FROM audit.audit_event_v2 WHERE seq > 900000"; }
[ "$(moved)" = 3 ] || fail "앞 판 감사 기록을 옮기지 않았다: $(moved)"
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT engine FROM system.tables WHERE database = 'audit' AND name = 'audit_event_v2'")" = MergeTree ] \
  || fail "새 감사 표가 MergeTree가 아니다"
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT count() FROM audit.audit_event")" = 3 ] || fail "앞 판 감사 표를 바꿨다"
bash -c 'set -euo pipefail; . /usr/share/clips-deploy/lib.sh; migrate_audit_table' >/root/migrate-again.log 2>&1 \
  || { cat /root/migrate-again.log; fail "감사 표 이관 다시 실행"; }
[ "$(moved)" = 3 ] || fail "감사 표 이관을 다시 하니 기록이 늘었다: $(moved)"
ok "감사 표 이관: 앞 판 기록 3건을 MergeTree 표로, 앞 판 표 유지, 다시 실행해도 같다"

# 앞 판처럼 관리 계정 비밀번호가 server.env에 있으면 같은 값으로 root 전용 파일로 옮긴다(계정 파일의 해시가 그대로 맞는다).
admin_value="$(grep '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/audit-admin.env)"
printf '%s\n' "$admin_value" >>/etc/clips/secrets/server.env
rm -f /etc/clips/secrets/audit-admin.env
bash -c 'set -euo pipefail; . /usr/share/clips-deploy/lib.sh; ensure_audit_accounts' >/root/move-admin.log 2>&1 \
  || { cat /root/move-admin.log; fail "관리 계정 비밀번호 옮기기"; }
[ "$(grep '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/audit-admin.env)" = "$admin_value" ] || fail "관리 계정 비밀번호가 같은 값으로 옮겨지지 않았다"
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/server.env && fail "server.env에 관리 계정 비밀번호가 남았다"
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_PASSWORD=' /etc/clips/secrets/server.env || fail "옮기다 일반 계정 비밀번호를 잃었다"
systemctl start clips-audit-upkeep.service || fail "옮긴 뒤 감사 정리: $(journalctl -u clips-audit-upkeep --no-pager -o cat | tail -5)"
ok "앞 판의 관리 계정 비밀번호(server.env)를 같은 값으로 audit-admin.env로 옮긴다"

# 서명 없는 번들을 서명 키 없이: 출시 빌드가 아니면 --allow-unsigned로만. 서명된 번들은 --trusted-key 없이 멈춘다.
if clips-upgrade /root/bundles/b2.tar --yes >/root/nokey.log 2>&1; then fail "서명된 번들을 키 없이 받았다"; fi
grep -q -- '--trusted-key' /root/nokey.log || fail "서명 키 요구 문구"
ok "서명된 번들은 --trusted-key 없이 시작하지 않는다(OP-N7)"

# ---- 4. B3(server가 뜨지 못하는 판) → 건강 확인 실패 → 자동 되돌림
add_device dev-before-b3
if clips-upgrade /root/bundles/b3.tar --allow-unsigned --yes --health-timeout 60 >/root/b3.log 2>&1; then
  fail "깨진 판 업그레이드가 성공으로 끝났다"
fi
grep -q '되돌렸다' /root/b3.log || { tail -40 /root/b3.log; fail "되돌림 문구"; }
[ "$(readlink /opt/clips/current)" = "releases/$B2" ] || fail "되돌린 뒤 링크: $(readlink /opt/clips/current)"
if rpm -q "clips-server-$B3" >/dev/null 2>&1; then fail "실패한 판 RPM이 남았다"; fi
for unit in clips-ingest clips-server clips-realtime clips-forwarder; do systemctl is-active --quiet "$unit" || fail "되돌린 뒤 $unit"; done
wait_ready
login
[ "$(api GET /api/v1/system/info)" = 200 ] || fail "되돌린 뒤 시스템 정보"
[ "$(field /root/api.out version)" = "$B2" ] || fail "되돌린 뒤 판"
[ "$(field /root/api.out last_upgrade outcome)" = rolled_back ] || fail "결과 rolled_back: $(cat /root/api.out)"
[ "$(device_count dev-before-b3)" = 1 ] || fail "되돌림이 업그레이드 직전 설정을 잃었다"
ok "업그레이드 $B2 → $B3 실패 → 자동 되돌림(판·DB·설정 그대로, 결과 rolled_back)"

# ---- 4b. 자동 되돌림 도중 끊김(DB 지운 뒤·/etc/clips 옮긴 뒤) → 같은 명령을 다시 실행 → 되돌림부터 끝까지
add_device dev-before-b3-cut
cut_rollback /root/b3-cut.log /root/bundles/b3.tar --allow-unsigned --yes --health-timeout 60
if clips-upgrade /root/bundles/b3.tar --allow-unsigned --yes --health-timeout 60 >/root/b3-resume.log 2>&1; then
  fail "끊긴 되돌림을 이은 실행이 성공(업그레이드)으로 끝났다"
fi
grep -q '끊긴 되돌림을 이어서 한다' /root/b3-resume.log || { tail -40 /root/b3-resume.log; fail "되돌림부터 잇지 않았다"; }
grep -q '되돌렸다' /root/b3-resume.log || { tail -40 /root/b3-resume.log; fail "이은 되돌림이 끝나지 않았다"; }
[ "$(readlink /opt/clips/current)" = "releases/$B2" ] || fail "이은 되돌림 뒤 링크: $(readlink /opt/clips/current)"
if rpm -q "clips-server-$B3" >/dev/null 2>&1; then fail "이은 되돌림 뒤 실패한 판 RPM이 남았다"; fi
for unit in clips-ingest clips-server clips-realtime clips-forwarder; do systemctl is-active --quiet "$unit" || fail "이은 되돌림 뒤 $unit"; done
check_after_resume
wait_ready
[ "$(device_count dev-before-b3-cut)" = 1 ] || fail "이은 되돌림이 업그레이드 직전 DB로 돌아가지 않았다"
login
[ "$(api GET /api/v1/system/info)" = 200 ] || fail "이은 되돌림 뒤 시스템 정보"
[ "$(field /root/api.out version)" = "$B2" ] || fail "이은 되돌림 뒤 판"
[ "$(field /root/api.out last_upgrade outcome)" = rolled_back ] || fail "이은 되돌림 결과: $(cat /root/api.out)"
ok "자동 되돌림 도중 끊김 → 다시 실행: 되돌림부터 이어 $B2로(DB·/etc/clips 복원, 결과 rolled_back)"

# ---- 5. 수동 되돌림 B2 → B1: 업그레이드 직전(B2 올리기 전) 덤프로 돌아간다. 도중에 끊기고(반쯤 복원) --rollback을 다시 실행해 끝낸다
cut_rollback /root/rollback-cut.log --rollback --yes
clips-upgrade --rollback --yes >/root/rollback-resume.log 2>&1 || { tail -40 /root/rollback-resume.log; fail "끊긴 수동 되돌림 잇기"; }
grep -q '끊긴 되돌림을 이어서 한다' /root/rollback-resume.log || fail "수동 되돌림을 잇지 않았다"
check_after_resume
[ "$(readlink /opt/clips/current)" = "releases/$B1" ] || fail "수동 되돌림 링크"
wait_ready
[ "$(device_count dev-before-b2)" = 1 ] || fail "B2 직전 상태가 아니다"
[ "$(device_count dev-before-b3)" = 0 ] || fail "PostgreSQL 덤프로 되돌리지 않았다"
login
[ "$(api GET /api/v1/system/info)" = 200 ] && [ "$(field /root/api.out version)" = "$B1" ] || fail "수동 되돌림 판"
if clips-upgrade --rollback --yes >/dev/null 2>&1; then fail "두 번 되돌렸다"; fi
ok "수동 되돌림 $B2 → $B1(도중 끊김 → --rollback 다시 실행으로 끝냄, PostgreSQL 덤프 복원, 두 번은 거절)"

# ---- 6. 백업 복원: 2의 백업(dev-before-backup만 있음)으로 미리 보기 → 실행 → 세션 끊김 → 다시 로그인
add_device dev-after-backup
json_file /root/preview.json backup_id "$backup_id" password @/root/backup-password mode preview
[ "$(api POST /api/v1/system/restore /root/preview.json)" = 200 ] || fail "미리 보기: $(head -c 300 /root/api.out)"
[ "$(field /root/api.out compatible)" = True ] || fail "판 호환: $(cat /root/api.out)"
[ "$(device_count dev-after-backup)" = 1 ] || fail "미리 보기가 바꿨다"
json_file /root/apply.json backup_id "$backup_id" password @/root/backup-password mode apply
[ "$(api POST /api/v1/system/restore /root/apply.json)" = 200 ] || fail "복원 실행: $(head -c 300 /root/api.out)"
[ "$(field /root/api.out applied)" = True ] || fail "applied"
[ "$(device_count dev-after-backup)" = 0 ] && [ "$(device_count dev-before-backup)" = 1 ] || fail "범위 통째 교체가 아니다"
[ "$(api GET /api/v1/session)" = 401 ] || fail "복원 뒤 세션이 끊기지 않았다"
login
ok "백업 복원(미리 보기는 그대로, 실행은 통째 교체, 모든 세션 끊김 → 다시 로그인)"

# ---- 7. 로그 상한(T7): 프로세스마다 journald 이름 공간, 파일 100 MB × 5
for unit in clips-ingest clips-server clips-realtime clips-forwarder; do
  [ "$(systemctl show -p LogNamespace --value "$unit")" = "$unit" ] || fail "$unit LogNamespace"
  conf="$(systemd-analyze cat-config "systemd/journald@$unit.conf" 2>/dev/null)"
  grep -q '^SystemMaxFileSize=100M' <<<"$conf" || fail "$unit 저널 파일 상한"
  grep -q '^SystemMaxFiles=5' <<<"$conf" || fail "$unit 저널 파일 수"
done
[ -n "$(journalctl --namespace=clips-server -u clips-server -n 5 --no-pager -q)" ] || fail "server 로그가 이름 공간에 없다"
ok "로그 상한: 이름 공간 4개, SystemMaxFileSize=100M · SystemMaxFiles=5"

# ---- 8. 비밀 값이 로그에 없다(업그레이드 로그·저널 전부)
python3 -I /usr/share/clips-deploy/upgrade-helper.py self-test >/dev/null || fail "ClickHouse 추가형 검사 자가 시험"
# 저널을 파일로 한 번 받는다 — grep -q가 파이프를 먼저 닫으면(pipefail) 결과가 흐려진다.
journalctl --namespace='*' --no-pager -o cat >/root/all-journal.txt
secrets_list=("$(cat /root/admin-password)" "$(cat /root/backup-password)")
while IFS='=' read -r _ value; do [ -n "$value" ] && secrets_list+=("$value"); done </etc/clips/secrets/server.env
for value in "${secrets_list[@]}"; do
  for target in /var/log/clips-upgrade.log /var/log/clips-install.log; do
    if grep -qF -- "$value" "$target"; then fail "비밀 값이 $target에 있다"; fi
  done
  if grep -qF -- "$value" /root/all-journal.txt; then fail "비밀 값이 systemd 저널에 있다"; fi
done
ok "비밀 값 노출 없음(업그레이드·설치 로그, 모든 저널 이름 공간)"

clips-ctl version
