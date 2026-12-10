# ingest — clips-ingest

수신(UDP/TCP/TLS·OCSF) → 파싱·정규화 → Journal 기록 → 저장 (docs/architecture.md §4.1).

단계 1에서는 언어 비교 스파이크로 `go/`와 `java/`를 같은 범위로 구현한다. 결정 후 하나만 남긴다.

## 운영: UDP 수신 버퍼 — 리눅스 `net.core.rmem_max`를 올린다 (B9)

UDP는 수신 버퍼가 차면 커널이 **조용히** 버린다(TCP처럼 보낸 쪽을 늦추지 않는다). ingest(Go·Java 모두)는 리스너마다 수신 버퍼를
청한다 — 설정 `data.ingest.udp.recv_buffer_bytes`(기본 8 MiB), 리스너 칸 `recv_buffer_bytes`(0이면 설정 값). 그런데 **리눅스는 청한 값을
`net.core.rmem_max`로 깎는다**(기본 약 208 KiB). 그래서 설치만 하고 이 값을 올리지 않으면 8 MiB를 청해도 208 KiB로 돌아, 장비가 몰아서
보낼 때(재접속 직후 밀린 로그, 공격 중 폭증) 로그를 잃는다. Windows·macOS에는 이 상한이 없다 — 개발 PC에서는 안 보이고 리눅스 장비·CI에서만
보인다(B9: loggen → ingest-java 왕복 시험이 GitHub 러너에서만 "append: 시간 초과"로 실패했다).

**설치할 때 한 번** (리눅스, root):

```bash
# 가장 큰 recv_buffer_bytes 이상. 기본 8 MiB에 리스너별로 키울 여유를 두어 32 MiB.
cat >/etc/sysctl.d/90-ingest-udp.conf <<'CONF'
net.core.rmem_max = 33554432
net.core.rmem_default = 8388608
CONF
sysctl --system
```

- 값을 바꾼 뒤에는 **ingest를 다시 띄운다** — 버퍼 크기는 소켓을 열 때 정해진다.
- 컨테이너로 돌리면 `net.core.*`는 호스트 값이다(네트워크 네임스페이스에 따라 `--sysctl`로 줄 수도 있다). 호스트에서 올린다.
- 리스너 칸 `recv_buffer_bytes`를 `rmem_max`보다 크게 주면 깎인다(오류가 나지 않는다). 상한 검사(1 GiB)는 ingest의 것이지 커널의 것이 아니다.

**맞게 됐는지 보기:**

| 무엇 | 명령 | 읽는 법 |
|---|---|---|
| 지금 상한 | `sysctl net.core.rmem_max` | 33554432(32 MiB)면 됐다. 212992면 올리지 않은 것 |
| 소켓이 실제로 받은 버퍼 | `ss -uamn 'sport = :514'` 의 `skmem:(… rb<숫자> …)` | rb가 청한 값의 두 배 가까이면(커널이 관리 몫을 더한다) 됐다. 수백 KB면 깎였다 |
| 버퍼가 넘쳐 버린 수 | `grep -w Udp: /proc/net/snmp` 의 `RcvbufErrors`(또는 `netstat -su`의 "receive buffer errors") | 늘고 있으면 잃고 있다 — 버퍼를 키우거나 저장 쪽이 밀리는지 본다 |

CI의 통합 테스트 잡도 같은 이유로 이 값을 올린다(`.github/workflows/ci.yml` "UDP 수신 버퍼 상한 올리기").
