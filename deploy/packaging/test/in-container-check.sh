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

# 3d. 내부 API 공유 토큰(FX10): 설치가 만든 값이 서비스 환경 파일(root 0600)에만 있고, 내부 경로는 토큰 없이·틀린 토큰으로 401,
#     맞는 토큰으로만 열린다. 지표는 토큰 없이 연다. 토큰은 헤더 파일로만 넘긴다(argv에 남기지 않는다).
token="$(sed -n 's/^PLATFORM_INTERNAL_TOKEN=//p' /etc/clips/secrets/server.env)"
[[ "$token" =~ ^[0-9a-f]{64}$ ]] || fail "server.env의 내부 토큰 모양이 틀렸다"
for name in ingest realtime forwarder; do
  file="/etc/clips/secrets/$name.env"
  [ "$(stat -c '%a %U' "$file")" = "600 root" ] || fail "$name.env 권한: $(stat -c '%a %U' "$file")"
  [ "$(sed -n 's/^PLATFORM_INTERNAL_TOKEN=//p' "$file")" = "$token" ] || fail "$name.env의 내부 토큰이 server.env와 다르다"
  if runuser -u clips -- cat "$file" >/dev/null 2>&1; then fail "clips 계정이 $name.env를 읽는다"; fi
done
for unit in clips-ingest clips-server clips-realtime clips-forwarder; do
  pid="$(systemctl show -p MainPID --value "$unit")"
  tr '\0' '\n' <"/proc/$pid/environ" | grep -qx 'PLATFORM_INTERNAL_TOKEN_REQUIRED=true' || fail "$unit에 토큰 필수 표시가 없다"
  tr '\0' '\n' <"/proc/$pid/environ" | grep -qxF -f <(printf 'PLATFORM_INTERNAL_TOKEN=%s\n' "$token") || fail "$unit이 내부 토큰을 받지 못했다"
done
# 찾는 값도 인자로 넘기지 않는다(grep 자신의 인자에 걸리지 않게 -f로).
if grep -lF -f <(printf '%s\n' "$token") /proc/[0-9]*/cmdline 2>/dev/null | grep -q .; then fail "내부 토큰이 프로세스 인자에 있다"; fi
good_headers="$(mktemp /run/check.XXXXXX)"
bad_headers="$(mktemp /run/check.XXXXXX)"
printf 'X-Internal-Token: %s\n' "$token" >"$good_headers"
printf 'X-Internal-Token: %s\n' "dev-not-a-real-internal-api-token" >"$bad_headers"
internal_status() { # <헤더 파일 또는 -> <메서드> <URL>
  local extra=()
  [ "$1" = - ] || extra=(-H @"$1")
  curl -sS -o /dev/null -w '%{http_code}' --max-time 10 "${extra[@]}" -X "$2" -H 'Content-Type: application/json' --data-binary '{}' "$3" || true
}
for target in "GET http://127.0.0.1:8081/internal/config/snapshot?process=ingest&wait=0" \
  "GET http://127.0.0.1:8081/internal/forwarding/snapshot?process=forwarder&wait=0" \
  "POST http://127.0.0.1:8081/internal/alerting/firings" "GET http://127.0.0.1:9101/internal/listeners" \
  "GET http://127.0.0.1:9301/internal/alerting/state" "POST http://127.0.0.1:9401/internal/forwarding/preview"; do
  method="${target%% *}"; url="${target#* }"
  [ "$(internal_status - "$method" "$url")" = 401 ] || fail "토큰 없이 401이 아니다: $target"
  [ "$(internal_status "$bad_headers" "$method" "$url")" = 401 ] || fail "개발 기본값 토큰으로 401이 아니다: $target"
  status="$(internal_status "$good_headers" "$method" "$url")"
  [ "$status" != 401 ] || fail "맞는 토큰으로 401이다: $target"
done
[ "$(curl -sS -o /dev/null -w '%{http_code}' -H @"$good_headers" "http://127.0.0.1:8081/internal/config/snapshot?process=ingest&wait=0")" = 200 ] \
  || fail "맞는 토큰으로 설정 스냅샷이 200이 아니다"
rm -f "$good_headers" "$bad_headers"
for url in http://127.0.0.1:9101/internal/metrics http://127.0.0.1:8080/internal/metrics http://127.0.0.1:9301/internal/metrics \
  http://127.0.0.1:9401/internal/metrics; do
  [ "$(curl -sS -o /dev/null -w '%{http_code}' --max-time 10 "$url")" = 200 ] || fail "지표가 토큰 없이 열리지 않는다: $url"
done
ok "내부 API 토큰: 서비스 환경 파일 0600 root(clips 계정도 못 읽음), 프로세스 인자에 없음, 없음·개발 기본값 401, 맞는 토큰만 통과, 지표는 열림"

# 3e. 업그레이드의 토큰 만들기(lib.sh ensure_internal_token)를 앞 판 장비 모양의 따로 둔 비밀 디렉터리에서 본다: 토큰이 없으면 만들어
#     네 파일에 같은 값을 넣고(다른 줄은 그대로, 0600 root), 다시 해도 바뀌지 않고, 중간에 끊겨 파일 하나가 빠져도 다시 하면 같은 값으로
#     채운다. (업그레이드 시험의 B1은 이 소스로 만든 판이라 토큰 없는 앞 판을 그대로 흉내 낼 수 없다 — 되돌리면 B1이 토큰을 요구한다.)
sim=/root/secrets-sim
rm -rf "$sim" && install -d -m 0700 "$sim"
sed "s|^readonly CLIPS_SECRETS=.*|readonly CLIPS_SECRETS=$sim|" /usr/share/clips-deploy/lib.sh >/root/lib-sim.sh
printf '%s\n' 'DATA_ALERTING_SECRET_KEY=dev-not-a-real-password' 'PLATFORM_DB_POSTGRESQL_PASSWORD=dev-not-a-real-password' >"$sim/server.env"
printf '%s\n' 'DATA_STORE_CLICKHOUSE_PASSWORD=dev-not-a-real-password' >"$sim/ingest.env"
chmod 600 "$sim"/*.env
bash -c 'set -euo pipefail; . /root/lib-sim.sh; ensure_internal_token' >/root/sim1.log 2>&1 || { cat /root/sim1.log; fail "토큰 만들기(앞 판 모양)"; }
sim_token="$(sed -n 's/^PLATFORM_INTERNAL_TOKEN=//p' "$sim/server.env")"
[[ "$sim_token" =~ ^[0-9a-f]{64}$ ]] || fail "만든 토큰 모양"
[ "$sim_token" != "$token" ] || fail "따로 만든 토큰이 장비 토큰과 같다"
for name in server ingest realtime forwarder; do
  [ "$(stat -c '%a %U' "$sim/$name.env")" = "600 root" ] || fail "만든 $name.env 권한"
  [ "$(grep -c '^PLATFORM_INTERNAL_TOKEN=' "$sim/$name.env")" = 1 ] || fail "$name.env에 토큰 줄이 하나가 아니다"
  [ "$(sed -n 's/^PLATFORM_INTERNAL_TOKEN=//p' "$sim/$name.env")" = "$sim_token" ] || fail "$name.env의 토큰이 다르다"
done
grep -q '^PLATFORM_DB_POSTGRESQL_PASSWORD=dev-not-a-real-password$' "$sim/server.env" || fail "server.env의 다른 줄이 사라졌다"
grep -q '^DATA_STORE_CLICKHOUSE_PASSWORD=dev-not-a-real-password$' "$sim/ingest.env" || fail "ingest.env의 다른 줄이 사라졌다"
if grep -qF -f <(printf '%s\n' "$sim_token") /root/sim1.log; then fail "토큰 값이 출력에 나왔다"; fi
before_sim="$(sha256sum "$sim"/*.env)"
bash -c 'set -euo pipefail; . /root/lib-sim.sh; ensure_internal_token' >/root/sim2.log 2>&1 || fail "토큰 만들기 다시 실행"
[ "$before_sim" = "$(sha256sum "$sim"/*.env)" ] || fail "다시 실행이 토큰 파일을 바꿨다"
rm -f "$sim/forwarder.env"
sed -i '/^PLATFORM_INTERNAL_TOKEN=/d' "$sim/realtime.env"
bash -c 'set -euo pipefail; . /root/lib-sim.sh; ensure_internal_token' >/root/sim3.log 2>&1 || fail "끊긴 뒤 다시 실행"
[ "$before_sim" = "$(sha256sum "$sim"/*.env)" ] || fail "끊긴 뒤 다시 실행이 같은 값으로 채우지 않았다"
rm -rf "$sim" /root/lib-sim.sh /root/sim*.log
ok "토큰 만들기(업그레이드 경로): 앞 판 모양에서 생성·네 파일 같은 값·다른 줄 유지·출력에 값 없음, 다시 실행 멱등, 끊긴 뒤 재실행이 채움"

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
before="$(sha256sum /etc/clips/secrets/*.env /etc/clips/server.properties | sha256sum)"
/usr/sbin/clips-install --yes --address 127.0.0.1 >/root/reinstall.log 2>&1 || { tail -30 /root/reinstall.log; fail "재실행 실패"; }
after="$(sha256sum /etc/clips/secrets/*.env /etc/clips/server.properties | sha256sum)"
[ "$before" = "$after" ] || fail "재실행이 비밀 값·설정을 바꿨다"
ok "재실행(멱등)"

clips-ctl status
