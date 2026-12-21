| [query-catalog.md](query-catalog.md) | 검색·통계 질의 목록(화면 시나리오 × 기간·결과량·페이지 크기)과 사람이 직접 돌리는 실행 안내(`run-catalog.sh`, curl, 기록 양식) |
# PoC 측정 결과 (I1)

D1(ingest 언어)·D3(저장소) 판정의 근거 숫자를 모은다. 판정 자체는 ADR에서 사람이 한다.

| 문서 | 내용 |
|---|---|
| [appliance-guide.md](appliance-guide.md) | 측정 패키지 실행 안내(VM·어플라이언스 공통): 준비물, 디스크 여유 계산, 소요 시간, 운영 영향 |
| [wsl-2026-12-03.md](wsl-2026-12-03.md) | WSL 1차 측정 리포트(하루치 100만 건, 경향용, 커밋 `ba54bba`) + lead 관찰 |
| [wsl-2026-12-03-remeasure.md](wsl-2026-12-03-remeasure.md) | WSL 재측정 리포트: 1차 확인 필요 3건(#98·#99·#100) 수정 후 D3 다시 잼, D1 `REPEAT=2`(변동폭), 1차 대비 바뀐 것 |
| [journal-mode-compare.md](journal-mode-compare.md) | Journal 저장 모드 비교(C8): 성능(tmpfs) vs 안정(디스크) e2e·수신만, 유실 시험, 전원 장애 계산, 모드 전환 절차, 기본값 추천. WSL 경향용 — 비율로 읽는다 |
| [macos-2026-12-11.md](macos-2026-12-11.md) | 현재 개발 환경(macOS/Apple M5, Docker Linux VM) ClickHouse vs Lucene 재측정: 수신·저장·검색·통계·재시작, 100만·300만 건. 경향용 — 판정용이 아니다 |
| `appliance-<날짜>.md` | 어플라이언스(RAID 5) 판정용 측정 리포트 (사람이 돌린 결과 폴더로 추가) |

리포트는 결과 폴더에서 `bench report -results <r1> -results <r2> -out <파일.md>`로 만든다
(`run-bench.sh`가 끝에 자동으로 만든다). 서로 다른 환경의 숫자를 한 표에 섞지 않는다.
