#!/usr/bin/env bash
# 도구 버전의 단일 출처는 mise.toml이다(F6).
# mise.toml의 버전과 저장소의 다른 파일(Gradle wrapper, go.work)이 어긋나면 실패한다.
# CI와 로컬에서 같은 명령으로 돌린다: .github/scripts/check-tool-versions.sh
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

workflow="$repo_root/.github/workflows/ci.yml"
wrapper_properties="$repo_root/gradle/wrapper/gradle-wrapper.properties"
failed=0

fail() {
  printf 'FAIL: %s\n' "$1" >&2
  failed=1
}

# mise.toml [tools]의 값 하나를 읽는다.
mise_version() {
  sed -n "s/^${1}[[:space:]]*=[[:space:]]*\"\([^\"]*\)\".*/\1/p" "$repo_root/mise.toml" | head -n 1
}

java_version="$(mise_version java)"
gradle_version="$(mise_version gradle)"
go_version="$(mise_version go)"

for tool in java gradle go; do
  eval "value=\${${tool}_version}"
  if [ -z "$value" ]; then
    fail "mise.toml의 [tools]에 ${tool} 버전이 없다"
  fi
done

printf 'mise.toml: java=%s gradle=%s go=%s\n' "$java_version" "$gradle_version" "$go_version"

# 1. Gradle wrapper 배포본은 mise.toml의 gradle 버전과 같아야 한다.
if [ -n "$gradle_version" ] \
  && ! grep -q "gradle-${gradle_version}-bin.zip" "$wrapper_properties"; then
  fail "gradle-wrapper.properties의 배포본이 mise.toml의 gradle ${gradle_version}과 다르다"
fi

# 2. go.work의 go 지시문은 mise.toml의 go 버전과 같아야 한다.
go_work_version="$(sed -n 's/^go[[:space:]]\{1,\}\([0-9.]*\).*/\1/p' "$repo_root/go.work" | head -n 1)"
if [ "$go_work_version" != "$go_version" ]; then
  fail "go.work의 go ${go_work_version}이 mise.toml의 go ${go_version}과 다르다"
fi

# 3. 워크플로는 도구 버전을 직접 적지 않는다. 버전은 mise.toml에서만 온다.
if grep -nE '^[[:space:]]*(java-version|go-version|distribution|gradle-version):' "$workflow"; then
  fail "ci.yml이 도구 버전을 직접 적고 있다. mise.toml만 쓴다"
fi

if [ "$failed" -ne 0 ]; then
  exit 1
fi
printf 'OK: mise.toml과 Gradle wrapper, go.work, ci.yml의 버전이 일치한다\n'
