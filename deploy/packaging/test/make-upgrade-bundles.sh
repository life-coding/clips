#!/usr/bin/env bash
# 업그레이드 시험 번들 세 개를 만든다(작업 OP2). 저장소 루트에서:
#
#   deploy/packaging/test/make-upgrade-bundles.sh     # 결과: build/upgrade-test/{b1,b2,b3}.tar, bundle-key.gpg, VERSIONS
#
#   b1  지금 코드, 판 0.<시각>.1                         — 처음 설치할 판
#   b2  같은 코드, 판 0.<시각>.2, **시험용 키로 서명**    — 업그레이드 성공(서명 검사 --trusted-key)
#   b3  같은 코드에서 server의 PostgreSQL 드라이버를 뺀 판 0.<시각>.3 — server가 뜨지 못한다 → 건강 확인 실패 → 자동 되돌림
#
# 시험용 서명 키는 이 실행에서 새로 만들고(임시 GNUPGHOME) 공개 키만 남긴다 — 비밀 키는 실행이 끝나면 지운다. 출시 키가 아니다.
# 빌드 산출물(Go·Java·콘솔)은 첫 번들에서 한 번 만들고 둘째·셋째는 REUSE_STAGE=1로 RPM 단계만 다시 한다.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
cd "$repo_root"
readonly OUT="$repo_root/build/upgrade-test"
readonly STAGE="$repo_root/build/bundle/stage"
stamp="$(date -u +%Y%m%d%H%M)"
log() { printf '[make-upgrade-bundles] %s\n' "$*"; }

rm -rf "$OUT"
mkdir -p "$OUT"
gnupg_home="$(mktemp -d)"
cleanup() { rm -rf "$gnupg_home"; }
trap cleanup EXIT
chmod 700 "$gnupg_home"
export GNUPGHOME="$gnupg_home"
gpg --batch --quiet --pinentry-mode loopback --passphrase '' --quick-generate-key "upgrade-test@example.invalid" ed25519 sign 1d
gpg --batch --export "upgrade-test@example.invalid" >"$OUT/bundle-key.gpg"

build() {
  local name="$1" release="$2"
  shift 2
  BUNDLE_RELEASE="$release" "$@"
  mv build/bundle/out/clips-bundle-*.tar "$OUT/$name.tar"
  log "$name: $(basename "$(tar -tf "$OUT/$name.tar" | head -n 1)")"
}

# REUSE_STAGE=1이면 b1도 앞선 산출물을 다시 쓴다(deploy/install만 고쳤을 때).
build b1 "0.$stamp.1" env REUSE_STAGE="${REUSE_STAGE:-0}" deploy/packaging/build-bundle.sh
build b2 "0.$stamp.2" env REUSE_STAGE=1 deploy/packaging/build-bundle.sh --sign-key "upgrade-test@example.invalid"
# b3: server lib에서 PostgreSQL 드라이버를 잠깐 빼고 만든다(뒤에 되돌린다). 다른 판과 같은 코드라 실패 원인이 하나다.
driver="$(find "$STAGE/server/lib" -maxdepth 1 -name 'postgresql-*.jar' | head -n 1)"
[ -n "$driver" ] || { log "server lib에 PostgreSQL 드라이버가 없다"; exit 1; }
mv "$driver" "$OUT/"
restore() { mv "$OUT/$(basename "$driver")" "$STAGE/server/lib/"; rm -rf "$gnupg_home"; }
trap restore EXIT
build b3 "0.$stamp.3" env REUSE_STAGE=1 deploy/packaging/build-bundle.sh
CLIPS_VERSION="$(sed -n 's/^projectVersion=\(.*\)-SNAPSHOT$/\1/p' gradle.properties)"
printf '%s-0.%s.1 %s-0.%s.2 %s-0.%s.3\n' "$CLIPS_VERSION" "$stamp" "$CLIPS_VERSION" "$stamp" "$CLIPS_VERSION" "$stamp" \
  >"$OUT/VERSIONS"
log "판: $(cat "$OUT/VERSIONS")"
