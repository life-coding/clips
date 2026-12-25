# 출시 절차 — 번들 서명 (작업 OP2 할 일 6)

> 쉬운 요약: 출시 번들은 **서명 키 없이 만들어지지 않고**, 장비는 서명이 맞지 않으면 깔지도 올리지도 않는다(OP-N7). 빌드·검사는 코드가 한다.
> **키를 만들고 지키고 나눠 주는 일은 사람이 한다** — 아래 "사람이 할 일".

## 1. 코드가 하는 일

| 어디 | 하는 일 |
|---|---|
| `build-bundle.sh --sign-key <키>` | `SHA256SUMS`(번들 안 모든 파일의 SHA-256)에 분리 서명 `SHA256SUMS.asc`(ASCII)를 호스트 gpg로 만들어 tar에 더한다. 비밀 키는 빌드 컨테이너에 들어가지 않는다 |
| 출시 빌드 판별 | `projectVersion`이 SNAPSHOT이 아니면 출시 빌드 — 서명 키가 없거나 키링에 없으면 **빌드를 멈춘다** |
| `clips-install`·`clips-upgrade` | `SHA256SUMS.asc`가 있으면 `--trusted-key <공개 키링>`으로 `gpgv` 검사, 없으면 개발 빌드(릴리스 `0.…`)만 `--allow-unsigned`로 받는다. 출시 판(릴리스가 `0.`으로 시작하지 않음)은 서명이 없으면 거절 |

## 2. 사람이 할 일 (결정 필요)

| # | 할 일 | 메모 |
|---|---|---|
| 1 | 출시 서명 키를 만든다(누가, 어느 PC에서) | 권장: ed25519 서명 전용 키, 인터넷에 붙지 않는 출시 PC 또는 HSM·스마트카드. 개인 PC·CI 비밀 값에 두지 않는다 |
| 2 | 비밀 키 보관·백업 | 오프라인 사본 2부(서로 다른 곳), 키 암호는 따로 보관. 잃으면 이미 나간 장비가 새 판을 받지 못한다(공개 키를 다시 나눠야 한다) |
| 3 | 공개 키를 장비에 넣는 길 | 첫 설치 매체(USB)·설치 안내서에 지문과 함께. 장비에서는 `--trusted-key <파일>`. 지문은 출시 공지에 적어 사람이 대조한다 |
| 4 | 출시 담당·이중 확인 | 서명은 출시 담당 한 명, 판·체크섬은 다른 한 명이 확인 |
| 5 | 키 교체·폐기 | 기한(예: 2년)·유출 시 폐기 절차, 새 공개 키 배포 방법(옛 키로 서명한 새 공개 키를 번들에 함께 넣는 방법 등)은 MVP 다음 |
| 6 | CI | CI는 서명하지 않는다(개발 빌드만 만든다). 출시 번들은 출시 PC에서 같은 커밋으로 다시 만든다 |

## 3. 출시 순서

```bash
git checkout <출시 태그>          # gradle.properties projectVersion = X.Y.Z (SNAPSHOT 아님)
deploy/packaging/build-bundle.sh --sign-key <출시 키 지문>
gpg --verify build/bundle/out/<번들>/SHA256SUMS.asc   # (tar를 풀어) 확인
```

`versions.env`의 `UPGRADE_FROM`을 이 판으로 올릴 수 있는 판 무늬로 고치고(예: `0.1.*`), `deploy/install/upgrade/config-changes.json`에
이 판이 더하거나 지운 설정 키를 적는다. ClickHouse DDL은 추가만 한다(operations.md §4.5) — `clips-upgrade`가 장비에서 다시 검사한다.
