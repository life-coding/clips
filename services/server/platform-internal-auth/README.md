# platform-internal-auth

프로세스 사이 내부 API(`/internal/...`)의 공유 토큰(작업 FX10). 계약은 `spec/openapi/common.yaml`의 `internalToken`과 §5다.

| 항목 | 규칙 |
|---|---|
| 헤더 | `X-Internal-Token` |
| 값 | 환경 변수 `PLATFORM_INTERNAL_TOKEN`. 32~256자 보이는 ASCII(`!`~`~`). 설치물은 `/etc/clips/secrets/<서비스>.env`(root 0600)를 systemd가 넘긴다 |
| 없을 때 | 개발 기본값 `dev-not-a-real-internal-api-token`을 쓰고 경고한다 |
| `PLATFORM_INTERNAL_TOKEN_REQUIRED=true` | 토큰이 없거나 개발 기본값이면 기동을 거절한다(설치물의 systemd 단위가 켠다) |
| 비교 | SHA-256 요약을 `MessageDigest.isEqual`로 — 길이·앞부분 일치가 시간으로 새지 않는다 |
| 쓰는 곳 | server 내부 포트(`bootstrap`), server → forwarder(`data-forwarding`)·ingest(`app-visibility-ops`) 클라이언트, realtime |

Go 프로세스(ingest·forwarder)는 같은 규칙을 각 모듈의 `internal/internaltoken`에 둔다.
