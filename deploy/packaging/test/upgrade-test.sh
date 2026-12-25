#!/usr/bin/env bash
# 업그레이드·되돌림·백업 왕복 시험(작업 OP2 완료 기준): rockylinux:9 + systemd 컨테이너, **네트워크를 끊고**
# b1 설치 → in-container-upgrade-check.sh(백업 → b2 업그레이드 → b3 실패·자동 되돌림 → 수동 되돌림 → 백업 복원 → 로그 상한 → 비밀 값).
# 저장소 루트에서(먼저 make-upgrade-bundles.sh):
#
#   deploy/packaging/test/upgrade-test.sh [build/upgrade-test] [--keep]
set -euo pipefail

dir="${1:-build/upgrade-test}"
keep="${2:-}"
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
readonly NAME=clips-upgrade-test
readonly IMAGE=clips-install-test:rocky9
export MSYS_NO_PATHCONV=1

log() { printf '[upgrade-test] %s\n' "$*"; }
host_path() {
  if command -v cygpath >/dev/null; then cygpath -m "$1"; else printf '%s' "$1"; fi
}
read -r b1 b2 b3 <"$dir/VERSIONS"

docker build -q -t "$IMAGE" "$(host_path "$repo_root/deploy/packaging/test")" >/dev/null
docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --name "$NAME" --privileged --cgroupns=private --tmpfs /tmp --tmpfs /run --tmpfs /run/lock "$IMAGE" >/dev/null
cleanup() {
  if [ "$keep" != --keep ]; then docker rm -f "$NAME" >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT

# 폐쇄망 흉내: 번들을 넣기 전에 네트워크를 끊는다.
docker network disconnect bridge "$NAME"
docker exec "$NAME" bash -c 'for _ in $(seq 1 60); do s=$(systemctl is-system-running 2>/dev/null || true); case $s in running|degraded) exit 0;; esac; sleep 1; done; exit 1'
docker exec "$NAME" mkdir -p /root/bundles
for name in b1 b2 b3; do
  docker cp "$(host_path "$dir/$name.tar")" "$NAME:/root/bundles/$name.tar"
done
docker cp "$(host_path "$dir/bundle-key.gpg")" "$NAME:/root/bundle-key.gpg"
docker cp "$(host_path "$repo_root/deploy/packaging/test/in-container-upgrade-check.sh")" "$NAME:/root/check.sh"

log "b1($b1) 설치"
docker exec "$NAME" bash -c 'mkdir -p /root/b1 && tar -C /root/b1 -xf /root/bundles/b1.tar && /root/b1/clips-bundle-*/clips-install --allow-unsigned --yes --address 127.0.0.1 >/root/install.log 2>&1 || { tail -40 /root/install.log; exit 1; }'

log "업그레이드 $b1 → $b2 → $b3(실패·되돌림) → 수동 되돌림 → 백업 복원"
start=$(date +%s)
docker exec "$NAME" bash /root/check.sh "$b1" "$b2" "$b3"
log "통과 ($(( $(date +%s) - start ))초)"
