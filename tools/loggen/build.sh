#!/usr/bin/env bash
# loggen 배포물 만들기: 화면(web/apps/loadgen-ui)과 내장 스키마를 넣은 리눅스 정적 바이너리 (작업 B3).
#
#   tools/loggen/build.sh                 # bin/loggen-linux-amd64, bin/loggen-linux-arm64
#   ARCHS=amd64 tools/loggen/build.sh     # 한 아키텍처만
#   SKIP_WEB=1 tools/loggen/build.sh      # 화면을 이미 빌드했으면 건너뛴다
#
# go:embed는 Go 모듈(tools/) 밖을 볼 수 없어서, 화면 빌드 결과와 schema/log-schema.json·dictionaries를
# tools/internal/assets/로 복사한 뒤 빌드한다. 복사본은 .gitignore로 커밋하지 않는다.
# Windows 네이티브 빌드는 만들지 않는다(사용자 결정: WSL·Docker로 쓴다).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
VERSION="${VERSION:-$(git -C "$ROOT" describe --tags --always --dirty 2>/dev/null || echo dev)}"
OUT="${OUT:-$ROOT/bin}"
ARCHS="${ARCHS:-amd64 arm64}"
PNPM="${PNPM:-npx -y pnpm@12.23.0}"
ASSETS="$ROOT/tools/internal/assets"

if [ "${SKIP_WEB:-0}" != "1" ]; then
  echo "== 화면 빌드 (web/apps/loadgen-ui)"
  (cd "$ROOT/web" && $PNPM install --frozen-lockfile && $PNPM --filter loadgen-ui run build)
fi
if [ ! -f "$ROOT/web/apps/loadgen-ui/dist/index.html" ]; then
  echo "화면 빌드 결과가 없다: web/apps/loadgen-ui/dist (SKIP_WEB=1을 빼고 다시 돌린다)" >&2
  exit 1
fi

echo "== 내장 파일 복사 → tools/internal/assets"
find "$ASSETS/ui" "$ASSETS/schema" -mindepth 1 ! -name README.txt -exec rm -rf {} +
cp -R "$ROOT/web/apps/loadgen-ui/dist/." "$ASSETS/ui/"
cp "$ROOT/schema/log-schema.json" "$ASSETS/schema/"
mkdir -p "$ASSETS/schema/dictionaries"
cp "$ROOT/schema/dictionaries/"*.json "$ASSETS/schema/dictionaries/"

mkdir -p "$OUT"
for arch in $ARCHS; do
  echo "== go build linux/$arch ($VERSION)"
  (cd "$ROOT/tools" && GOWORK=off CGO_ENABLED=0 GOOS=linux GOARCH="$arch" \
    go build -trimpath -ldflags "-s -w -X main.version=$VERSION" -o "$OUT/loggen-linux-$arch" ./loggen)
  ls -l "$OUT/loggen-linux-$arch"
done
