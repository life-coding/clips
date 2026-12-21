#!/usr/bin/env bash
# 도구 버전의 단일 출처는 mise.toml이다(F6, F8).
# mise.toml의 버전과 저장소의 다른 파일(Gradle wrapper, go.work, .golangci.yml)이
# 어긋나면 실패한다.
# CI와 로컬에서 같은 명령으로 돌린다: .github/scripts/check-tool-versions.sh
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

workflow="$repo_root/.github/workflows/ci.yml"
wrapper_properties="$repo_root/gradle/wrapper/gradle-wrapper.properties"
golangci_config="$repo_root/.golangci.yml"
# Go 명령의 대상 경로. AGENTS.md §3과 같아야 하고, ci.yml의 모든 go 잡이 같은 값을 써야 한다.
go_paths='./journal/go/... ./schema/gen/go/... ./services/ingest/go/... ./services/forwarder/go/... ./spec/verify/... ./tools/...'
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
golangci_version="$(mise_version golangci-lint)"

# 정적 분석 도구(F8)도 mise.toml이 단일 출처다. 빠지면 CI가 조용히 검사를 건너뛴다.
for tool in java gradle go gitleaks golangci-lint actionlint shellcheck; do
  if [ -z "$(mise_version "$tool")" ]; then
    fail "mise.toml의 [tools]에 ${tool} 버전이 없다"
  fi
done

printf 'mise.toml: java=%s gradle=%s go=%s golangci-lint=%s\n' \
  "$java_version" "$gradle_version" "$go_version" "$golangci_version"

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
#    정적 분석 도구용 액션(golangci-lint-action, gitleaks-action 등)의 version 입력도 막는다.
if grep -nE '^[[:space:]]*(java-version|go-version|distribution|gradle-version|golangci-lint-version|gitleaks-version|node-version|pnpm-version|actionlint-version|version):' "$workflow"; then
  fail "ci.yml이 도구 버전을 직접 적고 있다. mise.toml만 쓴다"
fi

# 4. .golangci.yml의 `version`은 설정 스키마 버전이고, golangci-lint의 메이저 버전과 같다.
#    도구를 올렸는데 설정을 그대로 두면 run이 애매한 오류를 낸다. 여기서 먼저 잡는다.
if [ -n "$golangci_version" ]; then
  golangci_major="${golangci_version%%.*}"
  config_schema="$(sed -n 's/^version:[[:space:]]*"\{0,1\}\([0-9]*\)"\{0,1\}[[:space:]]*$/\1/p' \
    "$golangci_config" | head -n 1)"
  if [ "$config_schema" != "$golangci_major" ]; then
    fail ".golangci.yml의 version ${config_schema:-없음}이 mise.toml의 golangci-lint ${golangci_version}의 메이저 버전과 다르다"
  fi
fi

# 5. ci.yml에서 Go 명령의 대상 경로는 모든 잡이 같아야 한다(AGENTS.md §3).
#    go 잡만 고치고 go-lint 잡을 빼먹으면 새 모듈이 조용히 검사에서 빠진다.
go_path_lines="$(grep -nE 'run:[[:space:]]*(go (build|test|vet)|golangci-lint run)' "$workflow" || true)"
if [ -z "$go_path_lines" ]; then
  fail "ci.yml에서 Go 명령을 찾지 못했다. 이 검사가 아직 유효한지 확인한다"
else
  while IFS= read -r line; do
    case "$line" in
      *"$go_paths"*) ;;
      *) fail "ci.yml의 Go 명령이 기준 경로 목록과 다르다: ${line}" ;;
    esac
  done <<EOF
$go_path_lines
EOF
fi

if [ "$failed" -ne 0 ]; then
  exit 1
fi
printf 'OK: mise.toml과 Gradle wrapper, go.work, ci.yml의 버전이 일치한다\n'
