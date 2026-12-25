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
done </etc/clips/secrets/server.env
[ "$(stat -c '%a %U' /etc/clips/secrets/server.env)" = "600 root" ] || fail "server.env 권한"
[ "$(stat -c '%a %U' /etc/clips/secrets)" = "700 root" ] || fail "secrets 디렉터리 권한"
if grep -qF -- "$(cat "$pw_file")" /var/log/clips-install.log; then fail "1회용 비밀번호가 설치 로그에 있다"; fi
ok "비밀 값 노출 없음(설치 로그·저널·설정 파일), 비밀 파일 0600"

# 3b. 감사 본체 계정(작업 P5, AC-N9): server가 감사 전용 계정으로 기동했고, 그 계정으로는 감사 표를 지우거나 고칠 수 없다.
#     로그 서비스 계정도 감사 DB에 닿지 않는다. 자격 증명은 헤더 파일로만 넘긴다(argv에 남기지 않는다).
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_PASSWORD=' /etc/clips/secrets/server.env || fail "감사 계정 비밀번호가 server.env에 없다"
grep -q '^PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD=' /etc/clips/secrets/server.env || fail "감사 관리 계정 비밀번호가 없다"
ch_as() { # <계정> <비밀 값 키> <문>
  local headers value
  value="$(grep "^$2=" /etc/clips/secrets/server.env | cut -d= -f2-)"
  headers="$(mktemp /run/check.XXXXXX)"
  printf 'X-ClickHouse-User: %s
X-ClickHouse-Key: %s
' "$1" "$value" >"$headers"
  curl -sS --max-time 30 -H @"$headers" --data-binary "$3" http://127.0.0.1:8123/ || true
  rm -f "$headers"
}
for _ in $(seq 1 30); do
  [ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "EXISTS TABLE audit.audit_event")" = 1 ] && break
  sleep 1
done
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "EXISTS TABLE audit.audit_event")" = 1 ] || fail "server가 감사 표를 만들지 않았다"
ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "SELECT count() FROM audit.audit_event" | grep -qE '^[0-9]+$'   || fail "감사 계정이 감사 표를 읽지 못한다"
for statement in "ALTER TABLE audit.audit_event DELETE WHERE 1" "ALTER TABLE audit.audit_event UPDATE reason = 'x' WHERE 1"   "TRUNCATE TABLE audit.audit_event" "DROP TABLE audit.audit_event"   "ALTER TABLE audit.audit_event MODIFY TTL toDateTime(occurred_at) + INTERVAL 1 DAY"; do
  ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "$statement" | grep -q 'ACCESS_DENIED' || fail "감사 계정이 거부되지 않았다: $statement"
done
ch_as logs_svc DATA_STORE_CLICKHOUSE_PASSWORD "DROP TABLE audit.audit_event" | grep -q 'ACCESS_DENIED'   || fail "로그 서비스 계정이 감사 표를 지울 수 있다"
[ "$(ch_as audit_writer PLATFORM_AUDIT_CLICKHOUSE_PASSWORD "EXISTS TABLE audit.audit_event")" = 1 ] || fail "감사 표가 사라졌다"
journalctl --namespace='*' --no-pager -o cat | grep -q '계정 전용(추가만)' || fail "server가 감사 전용 계정으로 뜨지 않았다(저널)"
ok "감사 계정: 지우기·고치기·TTL 바꾸기·표 지우기 거부(ACCESS_DENIED), 로그 계정도 거부, server는 전용 계정"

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
before="$(sha256sum /etc/clips/secrets/server.env /etc/clips/server.properties | sha256sum)"
/usr/sbin/clips-install --yes --address 127.0.0.1 >/root/reinstall.log 2>&1 || { tail -30 /root/reinstall.log; fail "재실행 실패"; }
after="$(sha256sum /etc/clips/secrets/server.env /etc/clips/server.properties | sha256sum)"
[ "$before" = "$after" ] || fail "재실행이 비밀 값·설정을 바꿨다"
ok "재실행(멱등)"

clips-ctl status
