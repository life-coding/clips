#!/usr/bin/env sh
# server를 개발 설정(config/server.properties)으로 띄운다. 어디서 불러도 된다.
#   services/server/bootstrap/run-dev.sh
# ClickHouse 비밀번호는 환경 변수 DATA_STORE_CLICKHOUSE_PASSWORD로만 넘긴다(README §2). 비어 있으면
# deploy/compose/.env의 CLICKHOUSE_PASSWORD를 읽어 넘긴다 — 값을 화면이나 파일에 쓰지 않는다.
set -eu
root=$(cd "$(dirname "$0")/../../.." && pwd)
env_file="$root/deploy/compose/.env"
if [ -z "${DATA_STORE_CLICKHOUSE_PASSWORD:-}" ] && [ -f "$env_file" ]; then
    DATA_STORE_CLICKHOUSE_PASSWORD=$(sed -n 's/^CLICKHOUSE_PASSWORD=//p' "$env_file")
    export DATA_STORE_CLICKHOUSE_PASSWORD
fi
cd "$root"
exec ./gradlew --console=plain :services:server:bootstrap:run
