#!/usr/bin/env bash
# I4 엔진 비교 — run-bench.sh D3의 질의 뒤 훅(D3_HOOK). 같은 수신 부하 아래에서 두 가지를 더 잰다.
#   1. 질의 목록 행렬(catalog/run-catalog.sh): 검색 종류 약 30가지 × 기간 × 결과량. 변형마다 첫 실행(w1)은 캐시를 비운 뒤
#      (cold, 통계에서 빠진다 — cold 값은 CSV의 cache=cold 줄), 이어서 반복 횟수만큼 warm.
#   2. 화면 불러오기(web poc-console real-server.timing): 화면·보기마다 위젯을 한꺼번에 보내 다 뜨는 시간. 화면마다 캐시를 비운
#      뒤 1회(cold) + 이어서 warm 회차.
#
# run-bench.sh가 환경 변수로 넘긴다: HOOK_SERVER HOOK_ENGINE HOOK_SPAN HOOK_OUT HOOK_LOADED HOOK_LOAD_EPS HOOK_CH_URL HOOK_CH_HDR.
# 이 스크립트가 따로 받는 것(D3_HOOK 명령줄의 환경 변수):
#   I4_CATALOG_REPEAT(3) I4_CATALOG_PERIODS(기간 목록, 비우면 전부) I4_CATALOG_ONLY(시나리오 목록, 비우면 전부) I4_SCREEN_ROUNDS(4)
#   I4_WEB_DIR(web 폴더의 WSL 경로 — 화면 측정은 Windows node가 돈다. 비우면 화면 측정을 건너뛴다) I4_NODE I4_PNPM
#   I4_DROP_CMD(페이지 캐시 비우기 명령 — WSL에서는 root가 필요해 wsl.exe -u root로 부른다)
# WSL 전용 도구다(Windows node로 화면 실행 코드를 돌린다). 어플라이언스에서는 질의 목록만 쓴다(I4_WEB_DIR 비움).
set -uo pipefail

: "${HOOK_SERVER:?}" "${HOOK_ENGINE:?}" "${HOOK_SPAN:?}" "${HOOK_OUT:?}"
PKG=$(cd "$(dirname "$0")" && pwd)
REPEAT=${I4_CATALOG_REPEAT:-3}
ROUNDS=${I4_SCREEN_ROUNDS:-4}
PERIODS=${I4_CATALOG_PERIODS:-}
DROP_CMD=${I4_DROP_CMD:-}
tag=${HOOK_ENGINE}-${HOOK_SPAN}d
log() { printf '%s i4-hook %s %s\n' "$(date -u +%H:%M:%S)" "$tag" "$*"; }

# 캐시 비우기: OS 페이지 캐시(두 엔진 모두 데이터 파일을 거기서 읽는다) + ClickHouse 자체 캐시(마크·압축 풀린 블록·질의 결과).
# Lucene의 질의 캐시(LRUQueryCache)는 프로세스 안이라 재시작 없이는 못 비운다 — 리포트에 한계로 적는다.
cold_prep() {
  [ -n "$DROP_CMD" ] && bash -c "$DROP_CMD" >/dev/null 2>&1
  if [ "$HOOK_ENGINE" = clickhouse ] && [ -n "${HOOK_CH_URL:-}" ] && [ -f "${HOOK_CH_HDR:-/nonexistent}" ]; then
    local q
    for q in "SYSTEM DROP MARK CACHE" "SYSTEM DROP UNCOMPRESSED CACHE" "SYSTEM DROP QUERY CACHE"; do
      curl -fsS --max-time 60 -H "@$HOOK_CH_HDR" --data-binary "$q" "$HOOK_CH_URL/" >/dev/null 2>&1 || true
    done
  fi
  return 0
}
export -f cold_prep
export DROP_CMD HOOK_ENGINE HOOK_CH_URL HOOK_CH_HDR

# 1. 질의 목록 행렬
log "질의 목록 시작 (반복 $REPEAT)"
cargs=(--server "$HOOK_SERVER" --engine "$HOOK_ENGINE" --env "wsl-${HOOK_SPAN}d" --repeat "$REPEAT" --warmup 1
  --out "$HOOK_OUT/${HOOK_SPAN}d.catalog.csv" --timeout 300 --cold-cmd cold_prep)
# 기간 끝·전체 구간 시작을 직접 준다. 자동(--anchor auto)은 "가장 최근 이벤트"를 전체 구간 정렬 검색으로 묻는데, ClickHouse는
# 3천만 건에서 그 질의가 질의당 메모리 상한(256 MiB)에 걸려 목록 전체가 시작조차 못 했다(I4 첫 30d). 수신 부하가 계속 들어오므로
# 끝은 매 회차 지금, 시작은 run-bench.sh가 채운 구간의 시작(지금 − 기간 + 1시간)이다.
cargs+=(--anchor now --data-from "$(date -u -d "@$(($(date -u +%s) - HOOK_SPAN * 86400 + 3600))" +%Y-%m-%dT%H:%M:%SZ)")
[ -n "${HOOK_LOAD_EPS:-}" ] && cargs+=(--eps "$HOOK_LOAD_EPS")
[ -n "${HOOK_LOADED:-}" ] && cargs+=(--loaded "$HOOK_LOADED")
[ -n "$PERIODS" ] && cargs+=(--periods "$PERIODS")
[ -n "${I4_CATALOG_ONLY:-}" ] && cargs+=(--only "$I4_CATALOG_ONLY")
bash "$PKG/catalog/run-catalog.sh" "${cargs[@]}" 2>"$HOOK_OUT/${HOOK_SPAN}d.catalog.log" || log "질의 목록 실패(${HOOK_SPAN}d.catalog.log)"
log "질의 목록 끝"

# 2. 화면 불러오기
if [ -n "${I4_WEB_DIR:-}" ]; then
  node=${I4_NODE:-/mnt/c/Apps/nodejs/node.exe}
  pnpm=${I4_PNPM:?I4_PNPM(pnpm.mjs의 Windows 경로)가 필요하다}
  boards=$(curl -fsS --max-time 30 "$HOOK_SERVER/api/v1/content/boards" | grep -o '"id":"[^"]*"' | cut -d'"' -f4)
  # Windows의 node는 WSL의 127.0.0.1에 닿지 않는다 — WSL 가상망 주소로 부른다(run-bench.sh SERVER_HOST=0.0.0.0이어야 한다).
  wsl_ip=$(hostname -I | awk '{print $1}')
  screen_server=${HOOK_SERVER/127.0.0.1/$wsl_ip}
  # WSLENV에 /u 꼴(WSL → Win32에서만)을 쓰면 이 환경에서 값이 넘어가지 않았다 — 꼴 없이 쓴다.
  win_tmp=/mnt/c/Users/Public/i4-timing-$tag.jsonl
  rm -f "$win_tmp"
  for b in $boards; do
    cold_prep
    log "화면 $b (cold 1 + warm $((ROUNDS - 1)))"
    (cd "$I4_WEB_DIR" && REAL_SERVER_TIMING_URL=$screen_server TIMING_OUT='C:/Users/Public/i4-timing-'$tag'.jsonl' \
      TIMING_ROUNDS=$ROUNDS TIMING_LABEL=$tag TIMING_BOARDS=$b \
      WSLENV=REAL_SERVER_TIMING_URL:TIMING_OUT:TIMING_ROUNDS:TIMING_LABEL:TIMING_BOARDS \
      "$node" "$pnpm" --filter poc-console exec vitest run real-server.timing >>"$HOOK_OUT/${HOOK_SPAN}d.screens.log" 2>&1) ||
      log "화면 $b 실패(${HOOK_SPAN}d.screens.log)"
  done
  [ -f "$win_tmp" ] && mv "$win_tmp" "$HOOK_OUT/${HOOK_SPAN}d.screens.jsonl"
  log "화면 끝"
fi
