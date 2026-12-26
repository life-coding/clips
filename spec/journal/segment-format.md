# Journal 세그먼트 형식 v0

> 상태: v0 · **5판** (작업 F4 → C7 `generation` → S23 `written` → C9 소비자 위치 사본·지속 위치를 잃은 스트림 → FX1 복구·읽기의 손상 판정). 변경 기록은 §10. 구현은 C 흐름(`journal/go`, `journal/java`).
> 기준 문서: docs/architecture.md §4.3, ADR-0009 §4
> 이 형식을 바꿔야 하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다 (docs/plan.md §6.2).

Journal은 ingest와 소비자(store, archive, realtime, forward-\*)를 잇는 로컬 버스다.
이 문서는 **디스크에 있는 바이트**를 정의한다. Go writer가 쓴 파일을 Java reader가
읽어야 하므로 모든 값의 크기·순서·부호를 여기서 고정한다.

레코드 내용은 [record.proto](record.proto), 스트림과 소비자는 [streams.md](streams.md)를 본다.

---

## 1. 공통 규칙

| 항목 | 규칙 |
|---|---|
| 바이트 순서 | **리틀 엔디언(LE)** 고정. x86-64와 arm64 모두 네이티브다 |
| 정수 | `u8`, `u16`, `u32`, `u64`는 부호 없음. `i64`는 2의 보수 부호 있음 |
| 시간 | epoch 기준 **마이크로초(UTC)**, `i64`. 레코드 헤더와 같은 단위다 |
| 문자열 | 파일 헤더에는 문자열을 두지 않는다(magic은 ASCII 바이트 배열) |
| 체크섬 | **CRC-32C**(Castagnoli, poly `0x1EDC6F41` reflected, init `0xFFFFFFFF`, xorout `0xFFFFFFFF`) |
| 정렬 | 블록은 파일 안에서 8바이트 경계에서 시작한다 |
| 예약 필드 | 쓸 때 0으로 채운다. 읽을 때 값을 검사하지 않는다(추가 호환) |

**CRC-32C 검증 벡터** (양쪽 언어 구현이 같은지 먼저 확인한다)

| 입력 (ASCII) | 기대값 |
|---|---|
| `""` | `0x00000000` |
| `"123456789"` | `0xE3069283` |
| `"a"` | `0xC1D04330` |

- Go: `hash/crc32`의 `crc32.MakeTable(crc32.Castagnoli)`
- Java: `java.util.zip.CRC32C` (Java 9+)

---

## 2. 디렉터리 구조

```
<root>/<stream>/
  segments/
    00000000000000000000.seg      ← 세그먼트 데이터 (기본 256MiB 사전 할당)
    00000000000000000000.idx      ← 블록 색인 (파생 파일, 재생성 가능)
    00000000000000131072.seg
    00000000000000131072.idx
  head                            ← writer가 공개하는 기록 완료(지속된) 위치
  written                         ← writer가 공개하는 쓰인 위치. fsync 전이다 (§8.2, S23)
  generation                      ← 스트림의 세대 ID. 스트림을 만들 때 한 번 쓴다 (§8.1)
  consumers/
    store.offset
    archive.offset
    realtime.offset
    forward-syslog-a.offset
```

performance 모드의 `<spill>/<stream>/`에는 `segments/`, `generation`과 함께 **소비자 위치 사본** `consumers/`(§9.1, C9)가 있다.

- `<stream>`은 `received` 또는 `event` (streams.md).
- 파일 이름은 **그 세그먼트의 `base_offset`을 10진수 20자리로 0 채움**한 값이다.
  `.seg`와 `.idx`는 같은 이름을 쓴다.
- 디렉터리 하나에 writer는 **하나만** 있다.

### 2.1 performance 모드의 두 위치

`performance` 모드(기본)는 tmpfs에 쓰고 밀리면 디스크로 넘긴다(spill, §4.3 상한 70%·하한 50%).
형식은 두 위치에서 완전히 같다.

```
<primary>/<stream>/segments/...     ← tmpfs (/dev/shm/...)
<spill>/<stream>/segments/...       ← 디스크
```

| 항목 | 규칙 |
|---|---|
| 세그먼트 찾기 | reader는 `base_offset`으로 `<primary>` → `<spill>` 순서로 찾는다. 소비자는 위치를 신경 쓰지 않는다 |
| 이동 절차 | `<spill>`에 임시 이름으로 **복사** → `fdatasync` → 최종 이름으로 **rename** → `<primary>`의 원본 삭제. 어느 시점에도 최소 한 곳에 온전한 파일이 있다 |
| 이동 대상 | **sealed 세그먼트만** 옮긴다. 쓰고 있는 세그먼트는 옮기지 않는다 |
| 열어 둔 파일 | reader는 읽던 세그먼트가 사라지면(`ENOENT`) 같은 `base_offset`을 다른 위치에서 다시 찾는다 |
| `head`, `written` | 항상 `<primary>`에만 둔다 |
| `consumers/` | `<primary>`가 원본이다. reader·writer는 평소 `<primary>`만 읽는다. 다만 커밋 때 `<spill>`에도 **사본**을 남긴다(§9.1) — tmpfs가 비어도 소비자가 마지막 위치부터 이어 읽게 한다 |
| `<primary>`를 잃었을 때 | 재부팅 등으로 tmpfs가 비면 `head`·`written`·`consumers/`가 함께 사라진다. writer는 이것을 알아채고 **새 세대**로 열고 소비자 사본을 되살린다(§9.2) |
| `generation` | **`<primary>`와 `<spill>` 둘 다**에 같은 내용으로 둔다(§8.1). tmpfs인 `<primary>`가 재부팅으로 비어도 디스크의 세그먼트와 세대가 함께 남게 한다 |

---

## 3. offset

| 용어 | 정의 |
|---|---|
| **record offset** | 스트림 안에서 레코드에 붙는 0부터 시작하는 단조 증가 번호(`u64`). 스트림 전역이다 |
| `base_offset` | 세그먼트의 첫 레코드 offset. 세그먼트 파일 이름 |
| `next_offset` | 다음에 쓸(또는 읽을) 레코드 offset. "여기까지 끝났다"는 **배타적** 경계다 |

- offset은 바이트 위치가 아니다. 바이트 위치는 `.idx`와 블록 헤더로 찾는다.
- offset은 **재사용하지 않는다.** 세그먼트를 삭제해도 번호는 앞으로만 간다.
  이 약속은 **지속된**(`head`까지의) 레코드에 대한 것이다. 전원·OS 장애로 지속되지 않은 꼬리를 잃으면 writer는
  복구된 `next_offset`부터 다시 쓰므로, 사라진 레코드의 offset은 새 레코드에 붙는다(§6 7번). `head` 뒤를 읽는
  소비자의 다룸은 §8.2·streams.md §2.1(S23)
- 레코드 하나가 두 블록에 걸쳐 나뉘는 일은 없다.

---

## 4. 세그먼트 파일 (`.seg`)

```
+-------------------------------------------+ 0
| 세그먼트 헤더 (64 B, 고정)                  |
+-------------------------------------------+ 64
| 블록 0  (헤더 56 B + payload + 패딩)        |
| 블록 1                                     |
|  ...                                      |
+-------------------------------------------+ data_end
| 세그먼트 꼬리 (56 B) — seal 할 때만 기록     |
+-------------------------------------------+
| (사전 할당된 0 영역)                        |
+-------------------------------------------+ file_size_target
```

파일은 생성 시 `file_size_target`(기본 256MiB)만큼 **사전 할당**한다(`fallocate`,
없으면 `ftruncate` + 0 채움). 따라서 "파일 끝"으로 데이터 끝을 알 수 없고,
데이터 끝은 `head`(쓰는 중)와 세그먼트 꼬리(sealed)로 판단한다.

### 4.1 세그먼트 헤더 (64 B)

| off | 크기 | 타입 | 이름 | 값·의미 |
|---|---|---|---|---|
| 0 | 8 | `u8[8]` | `magic` | ASCII `JRNLSEG1` |
| 8 | 2 | `u16` | `format_version` | `1` |
| 10 | 2 | `u16` | `header_len` | `64` |
| 12 | 4 | `u32` | `block_bytes_target` | writer가 쓴 목표 블록 크기(바이트) |
| 16 | 8 | `u64` | `base_offset` | 첫 레코드 offset |
| 24 | 8 | `i64` | `created_time_us` | 세그먼트 생성 시각 |
| 32 | 1 | `u8` | `compression_default` | `0` none, `1` LZ4, `2` zstd (§4.4) |
| 33 | 1 | `u8` | `segment_flags` | 비트 0 `SEALED`. 다른 비트 예약 |
| 34 | 2 | `u16` | – | 예약(0) |
| 36 | 4 | `u32` | `write_align_bytes` | 블록 시작 위치 정렬 단위. 8의 배수. 기본 8 |
| 40 | 8 | `u64` | `file_size_target` | 사전 할당 크기 |
| 48 | 12 | `u8[12]` | – | 예약(0) |
| 60 | 4 | `u32` | `header_crc32c` | off 0~59에 대한 CRC |

- `format_version`이 모르는 값이면 **읽기를 거부**한다(조용히 추측하지 않는다).
- `segment_flags`의 `SEALED` 비트는 꼬리를 쓴 뒤 마지막에 갱신한다. 이 비트가
  0이어도 꼬리가 있을 수 있다(갱신 전에 죽은 경우). 판단 기준은 **꼬리 magic**이다.
- `write_align_bytes`는 RAID stripe에 맞추기 위한 설정이다(현재 어플라이언스는
  SATA HDD RAID 5, docs/architecture.md §4.3 디스크 고려사항). 값이 8보다 크면
  블록 사이에 0 패딩이 더 들어간다.

### 4.2 블록

블록은 `블록 헤더(56B)` + `payload(compressed_len B)` + `0 패딩`이다.
다음 블록은 `align(블록 시작 + 56 + compressed_len, write_align_bytes)`에서 시작한다.

| off | 크기 | 타입 | 이름 | 값·의미 |
|---|---|---|---|---|
| 0 | 4 | `u8[4]` | `magic` | ASCII `BLK1` |
| 4 | 1 | `u8` | `compression` | `0` none, `1` LZ4, `2` zstd |
| 5 | 1 | `u8` | `block_flags` | 예약(0) |
| 6 | 2 | `u16` | – | 예약(0) |
| 8 | 4 | `u32` | `compressed_len` | payload 바이트 수(패딩 제외) |
| 12 | 4 | `u32` | `uncompressed_len` | 압축 해제 후 바이트 수 |
| 16 | 4 | `u32` | `record_count` | 이 블록의 레코드 수. 1 이상 |
| 20 | 4 | `u32` | – | 예약(0) |
| 24 | 8 | `u64` | `first_offset` | 첫 레코드 offset |
| 32 | 8 | `i64` | `min_event_time_us` | 블록 안 `event_time_us`의 최솟값 |
| 40 | 8 | `i64` | `max_event_time_us` | 블록 안 `event_time_us`의 최댓값 |
| 48 | 4 | `u32` | `payload_crc32c` | **압축된 payload** 바이트에 대한 CRC |
| 52 | 4 | `u32` | `header_crc32c` | off 0~51에 대한 CRC |

- `compression = 0`이면 `compressed_len == uncompressed_len`이다.
- 블록의 레코드 offset은 `first_offset` ~ `first_offset + record_count - 1`이다.
- `min/max_event_time_us`는 시간 기준 탐색(`.idx`)에 쓴다. 레코드가 시간순으로
  정렬되어 있다고 **가정하지 않는다**(장비 시계 오차와 늦게 도착한 로그).

### 4.3 payload (압축 해제 후): 레코드 프레이밍

```
레코드 := u32 record_len | u32 record_crc32c | u8[record_len] protobuf
```

| 항목 | 규칙 |
|---|---|
| `record_len` | `JournalRecord`를 직렬화한 바이트 수. 1 이상, `max_record_bytes` 이하 |
| `record_crc32c` | protobuf 바이트(`record_len` 바이트)에 대한 CRC |
| protobuf | `data.journal.v1alpha1.JournalRecord` (record.proto) |
| 개수 | 블록 헤더의 `record_count`와 정확히 같아야 한다 |
| 패딩 | payload 안에는 패딩이 없다. 마지막 레코드가 payload의 끝이다 |

- `record_len`이 `max_record_bytes`(§7)를 넘으면 형식 위반으로 보고 블록을 손상으로
  처리한다. (악의적·손상된 길이로 큰 메모리를 잡지 않기 위한 상한이다.)
- 레코드 하나가 목표 블록 크기보다 크면 **그 레코드만 담은 블록**을 만든다.
  레코드를 쪼개지 않는다.

### 4.4 압축

| 값 | 알고리즘 | 바이트 형식 | Go | Java |
|---|---|---|---|---|
| 0 | 없음 | – | – | – |
| 1 | LZ4 | **raw block 형식**(프레임 헤더 없음). 길이는 블록 헤더가 가진다 | `pierrec/lz4` `CompressBlock` / `UncompressBlock` | `lz4-java` `LZ4Compressor.compress` / `LZ4FastDecompressor.decompress` |
| 2 | zstd | **frame 형식**(표준 zstd 프레임). 권고 레벨 1 | `klauspost/compress/zstd` | `zstd-jni` |

- 압축 단위는 블록이다(docs/architecture.md §4.3: 64KiB~1MiB, 예상 압축률 4~6배).
- LZ4는 프레임이 아니라 **raw block**이다. 프레임 magic(`0x184D2204`)이 보이면 형식 위반이다.
- 압축 해제 결과 길이가 `uncompressed_len`과 다르면 손상으로 처리한다.
- 세그먼트 하나 안에서 블록마다 `compression`이 다를 수 있다(reader는 블록 헤더를 따른다).

### 4.5 세그먼트 꼬리 (56 B)

세그먼트를 닫을 때(seal) 마지막 블록 뒤(`data_end`)에 기록한다.

| off | 크기 | 타입 | 이름 | 값·의미 |
|---|---|---|---|---|
| 0 | 4 | `u8[4]` | `magic` | ASCII `SGE1` |
| 4 | 4 | `u32` | `block_count` | 블록 수 |
| 8 | 8 | `u64` | `next_offset` | 마지막 레코드 offset + 1 |
| 16 | 8 | `i64` | `min_event_time_us` | 세그먼트 전체 최솟값 |
| 24 | 8 | `i64` | `max_event_time_us` | 세그먼트 전체 최댓값 |
| 32 | 8 | `u64` | `data_end` | 이 꼬리가 시작하는 파일 위치(= 블록 영역의 끝) |
| 40 | 8 | `i64` | `sealed_time_us` | seal 한 시각 |
| 48 | 4 | `u32` | – | 예약(0) |
| 52 | 4 | `u32` | `footer_crc32c` | off 0~51에 대한 CRC |

**다음 4바이트로 상태를 판단한다.** 블록 영역을 따라가다 만난 위치에서

| 보이는 값 | 뜻 |
|---|---|
| `BLK1` | 블록이 더 있다 |
| `SGE1` | sealed. 여기가 끝이다 |
| `00 00 00 00` | 아직 쓰지 않은 영역(사전 할당된 0). 쓰는 중인 세그먼트의 끝 |
| 그 밖 | 손상. §6 복구 규칙 적용 |

seal 하는 순서: 마지막 블록 `fdatasync` → 꼬리 기록 → `fdatasync` → 헤더의
`SEALED` 비트 갱신 → `fdatasync`.

---

## 5. 색인 파일 (`.idx`)

블록 하나당 항목 하나. **append-only**이고, `.seg`를 스캔하면 언제든 다시 만들 수
있는 **파생 파일**이다. 손상되거나 없으면 재생성한다(오류로 처리하지 않는다).

헤더 (32 B)

| off | 크기 | 타입 | 이름 | 값 |
|---|---|---|---|---|
| 0 | 8 | `u8[8]` | `magic` | ASCII `JRNLIDX1` |
| 8 | 2 | `u16` | `format_version` | `1` |
| 10 | 2 | `u16` | `entry_len` | `40` |
| 12 | 4 | `u32` | – | 예약(0) |
| 16 | 8 | `u64` | `base_offset` | 짝이 되는 `.seg`의 `base_offset` |
| 24 | 4 | `u32` | – | 예약(0) |
| 28 | 4 | `u32` | `header_crc32c` | off 0~27에 대한 CRC |

항목 (40 B, 블록 순서대로)

| off | 크기 | 타입 | 이름 | 값 |
|---|---|---|---|---|
| 0 | 8 | `u64` | `first_offset` | 블록의 첫 레코드 offset |
| 8 | 8 | `u64` | `file_pos` | 블록 헤더가 시작하는 `.seg` 안의 위치 |
| 16 | 8 | `i64` | `min_event_time_us` | 블록 최솟값 |
| 24 | 8 | `i64` | `max_event_time_us` | 블록 최댓값 |
| 32 | 4 | `u32` | `record_count` | 블록 레코드 수 |
| 36 | 4 | `u32` | `compressed_len` | 블록 payload 크기 |

### 5.1 탐색

| 요구 | 방법 |
|---|---|
| offset으로 찾기 | 세그먼트 파일 이름으로 세그먼트를 고르고, `first_offset`에 대해 이진 탐색해 블록을 고른 뒤 블록 안을 순차 탐색 |
| 시간으로 찾기(재처리) | `max_event_time_us >= t`인 **첫** 항목부터 읽는다. `min/max`가 겹칠 수 있으므로 그 뒤 블록을 모두 보되, 읽은 레코드의 `event_time_us`로 최종 판정한다 |

- `.idx` 항목은 블록이 **지속된 뒤**(fsync 후) 추가한다. `.idx`가 `.seg`보다
  앞서가면 안 된다. 뒤처지는 것은 허용한다(재생성으로 메운다).

---

## 6. 복구 규칙

시작할 때, 그리고 손상을 만났을 때 적용한다.
목표: **마지막으로 온전히 기록된 지점까지 복구하고 잘린 꼬리를 버린다.**

1. 세그먼트 파일 목록을 이름(`base_offset`) 순으로 정렬한다.
2. 마지막 세그먼트를 제외한 세그먼트는 꼬리(`SGE1`)와 `footer_crc32c`만 확인한다.
   꼬리가 없으면 그 세그먼트도 3번 절차로 전체 스캔한다.
3. 마지막 세그먼트는 헤더(`header_crc32c`)와 헤더의 `base_offset`이 파일 이름과 같은지 확인한 뒤 블록을 앞에서부터
   따라간다. `base_offset`이 파일 이름과 다르면 이어 쓸 offset을 정할 수 없으므로 **열기를 거부**한다(헤더 해석 실패와 같다).
   각 블록에서
   - `magic != BLK1` → 블록 영역이 끝났다고 본다(4번).
   - `header_crc32c` 불일치 → 손상(4번).
   - `first_offset`이 지금까지의 `next_offset`(첫 블록이면 `base_offset`)과 다름 → 손상(4번). 왜: 꼬리를 잘라 이어 쓴 뒤
     다시 죽으면 잘라낸 뒤의 옛 블록이 온전한 채로 다시 보일 수 있다. 그 블록을 받아들이면 offset이 겹치거나 빈다.
   - `compressed_len`이 파일 범위를 넘음 → 잘림(4번).
   - `payload_crc32c` 불일치 → 손상(4번).
   - 통과하면 `valid_end = align(블록 시작 + 56 + compressed_len)`,
     `next_offset = first_offset + record_count`로 갱신하고 다음 블록으로 간다.
4. 마지막으로 통과한 블록 뒤(`valid_end`)를 **논리적 끝**으로 정한다.
   - writer: `valid_end`부터 이어 쓴다. 파일은 사전 할당 상태이므로 **줄이지 않는다.**
     이어 쓰기 전에 `valid_end`부터 `write_align_bytes`로 정렬된 다음
     블록 자리까지의 바이트를 0으로 덮어쓴다(쓰레기 바이트가 `BLK1`처럼 보이는 것을 막는다).
   - reader: `valid_end` 뒤는 없는 것으로 본다.
5. 손상된 블록이 **중간**에 있으면(뒤에 온전한 블록이 더 있어도) 손상 지점에서 끊는다.
   그 뒤의 데이터는 버린다. 끊어 버린 레코드 수와 offset 범위를 경고로 남긴다.
   - **reader는 이 번호와 다르게 한다.** 읽는 중에 블록 손상을 만나면(`head`·꼬리가 덮는 구간. §8.2의 쓰인 구간은 제외)
     멈추지 않고 **그 블록만 건너뛰어** 뒤의 온전한 블록을 계속 읽는다. 건너뛸 자리는 이 순서로 정한다.
     1. 블록 헤더가 온전하면(`header_crc32c` 통과, 길이 필드가 상한 안) 그 블록의 끝.
     2. 아니면 `.idx`(다시 읽는다)에서 손상 위치 **뒤**의 첫 항목.
     3. 둘 다 없으면 닫힌 세그먼트는 꼬리의 `next_offset`, 쓰는 중인 세그먼트는 다음 세그먼트가 생겼을 때 그 `base_offset`.
        그 전까지는 같은 자리를 다음 polling에서 다시 본다(writer가 commit하면 `.idx`에 뒤 항목이 생기고, writer가 다시 열어
        복구했으면 그 자리에 새 블록이 있다).
     건너뛴 레코드 수(옮긴 자리의 첫 offset − 다음에 읽을 offset)를 건너뛴 레코드 수 지표에 더하고 경고한 뒤, 다음에 읽을
     offset을 옮긴다. 왜 writer와 다른가: 쓰는 중인 세그먼트에서 세그먼트 끝까지 기다리면 로그가 적은 현장에서는 256MiB가 찰
     때까지(수십 eps면 하루 가까이) 저장이 멈추고, 그 사이 온전히 쓰인 블록까지 버리게 된다. reader가 이미 넘겨준 블록을 writer
     복구가 버리는 문제는 9번(새 세대)이 막는다.
   - 블록 검사는 통과했는데 레코드 프레이밍(§4.3)이 깨졌으면 그 블록의 나머지 레코드를 건너뛴 수에 더하고, 다음에 읽을
     offset을 블록 끝(`first_offset + record_count`)으로 옮긴다.
6. `.idx`는 `valid_end` 기준으로 다시 만든다.
7. `head`의 `next_offset`이 복구된 `next_offset`보다 크면 `head`를 복구값으로 되돌린다.
   소비자 offset이 복구된 `next_offset`보다 크면 복구값으로 되돌리고 경고한다
   (유실이 있었다는 뜻이다. performance 모드의 전원·OS 장애에서 일어날 수 있다.
   `written`까지 읽는 소비자(§8.2)는 durable 모드에서도 이렇게 될 수 있다).
8. `written`(§8.2)은 복구된 `head`와 같은 값으로 **덮어쓴다.** writer는 이것을 끝내기 전에
   append를 받지 않는다. 장애 전 `written`은 지속되지 않은 블록을 가리킬 수 있으므로 믿지 않는다.
9. 복구된 `next_offset`이 복구 전 `head`의 `next_offset`보다 **작으면**(지속된 블록이 손상돼 지속된 레코드를 잘랐다) writer는
   **새 세대**를 만든다(§8.1 만들기 절차, 경고). 왜: 잘라낸 구간의 offset은 새 레코드에 다시 붙는데(§3), reader는 5번대로
   손상 뒤의 블록을 이미 읽어 저장했을 수 있다. 세대가 같으면 멱등 키 `(stream, generation, offset)`가 겹쳐 저장소가 새
   레코드를 이미 저장한 것으로 거른다(조용한 유실). `head`를 아예 잃은 경우는 §9.2가 같은 이유로 새 세대를 만든다.

레코드 단위 CRC(`record_crc32c`)는 블록이 통과한 뒤 **읽을 때** 확인한다.
불일치하면 그 레코드만 건너뛰고(경고) 블록의 나머지는 계속 읽는다.

---

## 7. 한계값

| 항목 | 기본값 | 비고 |
|---|---|---|
| 세그먼트 크기 | 256MiB | 사전 할당. 헤더의 `file_size_target` |
| 목표 블록 크기 | 256KiB (범위 64KiB~1MiB) | docs/architecture.md §4.3 |
| `max_record_bytes` | 1MiB | 이 값을 넘는 `record_len`은 형식 위반 |
| `raw` 상한 | `max_record_bytes` 안에서 구현이 정한다 | 넘으면 자르고 `FLAG_RAW_TRUNCATED` |
| 블록당 최대 레코드 수 | 제한 없음(`record_count`는 `u32`) | |
| 소비자 이름 | `[a-z0-9][a-z0-9_-]{0,63}` | 파일 이름이 되므로 경로 문자 금지 |

### 7.1 설정 키 (비규범, 권고)

ADR-0008의 네임스페이스 규칙에 따라 `data.journal.*`을 쓴다. 최종 키 목록은
C 흐름(C1)이 확정한다. 이 문서는 **형식에 영향을 주는 것만** 적는다.

| 키 | 대응 |
|---|---|
| `data.journal.segment_bytes` | 세그먼트 헤더 `file_size_target` |
| `data.journal.block_bytes` | 세그먼트 헤더 `block_bytes_target` |
| `data.journal.write_align_bytes` | 세그먼트 헤더 `write_align_bytes` |
| `data.journal.compression` | 블록 헤더 `compression` |
| `data.journal.max_record_bytes` | §4.3의 상한 |

---

## 8. `head` 파일

writer가 "여기까지는 지속되었다"고 공개하는 위치다. reader는 **`head`까지만** 읽는다.

| off | 크기 | 타입 | 이름 | 값 |
|---|---|---|---|---|
| 0 | 8 | `u8[8]` | `magic` | ASCII `JRNLHEAD` |
| 8 | 2 | `u16` | `format_version` | `1` |
| 10 | 2 | `u16` | – | 예약(0) |
| 12 | 4 | `u32` | – | 예약(0) |
| 16 | 8 | `u64` | `next_offset` | 지속된 다음 레코드 offset(배타적) |
| 24 | 8 | `u64` | `segment_base_offset` | 현재 쓰고 있는 세그먼트 |
| 32 | 8 | `u64` | `data_end` | 현재 세그먼트에서 지속된 블록 영역의 끝 |
| 40 | 8 | `i64` | `updated_time_us` | 갱신 시각 |
| 48 | 4 | `u32` | – | 예약(0) |
| 52 | 4 | `u32` | `crc32c` | off 0~51에 대한 CRC |

크기 56B 고정.

| 항목 | 규칙 |
|---|---|
| 갱신 시점 | 블록을 `fdatasync`로 지속시킨 **뒤** |
| 갱신 방법 | `head.tmp`에 쓰고 `fdatasync` → `rename("head.tmp", "head")`. 부분 갱신을 보이지 않는다 |
| 읽기 | reader는 짧은 polling(권고 20~100ms) 또는 inotify로 변화를 본다 |
| 읽기 한도 | `offset < head.next_offset`인 레코드만 소비자에게 전달한다. `data_end` 뒤는 읽지 않는다 |
| CRC 불일치 | 직전에 읽은 값을 유지하고 다음 polling에서 다시 읽는다(rename 중 경쟁은 없지만 방어적으로 둔다) |

### 8.2 `written` 파일 — 쓰인 위치 (S23, AL-D19)

**왜:** `head`는 블록을 `fdatasync`로 지속시킨 **뒤** 움직인다(§8). durable 모드(디스크)에서 fsync가 1초~33초
멈춘 기록이 있고, 그동안 `head`가 멈추면 realtime도 멈춰 실시간 알람 5초(docs/spec/alerting.md §4.2.4 #1)를 못 지킨다.
블록은 `WriteAt`이 돌아온 순간 같은 기계의 페이지 캐시에 있으므로 다른 프로세스가 읽을 수 있다. 그래서
writer가 "여기까지 **쓰였다**(아직 지속되었다고는 보장하지 않는다)"를 따로 공개하고, **유실을 감수하는 소비자만**
거기까지 읽게 한다(AL-D19, streams.md §2.1). 전원·OS 장애 때 "알람은 났는데 로그는 없다"가 생길 수 있고,
AL-D19가 MG-D11(비정상 종료 일부 유실 허용)을 근거로 이를 받아들였다.

레이아웃은 `head`(§8)와 같고 magic만 다르다. 크기 56B 고정.

| off | 크기 | 타입 | 이름 | 값 |
|---|---|---|---|---|
| 0 | 8 | `u8[8]` | `magic` | ASCII `JRNLWRTN` |
| 8 | 2 | `u16` | `format_version` | `1` |
| 10 | 2 | `u16` | – | 예약(0) |
| 12 | 4 | `u32` | – | 예약(0) |
| 16 | 8 | `u64` | `next_offset` | 쓰인 다음 레코드 offset(배타적) |
| 24 | 8 | `u64` | `segment_base_offset` | 그 블록이 있는 세그먼트 |
| 32 | 8 | `u64` | `data_end` | 그 세그먼트에서 쓰인 블록 영역의 끝 |
| 40 | 8 | `i64` | `updated_time_us` | 갱신 시각 |
| 48 | 4 | `u32` | – | 예약(0) |
| 52 | 4 | `u32` | `crc32c` | off 0~51에 대한 CRC |

| 항목 | 규칙 |
|---|---|
| 갱신 시점 | 블록 하나를 `WriteAt`으로 **끝까지 쓴 뒤**(블록 헤더·payload 모두). fsync를 기다리지 않는다. 반쯤 쓴 블록을 가리키면 안 된다 |
| 갱신 빈도 | 블록마다 갱신해도 되고 묶어도 된다. 다만 **commit 간격(`data.journal.commit_interval`) 안에** 쓰인 블록은 그 간격 안에 공개해야 한다. **진행 중인 fsync가 이 공개를 막으면 안 된다** — 막히면 이 파일을 둔 이유가 없다. 덜 찬 블록을 commit 때만 내보내는 구현이라면 fsync와 별개로 내보내야 한다 |
| 갱신 방법 | 열어 둔 파일의 0번 위치에 56B를 **제자리에 덮어쓴다**(`pwrite` 또는 mmap). **`fdatasync`·`rename`을 하지 않는다.** 왜: 이 값은 장애 뒤에 의미가 없으므로 지속시킬 필요가 없고, `rename`은 디렉터리 메타데이터를 건드려 fsync가 멈춘 파일시스템에서 같이 멈출 수 있다. 제자리 쓰기는 데이터 블록 `WriteAt`과 같은 종류의 쓰기라 그보다 더 막히지 않는다 |
| 찢어진 읽기 | 제자리 쓰기라 reader가 반쯤 바뀐 56B를 볼 수 있다. `magic`·`format_version`·`crc32c` 중 하나라도 맞지 않으면 직전 값을 유지하고 다음 polling에서 다시 읽는다(§8 CRC 불일치와 같다) |
| 순서 | 언제나 `written.next_offset >= head.next_offset`이어야 한다. reader는 둘 중 **큰 위치**를 쓴다 — `written`이 `head`보다 뒤면(갱신 경쟁, 옛 writer) `head`를 쓴다 |
| 세그먼트 넘김 | `segment_base_offset`이 reader가 읽는 세그먼트보다 뒤면 그 세그먼트는 끝까지 쓰였다. 꼬리가 아직 지속되지 않았을 수 있으므로 reader는 sealed 여부를 꼬리로 확인하지 말고, 쓰인 블록을 끝까지 따라간 뒤 다음 세그먼트로 간다(§6 3번의 블록 따라가기와 같다) |
| 없거나 깨졌을 때 | `head`만 쓴다(지금 동작). 옛 writer(이 파일을 모른다)·Java writer가 아직 공개하지 않는 경우도 같다 — 쓰인 위치까지 읽는 소비자도 **안전하게 `head`로 물러선다** |
| 시작·복구 | writer는 스트림을 열 때 복구를 마친 뒤 `written`을 복구된 `head`와 같은 값으로 덮어쓴다(§6 8번). 그 전에 append를 받지 않는다 |
| 쓰인 구간의 검증 | `head.data_end`와 `written.data_end` 사이의 블록이 `magic`·CRC 검사를 통과하지 못하면 reader는 **손상으로 보지 않고 "아직 안 보임"으로 본다**(다음 polling에서 다시 본다). 왜: writer가 새로 열기 전의 옛 `written`이 장애로 사라진 블록을 가리킬 수 있다. 블록 안 레코드 CRC 규칙(§6 끝)은 그대로다 |
| 누가 읽나 | 소비자 설정 `read_limit = written`인 소비자만(streams.md §2.1). 그 밖의 소비자와 `journal-cli`는 지금처럼 `head`까지만 읽는다 |
| performance 모드 | tmpfs에서 fdatasync는 거의 즉시라 `written`과 `head`가 사실상 같다. 그래도 writer는 같은 규칙으로 공개한다(모드에 따라 reader 코드가 갈리지 않게) |

### 8.1 `generation` 파일 — 스트림의 세대 ID (작업 C7)

**왜:** offset은 스트림 안에서만 유일하다. Journal을 지우고(재설치·디스크 교체·시험) 다시 만들면 offset이 0부터 다시 시작하는데,
저장소에는 옛 Journal의 레코드가 같은 offset으로 남아 있다. 멱등 키가 `(stream, offset)`뿐이면 저장소는 새 레코드를 "이미 넣음"으로 보고
**조용히 버린다**(C7, B4에서 실제로 겪음). 세대 ID는 "이 offset이 어느 Journal의 offset인가"를 정한다 — 멱등 키는
`(stream, generation, offset)`이다(§9, spec/interfaces/store-writer.md §4).

| off | 크기 | 타입 | 이름 | 값 |
|---|---|---|---|---|
| 0 | 8 | `u8[8]` | `magic` | ASCII `JRNLGEN1` |
| 8 | 2 | `u16` | `format_version` | `1` |
| 10 | 2 | `u16` | – | 예약(0) |
| 12 | 16 | `u8[16]` | `generation_id` | 무작위 128비트(암호학적 난수). 텍스트 표기는 **소문자 16진수 32자**(바이트 순서 그대로) |
| 28 | 4 | `u32` | `crc32c` | off 0~27에 대한 CRC |

크기 32B 고정. 위치: `<root>/<stream>/generation`(performance 모드는 `<primary>`와 `<spill>` 둘 다, §2.1).

| 항목 | 규칙 |
|---|---|
| 만들기 | writer가 스트림을 열 때 `generation`이 없으면 새 ID로 만든다. `generation.tmp`에 쓰고 `fdatasync` → `rename` → 디렉터리 `fsync`. 세그먼트를 쓰기 **전에** 끝낸다 |
| 바꾸지 않는다 | 한 번 쓴 뒤로는 고치지 않는다. 세그먼트 삭제·보관·복구·소비자 offset 조정으로 바뀌지 않는다. **예외 둘:** 지속 위치(`head`)를 잃은 스트림을 열 때(§9.2), 복구가 `head`보다 앞에서 잘랐을 때(§6 9번) |
| 없거나 깨졌을 때 | `magic`·`format_version`·`crc32c` 중 하나라도 맞지 않거나 파일이 없으면 writer는 **새 세대를 만들고** 경고를 남긴다(세그먼트가 남아 있어도). 이렇게 틀리면 같은 레코드가 저장소에 두 번 들어갈 수는 있어도(새 세대로 다시 소비) **빠지지는 않는다** — 빠짐보다 중복이 낫다(중복은 저장소가 지표로 센다) |
| 두 위치가 다를 때 (performance) | `<primary>`에만 있으면 `<spill>`에 복사하고, `<spill>`에만 있으면 `<primary>`에 복사한다. 둘 다 있는데 다르면 **`<spill>`(디스크)의 값**을 쓰고 `<primary>`를 그것으로 바꾼 뒤 경고한다 |
| 옛 Journal | 이 파일이 생기기 전에 만든 Journal(세그먼트는 있고 `generation`은 없음)도 위 "없을 때" 규칙으로 새 세대를 받는다. 저장소의 이행 규칙은 store-writer.md §4.7이 정한다 |
| reader·런너 | 소비를 시작할 때 한 번 읽어 배치마다 저장소에 넘긴다(store-writer.md `RecordBatch.generation`). 파일이 없거나 깨졌으면 **소비를 시작하지 않는다**(writer가 만들기 전이다. 다시 시도한다) — 세대를 모르는 채로 저장하지 않는다 |
| 운영 도구 | `journal-cli`는 세대를 보여 준다. 세대를 바꾸는 명령은 두지 않는다 |

---

## 9. 소비자 offset 파일 (`consumers/<name>.offset`)

| off | 크기 | 타입 | 이름 | 값 |
|---|---|---|---|---|
| 0 | 8 | `u8[8]` | `magic` | ASCII `JRNLOFFS` |
| 8 | 2 | `u16` | `format_version` | `1` |
| 10 | 2 | `u16` | – | 예약(0) |
| 12 | 4 | `u32` | – | 예약(0) |
| 16 | 8 | `u64` | `committed_next_offset` | **다음에 읽을** offset(배타적 경계) |
| 24 | 8 | `i64` | `commit_time_us` | 커밋 시각 |
| 32 | 8 | `i64` | `last_event_time_us` | 마지막으로 처리한 레코드의 `event_time_us`. 모르면 0 |
| 40 | 8 | `u64` | – | 예약(0) |
| 48 | 4 | `u32` | – | 예약(0) |
| 52 | 4 | `u32` | `crc32c` | off 0~51에 대한 CRC |

크기 56B 고정.

| 항목 | 규칙 |
|---|---|
| 커밋 방법 | `<name>.offset.tmp`에 쓰고 `fdatasync` → `rename`. 디렉터리 `fsync`까지 하면 더 안전하다. performance 모드는 그 뒤 `<spill>`에 사본을 같은 방법으로 쓴다(§9.1) |
| 전달 보장 | **최소 1회.** 처리 후 커밋하므로, 커밋 전에 죽으면 같은 레코드를 다시 받는다 |
| 멱등성 | 중복을 거를 책임은 소비자에게 있다. 멱등 키는 **`(stream, generation, record offset)`**이다 (§8.1, spec/interfaces/store-writer.md §4). 소비자 offset 파일은 Journal과 함께 지워지므로 세대를 따로 적지 않는다 |
| 파일이 없을 때 | 새 소비자다. 시작 위치는 소비자 설정으로 정한다(`earliest` 또는 `latest`). 기본값은 streams.md의 소비자 표를 따른다 |
| 범위를 벗어난 offset | `committed_next_offset`이 현존하는 가장 오래된 `base_offset`보다 작으면(강제 삭제·보류 한도 초과로 지워진 경우) 오류를 내고 **자동으로 건너뛰지 않는다.** 운영자가 `journal-cli offset --to-earliest` 등으로 되돌린다. **예외:** `forward-*`(FW-D2)와 `realtime`(streams.md §5.1 S5 결정) 소비자는 자동으로 건너뛰고 잃은 구간을 받는다(streams.md §3.5) |
| 쓰인 위치까지 읽는 소비자 | `read_limit = written` 소비자(streams.md §2.1)는 `head`보다 앞선 offset을 커밋할 수 있다. 전원·OS 장애 뒤 복구(§6 7번)가 이를 되돌리고 경고한다. 파일 형식은 같다 |
| `last_event_time_us` | 소비자 지연(lag)을 시간으로 보여주기 위한 정보값이다. 판단 기준은 offset이다 |
| 파일 지우기 | 소비자를 없앨 때(지운 전송 규칙 등) `<primary>`의 파일과 `<spill>`의 사본(§9.1)을 **둘 다** 지운다. 사본을 남기면 §9.2가 그 소비자를 되살린다 |

### 9.1 performance 모드의 소비자 위치 사본 (C9)

**왜:** performance 모드에서 소비자 offset 파일은 tmpfs(`<primary>`)에만 있었다. 전원·OS 장애로 tmpfs가 비면 세그먼트는
디스크(`<spill>`)에 남는데 소비자 위치는 사라져, 저장 소비자가 디스크에 남은 Journal 전체(보관 목표 4~12시간분)를 처음부터 다시
저장했다 — 저장소의 중복 거르기는 최근 묶음만 기억하므로 대부분이 두 번 들어간다(docs/poc/journal-mode-compare.md §4.3, C8).
lead 결정(2026-12-21): 소비자 위치를 커밋 때 디스크에도 남긴다.

| 항목 | 규칙 |
|---|---|
| 위치 | `<spill>/<stream>/consumers/<name>.offset`. 바이트는 §9와 **같다**(56B, 같은 magic·CRC). durable 모드에는 사본이 없다(원본이 이미 디스크다) |
| 언제 쓰나 | reader가 커밋할 때마다. **`<primary>` 원본을 먼저** 교체한 뒤 사본을 쓴다 — 그래서 사본은 언제나 원본과 같거나 뒤처진다(뒤처진 사본으로 되살리면 중복이지 빠짐이 아니다) |
| 쓰는 법 | `<name>.offset.tmp`에 쓰고 `fdatasync` → `rename`(§9 커밋 방법과 같다). 디스크 fsync가 커밋마다 하나 늘지만 **소비자 쪽 비용**이다 — writer(수신 경로)는 건드리지 않는다 |
| 사본 쓰기 실패 | 커밋은 실패를 돌려준다(원본은 이미 바뀌었다). 소비자는 다음 커밋에서 다시 쓴다. 조용히 넘기면 장애 뒤 어디까지 되돌아갈지 아무도 모른다 |
| 쓰지 않는 소비자 | `read_limit = written`인 소비자(`realtime`, streams.md §2.1). 왜: 기본 시작 위치가 `latest`라 위치를 잃어도 지난 구간을 다시 평가하지 않고, 실시간 5초를 디스크 fsync 멈춤(1초~33초 기록)에 묶지 않는다 |
| 누가 읽나 | **writer만, §9.2의 경우에만.** 평소에는 아무도 읽지 않는다(원본이 있다) |
| 되돌릴 때 | writer가 열 때 소비자 offset을 복구된 `next_offset`으로 되돌리면(§6 7번) 그보다 앞선 **사본도 같은 값으로** 되돌린다(원본을 먼저). 왜: 사본만 앞서 남으면 "사본 ≤ 원본"이 깨져, tmpfs를 한 번 더 잃었을 때 앞선 사본이 되살아나 되돌린 뒤 같은 offset으로 새로 쓰인 구간을 건너뛴다 |

### 9.2 지속 위치를 잃은 스트림 열기 (C9)

**알아채는 법:** writer가 스트림을 열 때 `generation`(어느 자리든, §8.1)은 있는데 `<primary>`에 `head`가 **없다**.
writer는 스트림을 열 때마다 `head`를 쓰므로(§6 7번) 이 상태는 앞 writer의 `head`를 잃었다는 뜻이다 — performance 모드의
tmpfs가 비었거나(전원·OS 장애, 재부팅), 모드를 바꾸며 `head`를 옮기지 않았다(docs/poc/journal-mode-compare.md §5).

| 순서 | writer가 할 일 | 왜 |
|---|---|---|
| 1 | 복구(§6)를 남은 세그먼트로 한다. `next_offset`은 남은 마지막 세그먼트의 끝이다 | 지금과 같다 |
| 2 | **새 세대**를 만들어 모든 자리에 쓴다(§8.1 만들기 절차). 경고를 남긴다 | 잃은 꼬리(tmpfs에만 있던 레코드)의 offset은 복구된 `next_offset`부터 **새 레코드에 다시 붙는다**(§3). 세대가 같으면 멱등 키 `(stream, generation, offset)`가 잃기 전의 다른 레코드와 겹친다. 새 세대로 가르면 키가 겹치지 않는다(§8.1 "빠짐보다 중복이 낫다"와 같은 원칙) |
| 3 | performance 모드: `<spill>/<stream>/consumers/`의 사본(§9.1)을 `<primary>/<stream>/consumers/`로 **덮어써** 복사한다. 깨진 사본은 건너뛰고 경고한다 | 소비자가 마지막으로 커밋한 위치부터 이어 읽는다 — 디스크에 남은 구간을 처음부터 다시 저장하지 않는다 |
| 4 | §6 7번·8번을 그대로 한다: 소비자 offset이 복구된 `next_offset`보다 크면 되돌리고 경고, `head`·`written`을 쓴다 | 사본이 잃은 꼬리 안을 가리킬 수 있다(이미 저장한 레코드가 tmpfs에서 사라졌다). 되돌린 자리부터는 새 세대의 새 레코드다 |

| 결과 | 내용 |
|---|---|
| 중복 | 사본의 위치 ~ 장애 직전 원본 위치 사이(커밋 한두 번)만 다시 소비한다. 새 세대라 저장소는 이것을 새 키로 받으므로 **그만큼 중복**이 생긴다(저장소가 지표로 센다) |
| 빠짐 | 잃은 tmpfs 꼬리뿐이다(spill 전 레코드, docs/poc/journal-mode-compare.md §4.2 — MG-D11이 허용한 범위) |
| offset 재사용 | 일어나지만 세대가 다르다. "이 offset이 어느 Journal의 것인가"(§8.1)가 다시 성립한다 |
| durable 모드 | 사본이 없으므로 3번이 없다. 소비자 offset 파일은 디스크의 원본을 그대로 쓴다. 1·2·4번은 같다(모드 전환으로 `head`를 잃은 경우) |

**reader는 이 상태에서 시작 위치를 정하지 않는다.** 재부팅 뒤 소비자가 writer보다 먼저 뜨면, `<primary>`에 offset 파일이 없어
기본 시작 위치(`earliest`면 디스크 전체, `latest`면 0)로 시작하고 그 위치를 커밋해 3번의 사본을 덮게 된다. 그래서 reader는
`generation`은 있는데 `head`가 없으면 writer가 열기 전으로 본다:

| 구현 | 할 일 |
|---|---|
| 허용하는 방법 | ① 열기를 **다시 시도할 오류**로 거부한다, 또는 ② 열되 `head`가 생길 때까지 시작 위치(offset 파일 읽기·`earliest`·`latest`)를 정하지 않고 아무것도 넘기지 않는다. 어느 쪽이든 **그 사이에 커밋하지 않는다** |
| 세대 | 런너는 이 상태에서 세대를 읽지 않는다(§8.1 reader·런너 "없을 때"와 같이 다시 시도한다). 읽으면 2번이 바꾸기 전 세대로 새 레코드를 저장한다 |

---

## 10. 버전과 변경 규칙

- 이 문서의 버전은 **v0**이다. 파일 형식 버전(`format_version`)은 `1`로 시작한다
  (문서 버전과 형식 버전은 별개다. 문서 v0 안에서 형식이 바뀌면 `format_version`을 올린다).
- 같은 메이저 버전에서 **허용**: 예약 바이트에 새 값 넣기, 새 `compression` 값 추가,
  새 `segment_flags`·`block_flags` 비트 추가, 새 `flags` 비트 추가(record.proto).
- 같은 메이저 버전에서 **금지**: 필드 위치·크기·의미 변경, 헤더 길이 변경,
  CRC 알고리즘 변경, 기존 magic 변경.
- `format_version`이 모르는 값이면 reader는 **읽기를 거부**한다. 하위 호환을 추측하지 않는다.
- 변경이 필요하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다 (AGENTS.md §5.4).
- 변경 기록:
  - **C7 (2026-12-07):** 스트림 디렉터리에 `generation` 파일(§8.1)을 더했다. 기존 파일(세그먼트·`.idx`·`head`·소비자 offset)의 바이트는 바뀌지 않는다.
    이 파일을 모르는 옛 reader도 세그먼트를 그대로 읽는다. 멱등 키에 세대를 더했다(§9, store-writer.md §4)
  - **S23 (2026-12-21, 3판):** 스트림 디렉터리에 `written` 파일(§8.2)을 더했다(AL-D19). 복구 규칙 8번(§6), §9의 `forward-*`
    건너뛰기 예외(FW-D2)와 쓰인 위치 소비자 행을 더했다. 기존 파일(세그먼트·`.idx`·`head`·`generation`·소비자 offset)의 바이트와
    `format_version`은 바뀌지 않는다. 이 파일을 모르는 옛 reader·writer와 섞여도 안전하다 — 옛 writer는 `written`을 만들지 않으므로
    새 reader는 `head`로 물러서고, 옛 reader는 `written`을 보지 않으므로 지금처럼 `head`까지 읽는다
  - **C9 (2026-12-21, 4판):** performance 모드의 소비자 위치 사본(§9.1)과 지속 위치를 잃은 스트림 열기(§9.2, 새 세대·사본 되살리기),
    §2.1 표, §8.1 "바꾸지 않는다"의 예외, §9 파일 지우기. 근거: docs/poc/journal-mode-compare.md §4.3·§5, lead 결정 2026-12-21.
    파일 바이트와 `format_version`은 바뀌지 않는다(사본은 §9와 같은 바이트, 새 위치일 뿐이다). 옛 writer와 섞이면: 옛 writer는 사본을
    읽지 않고 세대를 바꾸지 않으므로 지금 동작(처음부터 다시 소비, 같은 세대)으로 물러선다. 옛 reader는 사본을 쓰지 않으므로 사본이
    뒤처진다 — 되살릴 때 중복이 그만큼 늘 뿐 빠지지 않는다
  - **FX1 (2026-12-26, 5판):** 복구 스캔의 손상 판정에 블록 `first_offset` 연속성과 `base_offset` = 파일 이름 확인을 더했다(§6 3번).
    reader가 읽는 중 손상을 만나면 그 블록만 건너뛰고(블록 헤더 → `.idx` → 꼬리·다음 세그먼트 순) 버린 수를 세는 규칙과 프레이밍
    손상 뒤의 위치를 적었다(§6 5번). 복구가 `head`보다 앞에서 자르면 새 세대를 연다(§6 9번, §8.1 예외).
    writer가 열 때 소비자 위치를 되돌리면 사본도 같은 값으로 되돌린다(§9.1). 파일 바이트와 `format_version`은 바뀌지 않는다.
    옛 writer가 쓴 파일은 이미 offset이 이어지므로 새 판정에 걸리지 않는다

## 11. 미결정

| # | 항목 | 결정 시점 |
|---|---|---|
| J1 | 아카이브 파일 형식(압축 세그먼트 + 해시체인)과 해시 알고리즘 | 아카이브 구현 착수 시(단계 2). C1은 인터페이스 자리만 둔다 |
| J2 | `.idx`에 레코드 단위 색인을 추가할지(현재는 블록 단위) | C1 측정 후. Q3·Q12 같은 좁은 조회에서 블록 색인만으로 느리면 추가한다 |
| J3 | 세그먼트 암호화·서명 | 단계 2 보안 요건 확정 시 |
| J4 | `device_type`·`module_id` 코드값 사전 | A1 (schema/) |
