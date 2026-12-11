#!/usr/bin/env bash
# I1 측정 패키지를 만든다. 저장소 루트에서 돌린다(Go·Gradle·JDK가 있는 빌드 기계).
#
#   tools/bench/package/package.sh [-o 출력폴더] [--arch amd64|arm64] [--clickhouse 경로|docker] [--jdk 리눅스JDK폴더]
#
# 결과: <출력폴더>/clips-bench/ 와 clips-bench.tar.gz. 측정 기계(리눅스)에 복사해
# ./run-bench.sh 하나로 돈다. 측정 기계에는 인터넷·Go·Gradle이 필요 없다.
#   --arch              : 측정 기계의 CPU. 기본 amd64. Apple Silicon의 Docker Linux VM은 arm64다
#   --clickhouse docker : 저장소가 고정한 이미지(deploy/compose)에서 clickhouse 실행 파일을 꺼낸다
#   --jdk               : 측정 기계에 Java 25가 없으면 리눅스용 JDK 폴더를 같이 넣는다
set -euo pipefail

OUT=build/bench-package
ARCH=amd64
CH=
JDK=
while [ $# -gt 0 ]; do
  case $1 in
    -o) OUT=$2; shift 2 ;;
    --arch) ARCH=$2; shift 2 ;;
    --clickhouse) CH=$2; shift 2 ;;
    --jdk) JDK=$2; shift 2 ;;
    *) echo "모르는 인자: $1" >&2; exit 2 ;;
  esac
done
case $ARCH in
  amd64|arm64) ;;
  *) echo "--arch는 amd64 또는 arm64다: $ARCH" >&2; exit 2 ;;
esac
ROOT=$(git rev-parse --show-toplevel)
cd "$ROOT"
P=$OUT/clips-bench
rm -rf "$P"
mkdir -p "$P/bin" "$P/java" "$P/schema/ddl/clickhouse" "$P/spec/ir"

echo "Go 실행 파일 (linux/$ARCH)"
for t in tools/bench tools/loggen services/ingest/go/cmd/ingest-go; do
  GOOS=linux GOARCH=$ARCH CGO_ENABLED=0 go build -trimpath -o "$P/bin/$(basename "$t")" "./$t"
done

echo "Java 배포본 (installDist)"
./gradlew -q :services:ingest:java:installDist :services:store-lucene:installDist :services:server:bootstrap:installDist
cp -r services/ingest/java/build/install/ingest-java "$P/java/"
cp -r services/store-lucene/build/install/store-lucene "$P/java/"
cp -r services/server/bootstrap/build/install/clips-server "$P/java/"
# 리눅스에서 돌리므로 윈도 배치 파일은 뺀다.
find "$P/java" -name '*.bat' -delete

cp schema/log-schema.json "$P/schema/"
cp schema/ddl/clickhouse/create.sql "$P/schema/ddl/clickhouse/"
cp -r spec/ir/examples "$P/spec/ir/"
cp tools/bench/package/run-bench.sh tools/bench/package/bench.conf tools/bench/package/i4-hook.sh "$P/"
cp docs/poc/appliance-guide.md "$P/README.md"
# 질의 목록(사람이 직접 돌리는 검색·통계 측정, docs/poc/query-catalog.md). bash·curl·awk만으로 돈다.
mkdir -p "$P/catalog"
cp tools/bench/catalog/run-catalog.sh tools/bench/catalog/queries.tsv tools/bench/catalog/queries.json "$P/catalog/"
cp docs/poc/query-catalog.md "$P/catalog/README.md"
chmod +x "$P/run-bench.sh" "$P/i4-hook.sh" "$P/catalog/run-catalog.sh" "$P"/bin/* "$P"/java/*/bin/*

if [ "$CH" = docker ]; then
  img=$(grep -o "clickhouse/clickhouse-server:[0-9.]*" "$ROOT/deploy/compose/docker-compose.yml" | head -1)
  echo "clickhouse 실행 파일을 $img 에서 꺼낸다"
  cid=$(docker create "$img")
  docker cp "$cid:/usr/bin/clickhouse" "$P/bin/clickhouse"
  docker rm "$cid" >/dev/null
elif [ -n "$CH" ]; then
  cp "$CH" "$P/bin/clickhouse"
fi
[ -f "$P/bin/clickhouse" ] || echo "주의: bin/clickhouse가 없다. 측정 기계에서 CH_MODE=external로만 돈다" >&2

if [ -n "$JDK" ]; then
  [ -x "$JDK/bin/java" ] || { echo "--jdk에 bin/java가 없다: $JDK" >&2; exit 2; }
  cp -r "$JDK" "$P/jdk"
fi

git rev-parse HEAD >"$P/VERSION"
tar -C "$OUT" -czf "$OUT/clips-bench.tar.gz" clips-bench
du -sh "$OUT/clips-bench.tar.gz"
