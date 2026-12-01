# ingest — clips-ingest

수신(UDP/TCP/TLS·OCSF) → 파싱·정규화 → Journal 기록 → 저장 (docs/architecture.md §4.1).

단계 1에서는 언어 비교 스파이크로 `go/`와 `java/`를 같은 범위로 구현한다. 결정 후 하나만 남긴다.
