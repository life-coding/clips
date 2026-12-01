#!/usr/bin/env bash
# 실행 가능한 바이너리(ELF, Mach-O, PE)가 커밋되지 않았는지 본다.
#
# 왜 필요한가: `go build ./tools/...`를 루트에서 돌리면 main 패키지마다 확장자 없는
# 바이너리가 저장소 루트에 떨어진다. .gitignore에 이름을 적어 두지만 새 main 패키지를
# 만들면서 빠뜨리기 쉽다. 한 번 커밋되면 히스토리에 영원히 남아 저장소가 무거워진다.
# C1 작업 중 실제로 8MB짜리가 스테이징에 잡혔다.
#
# 커밋된 이진 "데이터"는 막지 않는다. 테스트 픽스처(journal/testdata의 세그먼트)와
# gradle-wrapper.jar는 정당하다. 막는 것은 **실행 파일**뿐이다.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

failed=0

while IFS= read -r path; do
  [ -f "$path" ] || continue
  # 앞 4바이트의 매직으로 실행 파일 형식을 가린다.
  #   7f 45 4c 46  ELF (Linux)
  #   cf fa ed fe  Mach-O 64 little endian (macOS arm64/x86_64)
  #   ce fa ed fe  Mach-O 32
  #   ca fe ba be  Mach-O universal
  #   4d 5a        PE/COFF (Windows .exe)
  magic="$(head -c 4 "$path" 2>/dev/null | od -An -tx1 | tr -d ' \n')"
  case "$magic" in
    7f454c46|cffaedfe|cefaedfe|cafebabe|4d5a*)
      printf 'FAIL: 실행 파일이 커밋돼 있다: %s (매직 %s)\n' "$path" "$magic" >&2
      failed=1
      ;;
  esac
done < <(git ls-files)

if [ "$failed" -ne 0 ]; then
  printf '빌드 산출물은 커밋하지 않는다. .gitignore에 추가하고 git rm --cached 로 뺀다.\n' >&2
  exit 1
fi
printf 'OK: 커밋된 실행 파일이 없다\n'
