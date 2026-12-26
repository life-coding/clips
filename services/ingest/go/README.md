# ingest-go

Go로 만든 수신 프로세스다(언어 스파이크 D). 구성은 [doc.go](doc.go), 설정 예는 [ingest.example.json](ingest.example.json)에 있다.

```bash
go run ./services/ingest/go/cmd/ingest-go -config services/ingest/go/ingest.example.json
# 설치물: -journal-config /etc/clips/journal.json — 공유 Journal 설정(data.journal.*)을 먼저 읽는다. 같은 키가 -config 파일에도 있으면 기동 거절(operations.md §4.4)
```

## Journal 저장 모드

기본은 **`performance`**(tmpfs에 쓰고 디스크로 넘김)다. `data.journal.root`(tmpfs)와 `data.journal.spill_root`(디스크)가
둘 다 필요하다. 격리 보관과 설정 스냅샷은 기본으로 `root` 옆 디렉터리에 놓이므로, 예시처럼
`data.ingest.quarantine.dir`·`data.ingest.config.dir`를 디스크에 따로 정한다. 모드 비교와 고르는 기준은
[docs/poc/journal-mode-compare.md](../../../docs/poc/journal-mode-compare.md) §6이다.

**모드를 바꿀 때는 설정만 바꿔 다시 띄운다.** 시작할 때 리스너를 열기 **전에** 옛 모드 자리의 head·소비자 위치·세그먼트를
새 자리로 옮긴다(`journal.MigrateMode`, C10). 옮기는 동안은 받지 않는다(포트가 아직 닫혀 있다).

| 전환 | 새 설정 |
|---|---|
| performance → durable | `mode=durable`, `root=<옛 spill_root>`, **`previous_root=<옛 tmpfs root>`** — durable 설정에는 옛 tmpfs 자리가 없어 알려 줘야 한다. `root`를 다른 곳에 두면 `previous_spill_root=<옛 spill_root>`도 적는다(옛 spill의 세그먼트도 옮긴다) |
| durable → performance | `mode=performance`, `root=<새 tmpfs>`, `spill_root=<옛 root>` (`previous_root`는 비워도 된다) |

옮기지 못하면(옛 자리에 다른 writer가 떠 있다, 디스크 오류 등) 새 자리에 만든 것만 치우고 **옛 모드 설정으로 옛 자리를
그대로 연다.** 경고 로그가 남고, 원인을 고친 뒤 다시 시작하면 다시 옮긴다. 예외: performance → durable에서 옛 spill 자리를 확인하지
못하면(새 `root`가 옛 `spill_root`가 아니고 `previous_spill_root`도 없거나 틀림) 옛 모드 설정을 만들 수 없어 **시작을 멈춘다**(오류에 맞출 키가 나온다). 결과는 로그(`모드 전환: ...`)로 남고, 걸린 시간은
`last_recovery_ms`에 들어간다.

## 내부 포트 (`data.ingest.metrics_addr`, 기본 `127.0.0.1:9101`)

| 경로 | 내용 |
|---|---|
| `GET /internal/metrics` | `ProcessMetrics`. `process: ingest`, **`instance: go`**를 늘 낸다(ingest-java와 함께 띄울 때 server가 가른다) |
| `GET·POST /internal/listeners`, `GET·DELETE /internal/listeners/{id}` | 리스너 관리(S4). clips-server가 `/api/v1/ops/listeners*`를 여기로 위임한다 |

계약은 `spec/openapi/ops-metrics.yaml`이다. 지표 포트 권고값은 ingest-go 9101, ingest-java 9102다.

### 리스너 관리 API는 루프백에서만 연다

`data.ingest.metrics_addr`가 **루프백 주소**(`127.0.0.1`, `::1`)일 때만 `/internal/listeners*`를 단다.
루프백이 아니면(`0.0.0.0` 등) 지표만 내고 관리 경로는 **404**다. 기동 로그에 경고가 남는다.

이유: 지표를 바깥에서 긁으려고 주소를 바꾼 설정에서 리스너·격리 원본 API까지 함께 노출되면 안 된다. 404를 받은
server는 "ingest가 관리 API를 열지 않았다"로 보고 `503`을 낸다.

**내부 토큰(FX10).** 루프백만으로는 같은 장비의 다른 계정·프로세스를 막지 못하므로 `/internal/listeners*`·`/internal/quarantine*`는
`X-Internal-Token`을 요구한다(없음·틀림 401, 본문을 읽기 전에 본다). 지표(`/internal/metrics`)는 조회만이라 토큰 없이 연다. ingest가
server 내부 포트(설정 스냅샷·적용 보고)를 부를 때도 같은 토큰을 보낸다. 토큰은 환경 변수 `PLATFORM_INTERNAL_TOKEN`으로만 받고, 없으면
개발 기본값으로 뜨며 경고한다. `PLATFORM_INTERNAL_TOKEN_REQUIRED=true`(설치물의 systemd 단위)면 없거나 개발 기본값일 때 기동을
거절한다. 규칙은 `internal/internaltoken`(server 쪽 같은 규칙: `services/server/platform-internal-auth`).

### 규칙

| 항목 | 동작 |
|---|---|
| 추가 | 소켓 바인드가 끝난 뒤 `201`(`status: listening`). 실패하면 아무것도 남기지 않는다 |
| id | `<protocol>-<port>`(예: `udp-5514`). 설정 파일 리스너가 그 id를 이미 쓰면 `409`다(다른 id를 지어내지 않는다) |
| 중지 | 멱등(`204`). 소켓을 닫고, 이미 읽은 줄을 파이프라인에 넘긴 뒤 답한다. 설정 파일 리스너도 닫을 수 있다 |
| 지속성 | 없다. 다시 띄우면 설정 파일의 리스너만 돌아온다 |
| 동시성 | 추가·중지·종료를 잠금 하나로 줄 세운다. 목록 조회는 기다리지 않는다 |
| 검사 순서 | 본문 모양(400) → 종료 중(503) → 값(422) → 중복(409) → 리스너 수 상한(422) → 바인드(OS 오류: 409·422, 분류 못 한 소켓 오류 500). ingest-java(E2)와 같다 |
| 상한 | 리스너 수 `data.ingest.listeners.max`(기본 32, 설정 파일 + API 합산, 꺼진 리스너는 세지 않는다). 본문 64 KiB |

| 경우 | 응답 |
|---|---|
| 본문이 `ListenerSpec`과 다르다(JSON 아님, 모르는 칸, 필수 칸 없음, 타입·범위·길이·패턴 위반, `device_type: null`, `format_version` 32자 초과, `enabled: false`, `Content-Type`이 JSON이 아님) | `400 common.bad-request` |
| 이 프로세스에 같은 `protocol`·`port`가 있다, id `<protocol>-<port>`가 설정 파일 리스너의 id와 겹친다, 또는 OS가 "주소 사용 중"을 돌려준다 | `409 data.ops.listener-port-in-use` |
| 본문이 64 KiB를 넘는다(`Content-Length`면 읽기 전, chunked면 상한 + 1바이트에서) | `413 common.payload-too-large` |
| `tls`, `tls_profile`(v0에 프로파일 없음), 포트 1024 미만, IP 리터럴이 아닌 `bind`, 이 호스트에 없는 주소·권한 오류, `device_type` 칸 없음·사전에 없음, 파서를 하나로 못 고름, `recv_buffer_bytes` > 1 GiB, 리스너 수 상한 | `422 data.ingest.listener-rejected` |

| 프로세스가 종료 중이다 | `503 common.service-unavailable` |
| 권한·주소로 분류하지 못한 소켓 오류 | `500 common.internal-error` |

특권 포트(1024 미만)는 **API로만** 막는다. 설정 파일은 운영자가 쓰는 것이라 syslog 514처럼 권한을 준
배포를 막지 않는다.
