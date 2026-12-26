#!/usr/bin/env bash
# 업그레이드·되돌림·백업 왕복 시험(작업 OP2 완료 기준): rockylinux:9 + systemd 컨테이너, **네트워크를 끊고**
# 판 모를 서명 없는 번들 거절 → b1 설치 → in-container-upgrade-check.sh(백업 → b2 업그레이드 → b3 실패·자동 되돌림 → 수동 되돌림 → 백업 복원 → 로그 상한 → 비밀 값).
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

# 서명 없는 번들의 판을 알 수 없으면(VERSION이 없거나 모양이 다름) --allow-unsigned여도 설치하지 않는다 — 개발 빌드인지 모른다.
# 체크섬 목록도 맞춰 고친다(서명이 없으니 누구나 고칠 수 있다). 아무것도 깔리지 않아야 한다.
log "판을 알 수 없는 서명 없는 번들은 거절"
docker exec "$NAME" bash -c '
  set -euo pipefail
  for variant in missing garbage; do
    rm -rf /root/nov && mkdir -p /root/nov && tar -C /root/nov -xf /root/bundles/b1.tar
    b=$(ls -d /root/nov/clips-bundle-*)
    case $variant in
      missing) rm -f "$b/VERSION" ;;
      garbage) printf "release\n" >"$b/VERSION" ;;
    esac
    (cd "$b" && find . -type f ! -name SHA256SUMS ! -name SHA256SUMS.asc -printf "%P\n" | LC_ALL=C sort | xargs -d "\n" sha256sum >SHA256SUMS)
    if "$b/clips-install" --allow-unsigned --yes --address 127.0.0.1 >/root/nov.log 2>&1; then
      echo "VERSION $variant: 설치됐다"; exit 1
    fi
    grep -q "VERSION이 없거나 판 모양이 아니다" /root/nov.log || { tail -20 /root/nov.log; exit 1; }
    if rpm -q clips-deploy >/dev/null 2>&1; then echo "VERSION $variant: clips-deploy가 깔렸다"; exit 1; fi
  done
  rm -rf /root/nov'

log "b1($b1) 설치"
docker exec "$NAME" bash -c 'mkdir -p /root/b1 && tar -C /root/b1 -xf /root/bundles/b1.tar && /root/b1/clips-bundle-*/clips-install --allow-unsigned --yes --address 127.0.0.1 >/root/install.log 2>&1 || { tail -40 /root/install.log; exit 1; }'

log "업그레이드 $b1 → $b2 → $b3(실패·되돌림) → 수동 되돌림 → 백업 복원"
start=$(date +%s)
docker exec "$NAME" bash /root/check.sh "$b1" "$b2" "$b3"
log "통과 ($(( $(date +%s) - start ))초)"
