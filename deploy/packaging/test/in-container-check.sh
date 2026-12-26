#!/usr/bin/env bash
# install-test.sh가 컨테이너 안에서 부른다. 설치가 끝난 장비에서 완료 기준을 하나씩 확인한다. 실패하면 0이 아닌 코드로 끝난다.
set -euo pipefail
set +x

fail() { printf '[check] 실패: %s\n' "$*" >&2; exit 1; }
ok() { printf '[check] OK  %s\n' "$*"; }
readonly BASE=http://127.0.0.1:8080

# 1. 콘솔 정적 파일이 API와 같은 포트·출처에서 나온다(T9).
curl -fsS "$BASE/" | grep -qi '<!doctype html' || fail "콘솔 index.html"
curl -fsS "$BASE/monitor/system" | grep -qi '<!doctype html' || fail "화면 주소(SPA)"
ok "콘솔 정적 파일(/, 화면 주소)"

# 2. 첫 로그인 API: 1회용 비밀번호로 로그인 → 비밀번호 변경 강제(AC-D10). 비밀번호는 파일에서 읽어 표준 입력으로만 넘긴다.
pw_file=/var/lib/clips/server/initial-admin-password
[ -f "$pw_file" ] || fail "1회용 비밀번호 파일이 없다"
[ "$(stat -c '%a %U' "$pw_file")" = "600 clips" ] || fail "1회용 비밀번호 파일 권한: $(stat -c '%a %U' "$pw_file")"
python3 -I -c 'import json,sys; print(json.dumps({"login_id": "admin", "password": open(sys.argv[1]).read().strip()}))' "$pw_file" \
  >/root/login.json
chmod 600 /root/login.json
status="$(curl -sS -o /root/login.out -w '%{http_code}' -c /root/cookies -H 'Content-Type: application/json' \
  -H "Origin: $BASE" --data-binary @/root/login.json "$BASE/api/v1/session")"
rm -f /root/login.json
[ "$status" = 200 ] || fail "로그인 응답 $status: $(head -c 300 /root/login.out)"
grep -q 'session' /root/cookies || fail "세션 쿠키가 없다"
status="$(curl -sS -o /root/me.out -w '%{http_code}' -b /root/cookies "$BASE/api/v1/session")"
[ "$status" = 200 ] || fail "세션 조회 $status"
grep -q '"must_change_password" *: *true' /root/me.out || fail "비밀번호 변경 강제(must_change_password)가 아니다: $(head -c 300 /root/me.out)"
status="$(curl -sS -o /dev/null -w '%{http_code}' -b /root/cookies "$BASE/api/v1/ops/pipeline")"
[ "$status" = 403 ] || fail "비밀번호를 바꾸기 전 다른 API가 열린다: $status"
# 다른 출처에서 온 상태 변경은 거절(CSRF, AC-N4).
status="$(curl -sS -o /dev/null -w '%{http_code}' -b /root/cookies -H 'Origin: http://evil.example' -X DELETE "$BASE/api/v1/session")"
[ "$status" = 403 ] || fail "다른 출처의 상태 변경이 거절되지 않았다: $status"
ok "첫 로그인 API(1회용 비밀번호 → 변경 강제, 다른 출처 거절)"

# 3. 비밀 값이 화면·로그·설정 파일에 없다(OP-N2). 값마다 설치 로그·systemd 저널·/etc/clips 설정 파일을 찾는다.
while IFS='=' read -r key value; do
  [ -n "$value" ] || continue
  for target in /var/log/clips-install.log /etc/clips/*.json /etc/clips/*.properties /etc/clips/profile.env; do
    if grep -qF -- "$value" "$target"; then fail "$key 값이 $target에 있다"; fi
  done
  # 우리 프로세스는 이름 공간마다 따로 쓴다(T7) — 모든 이름 공간을 본다.
  journalctl --namespace='*' --no-pager -o cat >/root/all-journal.txt
  if grep -qF -- "$value" /root/all-journal.txt; then fail "$key 값이 systemd 저널에 있다"; fi
done < <(cat /etc/clips/secrets/server.env /etc/clips/secrets/audit-admin.env)
[ "$(stat -c '%a %U' /etc/clips/secrets/server.env)" = "600 root" ] || fail "server.env 권한"
[ "$(stat -c '%a %U' /etc/clips/secrets/audit-admin.env)" = "600 root" ] || fail "audit-admin.env 권한"
[ "$(stat -c '%a %U' /etc/clips/secrets)" = "700 root" ] || fail "secrets 디렉터리 권한"
if grep -qF -- "$(cat "$pw_file")" /var/log/clips-install.log; then fail "1회용 비밀번호가 설치 로그에 있다"; fi
ok "비밀 값 노출 없음(설치 로그·저널·설정 파일), 비밀 파일 0600"

# 3b. 감사 본체 계정(작업 P5·FX5, AC-N9): server가 감사 전용 계정으로 기동했고, 그 계정으로는 감사 표를 지우거나 고칠 수 없다.
#     로그 서비스 계정도 감사 DB에 닿지 않는다. 관리 계정 비밀번호는 root 전용 파일에만 있고 server 프로세스에는 없다.
#     자격 증명은 헤더 파일로만 넘긴다(argv에 남기지 않는다).
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_PASSWORD=' /etc/clips/secrets/server.env || fail "감사 계정 비밀번호가 server.env에 없다"
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/server.env && fail "감사 관리 계정 비밀번호가 server.env에 있다"
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/audit-admin.env || fail "감사 관리 계정 비밀번호가 없다"
server_pid="$(systemctl show -p MainPID --value clips-server)"
tr '\0' '\n' <"/proc/$server_pid/environ" | grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' && fail "server 프로세스가 감사 관리 계정 비밀번호를 가졌다"
grep -q 'admin_user' /etc/clips/server.properties && fail "server 설정에 감사 관리 계정이 있다"
ch_as() { # <계정> <비밀 값 키> <문>
  local headers value
  value="$(grep -h "^$2=" /etc/clips/secrets/server.env /etc/clips/secrets/audit-admin.env | cut -d= -f2-)"
  headers="$(mktemp /run/check.XXXXXX)"
  printf 'X-ClickHouse-User: %s\nX-ClickHouse-Key: %s\n' "$1" "$value" >"$headers"
  curl -sS --max-time 30 -H @"$headers" --data-binary "$3" http://127.0.0.1:8123/ || true
  rm -f "$headers"
}
readonly AT=audit.audit_event_v2
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "EXISTS TABLE $AT")" = 1 ] || fail "설치가 감사 표를 만들지 않았다"
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT engine FROM system.tables WHERE database = 'audit' AND name = 'audit_event_v2'")" = MergeTree ] \
  || fail "감사 표가 MergeTree가 아니다"
ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT count() FROM $AT" | grep -qE '^[0-9]+$'   || fail "감사 계정이 감사 표를 읽지 못한다"
for statement in "ALTER TABLE $AT DELETE WHERE 1" "ALTER TABLE $AT UPDATE reason = 'x' WHERE 1" "TRUNCATE TABLE $AT" "DROP TABLE $AT" \
  "ALTER TABLE $AT MODIFY TTL toDateTime(occurred_at) + INTERVAL 1 DAY" "OPTIMIZE TABLE $AT FINAL"; do
  ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "$statement" | grep -q 'ACCESS_DENIED' || fail "감사 계정이 거부되지 않았다: $statement"
done
for statement in "ALTER TABLE $AT DELETE WHERE 1" "TRUNCATE TABLE $AT" "DROP TABLE $AT"; do
  ch_as audit_admin PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD "$statement" | grep -q 'ACCESS_DENIED' || fail "감사 관리 계정이 거부되지 않았다: $statement"
done
ch_as logs_svc DATA_STORE_CLICKHOUSE_PASSWORD "DROP TABLE $AT" | grep -q 'ACCESS_DENIED'   || fail "로그 서비스 계정이 감사 표를 지울 수 있다"
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "EXISTS TABLE $AT")" = 1 ] || fail "감사 표가 사라졌다"
grep -q '계정 전용(추가만)' < <(journalctl --namespace='*' --no-pager -o cat) || fail "server가 감사 전용 계정으로 뜨지 않았다(저널)"
ok "감사 계정: 지우기·고치기·TTL·병합 거부(ACCESS_DENIED), 관리 계정도 행 지우기 거부, 로그 계정 거부, 관리 비밀번호는 root 전용(server에 없음)"

# 3c. 감사 보관 기간은 root 타이머가 맞춘다(FX5): 보안 설정 값을 따르고, 설정 값이 하한보다 짧아도 183일 밑으로 내리지 않는다.
#     PostgreSQL이 멈춰 있으면 실패로 끝나 journald에 남는다(조용히 넘어가지 않는다).
systemctl is-enabled --quiet clips-audit-upkeep.timer || fail "감사 정리 타이머가 켜지지 않았다"
systemctl is-active --quiet clips-audit-upkeep.timer || fail "감사 정리 타이머가 돌지 않는다"
ttl_days() { ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT create_table_query FROM system.tables WHERE database = 'audit' AND name = 'audit_event_v2'" | grep -oE 'toIntervalDay\([0-9]+\)' | grep -oE '[0-9]+'; }
pg() { runuser -u postgres -- /usr/pgsql-18/bin/psql -X -qtA -v ON_ERROR_STOP=1 -d config -c "$1"; }
pg "UPDATE platform.security_settings SET audit_retention_days = 200 WHERE id = true" >/dev/null
systemctl start clips-audit-upkeep.service || fail "감사 정리 실행: $(journalctl -u clips-audit-upkeep --no-pager -o cat | tail -5)"
[ "$(ttl_days)" = 200 ] || fail "감사 보관 기간이 보안 설정(200)을 따르지 않는다: $(ttl_days)"
# 설정 표의 하한 제약을 지운 뒤 짧은 값을 넣는다(server가 DB를 쥐고 값을 바꾼 경우를 흉내낸다).
pg "ALTER TABLE platform.security_settings DROP CONSTRAINT security_settings_audit_retention_days_check" >/dev/null
pg "UPDATE platform.security_settings SET audit_retention_days = 1 WHERE id = true" >/dev/null
systemctl start clips-audit-upkeep.service || fail "감사 정리 실행(짧은 값)"
[ "$(ttl_days)" = 183 ] || fail "감사 보관 기간이 하한 밑으로 내려갔다: $(ttl_days)"
pg "UPDATE platform.security_settings SET audit_retention_days = 365 WHERE id = true" >/dev/null
pg "ALTER TABLE platform.security_settings ADD CONSTRAINT security_settings_audit_retention_days_check CHECK (audit_retention_days BETWEEN 183 AND 3650)" >/dev/null
upkeep_since="$(date '+%Y-%m-%d %H:%M:%S')"
systemctl stop postgresql-18
if systemctl start clips-audit-upkeep.service; then fail "PostgreSQL이 멈췄는데 감사 정리가 성공으로 끝났다"; fi
systemctl start postgresql-18
grep -q '보관 일수를 PostgreSQL에서 읽지 못했다' < <(journalctl -u clips-audit-upkeep --since "$upkeep_since" --no-pager -o cat) \
  || fail "감사 정리 실패가 journald에 없다"
systemctl reset-failed clips-audit-upkeep.service
systemctl start clips-audit-upkeep.service || fail "PostgreSQL을 다시 띄운 뒤 감사 정리"
[ "$(ttl_days)" = 365 ] || fail "감사 보관 기간을 다시 맞추지 못했다: $(ttl_days)"
# server는 PostgreSQL이 멈춘 동안 연결을 잃었다 — 다시 답할 때까지 기다린다(아래 시험이 server를 쓴다).
for _ in $(seq 1 60); do curl -fsS -o /dev/null --max-time 2 http://127.0.0.1:8080/internal/metrics && break; sleep 2; done
ok "감사 보관 기간: root 타이머가 보안 설정을 따른다(200), 하한 183 강제, PostgreSQL 정지 때 실패·journald에 남고 다시 하면 맞춘다"

# 4. cgroup 상한(프로파일 S)과 실행 계정.
[ "$(systemctl show -p MemoryMax --value clips-ingest)" = $((1536 * 1024 * 1024)) ] || fail "ingest MemoryMax"
[ "$(systemctl show -p CPUWeight --value clips-ingest)" = 1000 ] || fail "ingest CPUWeight"
[ "$(systemctl show -p MemoryMax --value clips-forwarder)" = $((700 * 1024 * 1024)) ] || fail "forwarder MemoryMax"
for unit in clips-ingest clips-server clips-realtime clips-forwarder; do
  pid="$(systemctl show -p MainPID --value "$unit")"
  [ "$(ps -o user= -p "$pid")" = clips ] || fail "$unit이 clips 계정이 아니다"
done
findmnt -n -o FSTYPE,OPTIONS /run/clips/journal | grep -q '^tmpfs .*size=1048576k' || fail "Journal tmpfs: $(findmnt -n -o FSTYPE,OPTIONS /run/clips/journal)"
ok "cgroup(MemoryMax·CPUWeight), 실행 계정 clips, Journal 전용 tmpfs 1 GiB"

# 5. 장비 로그 한 줄이 Journal에 들어간다(UDP 514).
for _ in $(seq 1 5); do printf '<134>Dec 25 12:00:00 fw1 test: install-check\n' >/dev/udp/127.0.0.1/514; sleep 0.2; done
sleep 3
[ -f /run/clips/journal/received/head ] || fail "Journal head가 tmpfs에 없다"
ok "UDP 514 수신 → Journal(tmpfs)"

# 6. Journal 모드 바꾸기: performance → durable → performance (C10 MigrateMode, operations.md §4.4).
clips-ctl journal set-mode durable --yes
[ "$(python3 -I -c 'import json; print(json.load(open("/etc/clips/journal.json"))["settings"]["data.journal.mode"])')" = durable ] || fail "모드가 durable이 아니다"
[ -f /var/lib/clips/journal/received/head ] || fail "durable: head가 디스크로 옮겨지지 않았다"
[ ! -f /run/clips/journal/received/head ] || fail "durable: 옛 head가 남았다"
grep -q previous_root /etc/clips/journal.json && fail "previous_root가 남았다"
for unit in clips-ingest clips-realtime clips-forwarder; do systemctl is-active --quiet "$unit" || fail "durable 뒤 $unit 멈춤"; done
clips-ctl journal set-mode performance --yes
[ -f /run/clips/journal/received/head ] || fail "performance: head가 tmpfs로 옮겨지지 않았다"
for unit in clips-ingest clips-realtime clips-forwarder; do systemctl is-active --quiet "$unit" || fail "performance 뒤 $unit 멈춤"; done
ok "Journal 모드 전환 performance → durable → performance (읽는 쪽 함께 재기동)"

# 7. 다시 실행해도 안전하다(OP-N8): 비밀 값·설정이 바뀌지 않는다.
before="$(sha256sum /etc/clips/secrets/server.env /etc/clips/secrets/audit-admin.env /etc/clips/server.properties | sha256sum)"
/usr/sbin/clips-install --yes --address 127.0.0.1 >/root/reinstall.log 2>&1 || { tail -30 /root/reinstall.log; fail "재실행 실패"; }
after="$(sha256sum /etc/clips/secrets/server.env /etc/clips/secrets/audit-admin.env /etc/clips/server.properties | sha256sum)"
[ "$before" = "$after" ] || fail "재실행이 비밀 값·설정을 바꿨다"
ok "재실행(멱등)"

clips-ctl status
