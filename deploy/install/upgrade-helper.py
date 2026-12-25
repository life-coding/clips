#!/usr/bin/env python3
"""clips-upgrade가 쓰는 작은 도구들(작업 OP2 T5·T6, docs/spec/operations.md §4.5). 표준 라이브러리만 쓴다(RHEL 9 python3).

  ch-check <옛 create.sql> <새 create.sql>     ClickHouse 이관이 **추가만**인지(§4.5 "이관 규칙")
  config-migrate <바꿀 목록.json> <설정 디렉터리>  판이 더한 키는 기본값으로 넣고, 지운 키는 주석 처리(.properties)·삭제(.json)
  metrics-totals                              ingest 지표 JSON(표준 입력)에서 recv·store_insert 누적 건수
  write-result <파일> <옛 판> <새 판> <결과> <까닭>  마지막 업그레이드 결과(server 시스템 정보가 읽는다, system.yaml UpgradeResult)
  self-test                                   ch-check 규칙 자가 시험

입력(번들 안 create.sql, 설정 파일)은 손상됐을 수 있다 — 크기 상한을 두고, 읽지 못하면 0이 아닌 코드로 멈춘다(업그레이드를 시작하지 않는다).
"""
import datetime
import json
import os
import re
import sys
import tempfile

MAX_DDL_BYTES = 16 * 1024 * 1024
MAX_CONFIG_BYTES = 1024 * 1024

# ---------------------------------------------------------------- ClickHouse 추가형 검사 (T6)

# 되돌린 옛 판이 그대로 읽을 수 있는 문장만. 표·MV를 새로 만들기, 열 더하기, 보기(데이터 없음) 바꾸기, TTL 바꾸기(데이터 모양 유지).
ALLOWED = [
    re.compile(r"^CREATE TABLE IF NOT EXISTS\b", re.I),
    re.compile(r"^CREATE MATERIALIZED VIEW IF NOT EXISTS\b", re.I),
    re.compile(r"^CREATE OR REPLACE VIEW\b", re.I),
    re.compile(r"^ALTER TABLE `[^`]+` ADD COLUMN IF NOT EXISTS\b", re.I),
    re.compile(r"^ALTER TABLE `[^`]+` ADD INDEX IF NOT EXISTS\b", re.I),
    re.compile(r"^ALTER TABLE `[^`]+` MODIFY TTL\b", re.I),
]
# 위 목록에 있어도 거절할 말(한 판에 하지 않는다 — §4.5: 지우기·이름 바꾸기·형 바꾸기는 2판에 나눈다).
FORBIDDEN_WORDS = re.compile(r"\b(DROP|RENAME|MODIFY\s+COLUMN|CLEAR\s+COLUMN|TRUNCATE|EXCHANGE|DETACH|DELETE)\b", re.I)


def read_limited(path, limit):
    size = os.path.getsize(path)
    if size > limit:
        raise ValueError(f"{path}: 크기 상한 {limit}바이트를 넘는다")
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def statements(sql):
    """주석을 지우고 ';'로 끊는다. 생성기(data-store-clickhouse generateDdl)가 문장마다 줄 끝 ';'를 쓴다."""
    lines = [line for line in sql.splitlines() if not line.lstrip().startswith("--")]
    text = "\n".join(lines)
    return [" ".join(part.split()) for part in text.split(";") if part.strip()]


def split_top(body):
    """괄호 깊이 0의 쉼표로 나눈다(형 안의 쉼표 DateTime64(6, 'UTC')를 끊지 않게)."""
    parts, depth, current, quote = [], 0, [], None
    for char in body:
        if quote:
            current.append(char)
            if char == quote:
                quote = None
            continue
        if char in "'`":
            quote = char
        elif char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
        if char == "," and depth == 0:
            parts.append("".join(current).strip())
            current = []
        else:
            current.append(char)
    if "".join(current).strip():
        parts.append("".join(current).strip())
    return parts


def schema_of(sql):
    """객체 이름 → 종류, 표 이름 → {열: 정의}. 정의는 이름 뒤 글 전체(형·ALIAS·DEFAULT)를 공백만 줄여 비교한다."""
    objects, columns, problems = {}, {}, []
    for statement in statements(sql):
        if not any(rule.match(statement) for rule in ALLOWED):
            problems.append("추가형이 아닌 문장: " + statement[:120])
            continue
        if FORBIDDEN_WORDS.search(re.sub(r"'[^']*'", "''", statement)):
            problems.append("지우기·이름 바꾸기·형 바꾸기가 든 문장: " + statement[:120])
            continue
        name_match = re.search(r"`([^`]+)`", statement)
        if not name_match:
            problems.append("이름을 읽을 수 없는 문장: " + statement[:120])
            continue
        name = name_match.group(1)
        upper = statement.upper()
        if upper.startswith("CREATE TABLE"):
            objects[name] = "table"
            start = statement.index("(", name_match.end())
            depth, end = 0, None
            for index in range(start, len(statement)):
                if statement[index] == "(":
                    depth += 1
                elif statement[index] == ")":
                    depth -= 1
                    if depth == 0:
                        end = index
                        break
            if end is None:
                problems.append(f"표 {name}의 칸 목록이 닫히지 않았다")
                continue
            table = columns.setdefault(name, {})
            for part in split_top(statement[start + 1:end]):
                column = re.match(r"^`([^`]+)`\s+(.*)$", part)
                if column:
                    table[column.group(1)] = column.group(2).strip()
        elif upper.startswith("CREATE MATERIALIZED VIEW"):
            objects[name] = "materialized view"
        elif upper.startswith("CREATE OR REPLACE VIEW"):
            objects[name] = "view"
        elif " ADD COLUMN IF NOT EXISTS " in upper:
            column = re.search(r"ADD COLUMN IF NOT EXISTS `([^`]+)` (.*?)( AFTER `[^`]+`)?$", statement, re.I)
            if column:
                columns.setdefault(name, {}).setdefault(column.group(1), column.group(2).strip())
    return objects, columns, problems


def ch_check(old_path, new_path):
    old_objects, old_columns, old_problems = schema_of(read_limited(old_path, MAX_DDL_BYTES))
    new_objects, new_columns, problems = schema_of(read_limited(new_path, MAX_DDL_BYTES))
    del old_problems  # 옛 판의 문장은 이미 적용됐다 — 새 판만 규칙으로 본다.
    for name, kind in old_objects.items():
        if name not in new_objects:
            problems.append(f"옛 판의 {kind} {name}이 새 판에 없다(지우기는 2판에 나눈다)")
        elif new_objects[name] != kind:
            problems.append(f"{name}의 종류가 바뀐다: {kind} → {new_objects[name]}")
    for table, old_table in old_columns.items():
        new_table = new_columns.get(table, {})
        for column, definition in old_table.items():
            if column not in new_table:
                problems.append(f"표 {table}의 칸 {column}이 새 판에 없다")
            elif new_table[column] != definition:
                problems.append(f"표 {table}의 칸 {column} 정의가 바뀐다: {definition} → {new_table[column]}")
    return problems


def self_test():
    old = ("CREATE TABLE IF NOT EXISTS `t`\n(\n    `a` UInt32,\n    `b` DateTime64(6, 'UTC')\n)\nENGINE = MergeTree\n"
           "ORDER BY a;\n\nCREATE MATERIALIZED VIEW IF NOT EXISTS `mv` TO `t` AS\nSELECT 1;\n")
    cases = {
        "same": (old, 0),
        "add column": (old + "ALTER TABLE `t` ADD COLUMN IF NOT EXISTS `c` UInt8 AFTER `b`;\n", 0),
        "new table": (old + "CREATE TABLE IF NOT EXISTS `u`\n(\n    `x` UInt8\n)\nENGINE = MergeTree ORDER BY x;\n", 0),
        "drop column": (old + "ALTER TABLE `t` DROP COLUMN `b`;\n", 1),
        "rename": (old + "RENAME TABLE `t` TO `t2`;\n", 1),
        "type change": (old.replace("`a` UInt32", "`a` UInt64"), 1),
        "missing table": (old.split("CREATE MATERIALIZED")[0], 1),
        "modify column": (old + "ALTER TABLE `t` MODIFY COLUMN `a` UInt64;\n", 1),
        "replace table": ("CREATE OR REPLACE TABLE `t` (`a` UInt32) ENGINE = MergeTree ORDER BY a;\n", 1),
    }
    failed = 0
    with tempfile.TemporaryDirectory() as directory:
        old_path = os.path.join(directory, "old.sql")
        with open(old_path, "w", encoding="utf-8") as handle:
            handle.write(old)
        for name, (new, want) in cases.items():
            new_path = os.path.join(directory, "new.sql")
            with open(new_path, "w", encoding="utf-8") as handle:
                handle.write(new)
            got = 1 if ch_check(old_path, new_path) else 0
            if got != want:
                failed += 1
                print(f"self-test 실패: {name} (기대 {want}, 받음 {got})", file=sys.stderr)
    print("self-test " + ("통과" if failed == 0 else f"실패 {failed}건"))
    return 1 if failed else 0


# ---------------------------------------------------------------- 설정 이관 (§4.5 5단계)

PROPERTY_KEY = re.compile(r"^[a-z][a-z0-9._-]{0,127}$")


def atomic_write(path, text, mode, uid, gid):
    directory = os.path.dirname(path)
    fd, temp = tempfile.mkstemp(dir=directory, prefix=".migrate-")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            handle.write(text)
        os.chmod(temp, mode)
        os.chown(temp, uid, gid)
        os.replace(temp, path)
    except BaseException:
        if os.path.exists(temp):
            os.unlink(temp)
        raise


def migrate_properties(path, add, remove, version):
    text = read_limited(path, MAX_CONFIG_BYTES)
    lines = text.splitlines()
    present = set()
    changed = []
    out = []
    for line in lines:
        match = re.match(r"^\s*([A-Za-z0-9._-]+)\s*[=:]", line)
        key = match.group(1) if match and not line.lstrip().startswith(("#", "!")) else None
        if key in remove:
            # 모르는 키는 server가 기동을 거절한다(bootstrap README §2) — 지우지 않고 주석으로 남겨 사람이 볼 수 있게.
            out.append(f"# {version}에서 없어진 키: {line}")
            changed.append("주석 " + key)
            continue
        if key:
            present.add(key)
        out.append(line)
    for key, value in add.items():
        if key not in present:
            out.append(f"{key}={value}")
            changed.append("추가 " + key)
    if changed:
        stat = os.stat(path)
        atomic_write(path, "\n".join(out) + "\n", stat.st_mode & 0o777, stat.st_uid, stat.st_gid)
    return changed


def migrate_json(path, add, remove):
    with open(path, encoding="utf-8") as handle:
        if os.fstat(handle.fileno()).st_size > MAX_CONFIG_BYTES:
            raise ValueError(f"{path}: 크기 상한을 넘는다")
        document = json.load(handle)
    settings = document.get("settings", document) if isinstance(document, dict) else None
    if not isinstance(settings, dict):
        raise ValueError(f"{path}: 설정 객체가 아니다")
    changed = []
    for key in remove:
        if key in settings:
            del settings[key]
            changed.append("삭제 " + key)
    for key, value in add.items():
        if key not in settings:
            settings[key] = value
            changed.append("추가 " + key)
    if changed:
        stat = os.stat(path)
        atomic_write(path, json.dumps(document, ensure_ascii=False, indent=2) + "\n", stat.st_mode & 0o777,
                     stat.st_uid, stat.st_gid)
    return changed


def config_migrate(changes_path, etc_dir):
    changes = json.loads(read_limited(changes_path, MAX_CONFIG_BYTES))
    version = changes.get("version", "?")
    for name, change in changes.get("files", {}).items():
        if not re.match(r"^[A-Za-z0-9._-]{1,64}$", name):
            raise ValueError(f"설정 파일 이름이 올바르지 않다: {name}")
        path = os.path.join(etc_dir, name)
        if not os.path.isfile(path):
            continue
        add = change.get("add", {})
        remove = set(change.get("remove", []))
        for key in list(add) + list(remove):
            if not PROPERTY_KEY.match(key):
                raise ValueError(f"키 이름이 올바르지 않다: {key}")
        done = migrate_json(path, add, remove) if name.endswith(".json") else migrate_properties(path, add, remove, version)
        for item in done:
            print(f"{name}: {item}")
    return 0


# ---------------------------------------------------------------- 지표·결과

def metrics_totals():
    document = json.loads(sys.stdin.read(4 * 1024 * 1024))
    totals = {"recv": 0, "store_insert": 0}
    stages = document.get("stages", []) if isinstance(document, dict) else []
    for stage in stages if isinstance(stages, list) else []:
        if isinstance(stage, dict) and stage.get("stage") in totals and isinstance(stage.get("events_total"), int):
            totals[stage["stage"]] += stage["events_total"]
    print(totals["recv"], totals["store_insert"])
    return 0


def write_result(path, from_version, to_version, outcome, reason):
    if outcome not in ("succeeded", "rolled_back", "failed"):
        raise ValueError("결과는 succeeded·rolled_back·failed")
    reason = "".join(" " if ord(char) < 0x20 else char for char in reason)[:512] or None
    finished = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
    body = {"from_version": from_version, "to_version": to_version, "outcome": outcome, "reason": reason,
            "finished_at": finished}
    gid = 0
    try:
        import grp
        gid = grp.getgrnam("clips").gr_gid
    except (KeyError, ImportError):
        pass
    # 0640 root:clips — server(clips)가 읽고 고치지 못한다.
    atomic_write(path, json.dumps(body, ensure_ascii=False) + "\n", 0o640, 0, gid)
    return 0


def main(argv):
    if len(argv) >= 2:
        command, args = argv[1], argv[2:]
        try:
            if command == "ch-check" and len(args) == 2:
                problems = ch_check(*args)
                for problem in problems:
                    print(problem)
                return 1 if problems else 0
            if command == "config-migrate" and len(args) == 2:
                return config_migrate(*args)
            if command == "metrics-totals" and not args:
                return metrics_totals()
            if command == "write-result" and len(args) == 5:
                return write_result(*args)
            if command == "self-test" and not args:
                return self_test()
        except (OSError, ValueError) as error:
            print(f"upgrade-helper: {error}", file=sys.stderr)
            return 2
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
