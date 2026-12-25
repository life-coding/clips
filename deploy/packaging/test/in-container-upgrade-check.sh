#!/usr/bin/env bash
# upgrade-test.sh가 컨테이너 안에서 부른다(작업 OP2 완료 기준). 판 B1이 깔린 장비에서:
#   설정 백업(화면 API·명령) → B2로 업그레이드(서명 검사·성공) → B3(깨진 판)로 업그레이드 → 건강 확인 실패 → 자동 되돌림 →
#   수동 되돌림(--rollback, B2 → B1, PostgreSQL 덤프 복원) → 백업 복원(미리 보기 → 실행 → 세션 끊김 → 다시 로그인) → 로그 상한 →
#   비밀 값이 로그에 없음. 실패하면 0이 아닌 코드로 끝난다.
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

# ---- 3. B2로 업그레이드(서명된 번들) → 성공
add_device dev-before-b2
clips-upgrade /root/bundles/b2.tar --trusted-key /root/bundle-key.gpg --yes --health-timeout 300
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
[ "$("${PSQL[@]}" -c "SELECT count(*) FROM platform.audit_outbox WHERE action = 'platform:system:upgrade' AND outcome = 'success'")" -ge 1 ] \
  || fail "업그레이드 감사"
ok "업그레이드 $B1 → $B2 성공(서명 확인, 옛 판 나란히, 설정 유지, 결과·감사)"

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

# ---- 5. 수동 되돌림 B2 → B1: 업그레이드 직전(B2 올리기 전) 덤프로 돌아간다
clips-upgrade --rollback --yes
[ "$(readlink /opt/clips/current)" = "releases/$B1" ] || fail "수동 되돌림 링크"
wait_ready
[ "$(device_count dev-before-b2)" = 1 ] || fail "B2 직전 상태가 아니다"
[ "$(device_count dev-before-b3)" = 0 ] || fail "PostgreSQL 덤프로 되돌리지 않았다"
login
[ "$(api GET /api/v1/system/info)" = 200 ] && [ "$(field /root/api.out version)" = "$B1" ] || fail "수동 되돌림 판"
if clips-upgrade --rollback --yes >/dev/null 2>&1; then fail "두 번 되돌렸다"; fi
ok "수동 되돌림 $B2 → $B1(PostgreSQL 덤프 복원, 두 번은 거절)"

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
