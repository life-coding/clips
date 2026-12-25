"""공유 Journal 설정 파일(/etc/clips/journal.json) 만들기·읽기·모드 바꾸기 계산.

clips-install(처음 만들기)과 clips-ctl journal set-mode(모드 바꾸기)가 부른다. 셸에서 JSON을 sed로 고치지 않으려고 둔다.
규칙은 docs/spec/operations.md §4.4: 파일에는 data.journal.*만 두고, previous_root·previous_spill_root는 사람이 아니라 이 도구가
지금 값에서 채운다(C10 MigrateMode가 읽는다).

    python3 -I journal-json.py init <mode> <tmpfs_root> <disk_root> <disk_max_bytes>   # 새 내용을 표준 출력에
    python3 -I journal-json.py get <file> <key>                                       # 값 하나(없으면 빈 줄)
    python3 -I journal-json.py set-mode <file> <mode> <tmpfs_root> <disk_root>         # 바꾼 내용을 표준 출력에
    python3 -I journal-json.py clear-previous <file>                                   # previous_* 를 뺀 내용을 표준 출력에

파일을 직접 고치지 않는다 — 부르는 쪽이 임시 파일에 받아 rename한다(중간에 끊겨도 반쯤 쓴 파일이 남지 않게).
"""

import json
import sys

PREFIX = "data.journal."
MODE = PREFIX + "mode"
ROOT = PREFIX + "root"
SPILL_ROOT = PREFIX + "spill_root"
PREVIOUS_ROOT = PREFIX + "previous_root"
PREVIOUS_SPILL_ROOT = PREFIX + "previous_spill_root"
SPILL_MAX = PREFIX + "spill_max_bytes"
PRIMARY_MAX = PREFIX + "primary_max_bytes"
MODES = ("performance", "durable")

# Go 로더(journal/go/shared.go)의 상한과 같다.
MAX_FILE_BYTES = 64 * 1024


def fail(message):
    print("journal-json: " + message, file=sys.stderr)
    sys.exit(2)


def load(path):
    with open(path, "rb") as f:
        body = f.read(MAX_FILE_BYTES + 1)
    if len(body) > MAX_FILE_BYTES:
        fail(path + "가 상한을 넘는다")
    try:
        document = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as e:
        fail(path + "를 읽을 수 없다: " + type(e).__name__)
    settings = document.get("settings") if isinstance(document, dict) else None
    if not isinstance(settings, dict) or set(document) != {"settings"}:
        fail(path + "는 {\"settings\": {...}} 모양이어야 한다")
    for key, value in settings.items():
        if not key.startswith(PREFIX) or not isinstance(value, str):
            fail(path + "에 data.journal.* 문자열이 아닌 칸이 있다: " + key)
    return settings


def dump(settings):
    json.dump({"settings": dict(sorted(settings.items()))}, sys.stdout, indent=2, ensure_ascii=False)
    sys.stdout.write("\n")


def layout(mode, tmpfs_root, disk_root, disk_max, settings):
    """모드별 자리: performance = tmpfs에 쓰고 디스크로 spill, durable = 디스크에만(journal/README.md §1)."""
    for key in (MODE, ROOT, SPILL_ROOT, SPILL_MAX, PRIMARY_MAX):
        settings.pop(key, None)
    settings[MODE] = mode
    if mode == "performance":
        settings[ROOT] = tmpfs_root
        settings[SPILL_ROOT] = disk_root
        settings[SPILL_MAX] = disk_max
    else:
        settings[ROOT] = disk_root
        settings[PRIMARY_MAX] = disk_max
    return settings


def main(argv):
    if len(argv) < 2:
        fail("명령이 없다")
    command, args = argv[1], argv[2:]
    if command == "init" and len(args) == 4:
        mode, tmpfs_root, disk_root, disk_max = args
        if mode not in MODES:
            fail("모르는 모드: " + mode)
        dump(layout(mode, tmpfs_root, disk_root, disk_max, {}))
    elif command == "get" and len(args) == 2:
        print(load(args[0]).get(args[1], ""))
    elif command == "set-mode" and len(args) == 4:
        path, mode, tmpfs_root, disk_root = args
        if mode not in MODES:
            fail("모르는 모드: " + mode)
        settings = load(path)
        old_mode = settings.get(MODE, "performance")
        if old_mode == mode:
            fail("이미 " + mode + " 모드다")
        old_root = settings.get(ROOT, "")
        old_spill = settings.get(SPILL_ROOT, "")
        # 디스크 한도는 모드가 바뀌어도 같은 디스크 자리의 한도다 — spill 한도 ↔ primary 한도로 옮긴다.
        disk_max = settings.get(SPILL_MAX if old_mode == "performance" else PRIMARY_MAX, "")
        settings.pop(PREVIOUS_ROOT, None)
        settings.pop(PREVIOUS_SPILL_ROOT, None)
        layout(mode, tmpfs_root, disk_root, disk_max, settings)
        if not disk_max:
            settings.pop(SPILL_MAX if mode == "performance" else PRIMARY_MAX, None)
        settings[PREVIOUS_ROOT] = old_root
        # performance → durable에서 새 root가 옛 spill_root가 아니면 옛 spill도 알려 준다(C10, journal/README.md §1).
        if mode == "durable" and old_spill and old_spill != settings[ROOT]:
            settings[PREVIOUS_SPILL_ROOT] = old_spill
        dump(settings)
    elif command == "clear-previous" and len(args) == 1:
        settings = load(args[0])
        settings.pop(PREVIOUS_ROOT, None)
        settings.pop(PREVIOUS_SPILL_ROOT, None)
        dump(settings)
    else:
        fail("인자가 맞지 않다: " + command)


if __name__ == "__main__":
    main(sys.argv)
