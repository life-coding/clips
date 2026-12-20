# 실제 스택 끝에서 끝까지 (B7)

compose의 ClickHouse·PostgreSQL 위에 server(bootstrap)·ingest-go를 띄우고 loggen으로 장비 4대를 흉내 내어, 실제 server를 보는
PoC 콘솔을 :5182에 낸다. 절차·결과는 [docs/plan/tasks/B7.md](../../../docs/plan/tasks/B7.md).

| 파일 | 뜻 |
|---|---|
| `start.ps1` | server(:8080, 내부 :8081) → ingest-go(syslog udp 5514·tcp 5515, 지표 :9101). 비밀번호는 `deploy/compose/.env`에서 읽어 환경 변수로만 넘긴다 |
| `live.ps1` | 장비 4대의 실시간 로그·카운터(낮은 속도, 8시간) |
| `console.ps1` · `serve-console.mjs` | 콘솔 빌드물을 :5182에서 내고 `/api`를 :8080으로 넘긴다(SSE 그대로) |
| `stop.ps1` | 모두 끈다(pid 파일) |
| `server.properties.example` · `ingest.json.example` · `seed.json` | 실행 폴더에 둘 설정. 씨앗 장비 칸은 계약대로 `id`·`source_ips`(옛 `device_id`·`addr`도 받는다, B8) |

실행 폴더는 환경 변수 `CLIPS_E2E_ROOT`(기본 `%USERPROFILE%\clips-e2e`), compose 비밀 파일은 `CLIPS_COMPOSE_ENV`(기본 저장소의 `deploy/compose/.env`)로 바꾼다.
