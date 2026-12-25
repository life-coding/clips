#!/usr/bin/env bash
# 번들 설치 시험(작업 OP1 할 일 5): rockylinux:9 + systemd 컨테이너에 번들을 넣고 **네트워크를 끊은 채** 설치 →
# 서비스 기동 → 첫 로그인 API까지 확인한다. 저장소 루트에서:
#
#   deploy/packaging/test/install-test.sh build/bundle/out/clips-bundle-<판>.x86_64.tar [--keep]
#
# systemd를 컨테이너의 PID 1로 띄운다(--privileged, cgroup v2). 실제 장비와 다른 점은 README "설치 시험"에 적었다.
# --keep이면 끝난 뒤 컨테이너를 남긴다(docker exec -it clips-install-test bash로 들어가 본다).
set -euo pipefail

bundle_tar="${1:?번들 tar 경로}"
keep="${2:-}"
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
readonly NAME=clips-install-test
readonly IMAGE=clips-install-test:rocky9
export MSYS_NO_PATHCONV=1

log() { printf '[install-test] %s\n' "$*"; }
host_path() {
  if command -v cygpath >/dev/null; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

docker build -q -t "$IMAGE" "$(host_path "$repo_root/deploy/packaging/test")" >/dev/null
docker rm -f "$NAME" >/dev/null 2>&1 || true
docker run -d --name "$NAME" --privileged --cgroupns=private --tmpfs /tmp --tmpfs /run --tmpfs /run/lock \
  "$IMAGE" >/dev/null
cleanup() {
  if [ "$keep" != --keep ]; then docker rm -f "$NAME" >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT

# 폐쇄망 흉내: 번들을 넣기 전에 네트워크를 끊는다. 설치가 인터넷에 닿으려 하면 실패한다.
docker network disconnect bridge "$NAME"
docker exec "$NAME" bash -c 'for _ in $(seq 1 60); do s=$(systemctl is-system-running 2>/dev/null || true); case $s in running|degraded) exit 0;; esac; sleep 1; done; exit 1'
docker cp "$(host_path "$bundle_tar")" "$NAME:/root/bundle.tar"
docker cp "$(host_path "$repo_root/deploy/packaging/test/in-container-check.sh")" "$NAME:/root/in-container-check.sh"
docker exec "$NAME" bash -c 'mkdir -p /root/bundle && tar -C /root/bundle -xf /root/bundle.tar'

log "1차 설치"
start=$(date +%s)
docker exec "$NAME" bash -c '/root/bundle/clips-bundle-*/clips-install --allow-unsigned --yes --address 127.0.0.1'
log "설치 시간: $(( $(date +%s) - start ))초"

log "설치 뒤 점검(로그인 API·비밀 값 노출·cgroup·Journal 모드 전환·재실행)"
docker exec "$NAME" bash /root/in-container-check.sh
log "통과"
