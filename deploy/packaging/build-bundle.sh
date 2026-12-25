#!/usr/bin/env bash
# 오프라인 설치 번들 만들기(작업 OP1 T1·T2, docs/spec/operations.md §4.1). 저장소 루트에서:
#
#   deploy/packaging/build-bundle.sh            # 결과: build/bundle/out/clips-bundle-<판>.x86_64.tar
#
# 필요한 것: bash, git, go, java(./gradlew), node·pnpm(mise.toml 판), docker. Linux(CI)와 Windows Git Bash에서 돈다.
# 1) 이 호스트에서 산출물을 만든다: Go(linux/amd64 정적), Java(installDist jar 묶음), 콘솔(vite build), schema 콘텐츠.
# 2) rockylinux:9 컨테이너(container-build.sh)에서 jlink 런타임·RPM·3rd-party RPM 내려받기·로컬 저장소·SBOM·체크섬을 만든다.
# 번들은 저장소에 커밋하지 않는다(build/는 .gitignore).
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"
# shellcheck source=deploy/packaging/versions.env
. deploy/packaging/versions.env

readonly WORK="$repo_root/build/bundle"
readonly STAGE="$WORK/stage"
readonly OUT="$WORK/out"
readonly CACHE="$repo_root/build/bundle-cache"

log() { printf '[build-bundle] %s\n' "$*"; }

# --- 판 ---------------------------------------------------------------------------------------------------------
# gradle.properties의 projectVersion이 기준이다. SNAPSHOT이면 RPM Release에 시각·커밋을 붙여 빌드마다 판이 달라지게 한다
# (같은 판 이름의 다른 내용이 장비에 섞이지 않게). RPM 판에는 '-'를 쓸 수 없다.
project_version="$(sed -n 's/^projectVersion=\(.*\)$/\1/p' gradle.properties)"
CLIPS_VERSION="${project_version%-SNAPSHOT}"
if [ "$CLIPS_VERSION" != "$project_version" ]; then
  CLIPS_RELEASE="0.$(date -u +%Y%m%d%H%M).git$(git rev-parse --short=8 HEAD)"
else
  CLIPS_RELEASE=1
fi
[[ "$CLIPS_VERSION" =~ ^[0-9]+(\.[0-9]+)*$ ]] || { log "projectVersion을 RPM 판으로 쓸 수 없다: $project_version"; exit 1; }
log "판 $CLIPS_VERSION-$CLIPS_RELEASE"

# Windows Git Bash: docker에 넘길 경로를 Windows 경로로 바꾼다(MSYS_NO_PATHCONV로 /work 같은 인자는 그대로 둔다).
host_path() {
  if command -v cygpath >/dev/null; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

# REUSE_STAGE=1: 앞선 실행의 산출물(Go·Java·콘솔·schema)을 그대로 쓰고 deploy/install과 컨테이너 단계만 다시 한다(설치 스크립트를
# 고치며 시험할 때). CI는 쓰지 않는다.
rm -rf "$OUT"
mkdir -p "$OUT" "$CACHE"
if [ "${REUSE_STAGE:-0}" = 1 ] && [ -f "$STAGE/console/index.html" ]; then
  log "앞선 산출물을 다시 쓴다(REUSE_STAGE=1)"
else
rm -rf "$STAGE"
mkdir -p "$STAGE"

# --- 1. Go ------------------------------------------------------------------------------------------------------
# CGO 없이 정적으로 만든다 — 장비의 glibc 판에 묶이지 않게. -trimpath: 빌드한 PC의 경로가 바이너리에 남지 않게.
build_go() {
  local out="$1" pkg="$2"
  GOOS=linux GOARCH=amd64 CGO_ENABLED=0 go build -trimpath -ldflags '-s -w' -o "$out" "$pkg"
}
log "Go 빌드"
build_go "$STAGE/ingest/bin/ingest-go" ./services/ingest/go/cmd/ingest-go
build_go "$STAGE/forwarder/bin/forwarder" ./services/forwarder/go/cmd/forwarder
build_go "$STAGE/tools/bin/journal-cli" ./tools/journal-cli
for binary in "$STAGE"/ingest/bin/ingest-go "$STAGE"/forwarder/bin/forwarder "$STAGE"/tools/bin/journal-cli; do
  go version -m "$binary"
done >"$STAGE/go-modules.txt"

# --- 2. Java ----------------------------------------------------------------------------------------------------
log "Java 빌드(installDist)"
./gradlew --quiet :services:server:bootstrap:installDist :services:realtime:installDist
mkdir -p "$STAGE/server" "$STAGE/realtime"
cp -r services/server/bootstrap/build/install/clips-server/lib "$STAGE/server/lib"
cp -r services/realtime/build/install/realtime/lib "$STAGE/realtime/lib"

# --- 3. 콘솔 ----------------------------------------------------------------------------------------------------
# mise.toml의 node·pnpm 판으로 만든다. 호스트에 그 pnpm이 없으면(예: Windows에서 packageManager 판 전환이 깨진 경우) 같은 판의
# node 컨테이너에서 만든다 — web/을 읽기 전용으로 붙이고 컨테이너 안 복사본에서 설치·빌드해 작업 트리의 node_modules를 건드리지 않는다.
node_version="$(sed -n 's/^node[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' mise.toml)"
pnpm_version="$(sed -n 's/^pnpm[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' mise.toml)"
mkdir -p "$WORK/console-dist"
rm -rf "${WORK:?}/console-dist/"*
if [ "$(cd web && pnpm --version 2>/dev/null)" = "$pnpm_version" ]; then
  log "콘솔 빌드(vite, 호스트 pnpm $pnpm_version)"
  pnpm --dir web install --frozen-lockfile --silent
  pnpm --dir web --filter poc-console run build >/dev/null
  cp -r web/apps/poc-console/dist/. "$WORK/console-dist/"
else
  log "콘솔 빌드(vite, 컨테이너 node:$node_version + pnpm $pnpm_version)"
  MSYS_NO_PATHCONV=1 docker run --rm \
    -v "$(host_path "$repo_root/web"):/src:ro" -v "$(host_path "$WORK/console-dist"):/out" \
    "node:${node_version}-bookworm-slim" bash -c "set -euo pipefail
      mkdir /tmp/web && cd /src && tar --exclude=node_modules --exclude=dist -cf - . | tar -C /tmp/web -xf -
      cd /tmp/web && npm install -g --silent pnpm@$pnpm_version
      pnpm install --frozen-lockfile --silent && pnpm --filter poc-console run build >/dev/null
      cp -r apps/poc-console/dist/. /out/"
fi
# 소스맵은 넣지 않는다 — 크기가 크고 소스 구조를 그대로 드러낸다.
mkdir -p "$STAGE/console"
(cd "$WORK/console-dist" && find . -type f ! -name '*.map' -print0 | xargs -0 -I{} cp --parents {} "$STAGE/console/")
[ -f "$STAGE/console/index.html" ] || { log "콘솔 빌드에 index.html이 없다"; exit 1; }

# --- 4. schema 콘텐츠(ingest content_dir, ClickHouse create.sql) ---------------------------------------------------
# 코드 생성기·생성물·골든 테스트는 실행에 쓰지 않는다. model/(필드·매핑 JSON)은 ingest가 읽는 콘텐츠다.
mkdir -p "$STAGE/schema"
for entry in schema/*; do
  case "${entry##*/}" in gen | generator | golden | README.md) continue ;; esac
  cp -r "$entry" "$STAGE/schema/"
done

fi

# --- 5. deploy/install(clips-deploy RPM 내용) ----------------------------------------------------------------------
rm -rf "$STAGE/deploy"
cp -r deploy/install "$STAGE/deploy"
# ClickHouse INSERT 확정 설정은 compose와 같은 파일을 쓴다(그 파일 주석, operations.md §4.1).
cp deploy/compose/clickhouse/config/config.d/02-insert-durability.xml "$STAGE/deploy/clickhouse/"
chmod 0755 "$STAGE/deploy/clips-install" "$STAGE/deploy/clips-ctl"

# --- 6. 컨테이너에서 마무리 ---------------------------------------------------------------------------------------
log "컨테이너($BUILD_IMAGE)에서 RPM·번들"
MSYS_NO_PATHCONV=1 docker run --rm \
  -v "$(host_path "$repo_root/deploy/packaging"):/work/packaging:ro" \
  -v "$(host_path "$STAGE"):/work/stage" \
  -v "$(host_path "$CACHE"):/work/cache" \
  -v "$(host_path "$OUT"):/work/out" \
  -e CLIPS_VERSION="$CLIPS_VERSION" -e CLIPS_RELEASE="$CLIPS_RELEASE" \
  "$BUILD_IMAGE" bash /work/packaging/rpm/container-build.sh
ls -l "$OUT"/*.tar
