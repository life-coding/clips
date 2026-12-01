# journal-cli

Journal 스트림을 운영자가 들여다보고 손보는 도구다. 작업: [C1](../../docs/plan/tasks/C1.md) §3.
형식은 [`spec/journal`](../../spec/journal)을 따른다.

## 명령

```bash
journal-cli <명령> -root <primary> -spill <spill> [-stream received]
```

| 명령 | 내용 |
|---|---|
| `ls` | 세그먼트 목록, 크기, 시간 범위, 위치(primary/spill) |
| `dump` | 레코드 출력. `-from-offset`/`-to-offset`, `-from-time`/`-to-time`, `-fields`, `-limit`, `-raw` |
| `verify` | 블록·레코드 CRC 검사와 꼬리 손상 보고. 손상이 있으면 **종료 코드 1** |
| `offset` | 소비자 offset 조회와 조정 (`-to-earliest`, `-to-latest`, `-to-time`, `-to-offset`) |
| `stat` | 유입량과 소비자 지연(lag). `data.journal.*` 지표 이름으로 보여준다 |

종료 코드: `0` 정상, `1` 실행 오류(손상 포함), `2` 사용법 오류.

### 예

```bash
# 세그먼트가 지금 어디 있는지 본다
journal-cli ls -root /dev/shm/clips/journal -spill /var/lib/clips/journal

# 특정 시간 구간의 레코드를 필드 몇 개만 본다
journal-cli dump -root ... -spill ... \
  -from-time 2025-12-01T03:00:00Z -to-time 2025-12-01T03:05:00Z \
  -fields 10,20,30 -limit 50

# 강제 삭제로 추월당한 소비자를 되돌린다
journal-cli offset -root ... -spill ... -consumer archive --to-earliest
```

## 설계

### writer를 열지 않는다

offset 조정만 쓰기이고 나머지는 전부 읽기 전용이다. **스트림 디렉터리 하나에 writer는
하나뿐인데**(streams.md §1) 운영 중인 ingest가 그 하나다. 여기서 writer를 열면 offset이
겹치고 세그먼트가 깨진다. 그래서 복구·보관을 유발하는 명령을 두지 않았다.

`dump`는 자기 소비자 이름(`journal-cli-dump`)을 쓰고 커밋하지 않는다. 실제 소비자의
offset 파일을 건드리면 **운영 중인 소비자의 위치를 옮기게 된다.**

### dump는 출력을 신뢰하지 않는다

출력하는 값은 **장비에서 받은 로그**이고 공격자가 내용을 고를 수 있다.

| 위험 | 막는 방법 |
|---|---|
| 로그 위조 | 줄바꿈을 `\n`으로 이스케이프한다. 한 레코드가 여러 줄처럼 보여 가짜 레코드를 끼워 넣는 것을 막는다 |
| 터미널 조작 | ANSI 이스케이프(ESC `0x1b`)와 제어문자를 `\xHH`로 바꾼다 |
| 터미널 깨짐 | 잘못된 UTF-8 바이트도 `\xHH`로 바꾼다. 출력 가능한 한글은 그대로 둔다 |
| 출력 폭주 | 한 값의 출력 길이에 상한을 둔다(`-max-text`, 기본 512자). `raw`는 1MiB까지 올 수 있다 |
| 개인정보 | `raw`는 **`-raw`를 줘야** 나온다. 사용자 ID·메일·URL·파일명이 들어 있다 (코딩 규칙 §3.5) |

`TestDumpEscapesHostileRaw`가 가짜 레코드 줄을 끼워 넣으려는 입력으로 이것을 검증한다.

### head까지만 읽는다

`dump`는 들여다보는 도구이지 따라가는 도구가 아니다. 새 레코드를 기다리지 않고 `head`까지만
읽으며, 그 판정을 **lag으로** 한다. "끝난 context"로 흉내 내면 안 된다 — `Next`는 레코드를
꺼내기 전에 context를 먼저 보기 때문에 한 건도 읽지 못한다.

## 명령

```bash
go build ./tools/journal-cli/...
go test -race ./tools/journal-cli/...
go vet ./tools/journal-cli/...
```
