#!/usr/bin/env python3
"""C8 Journal 저장 모드 비교 — run-bench.sh `jm` 단계 결과에서 리포트 표의 숫자를 뽑는다(파이썬 3 표준 라이브러리만).

  python3 jm-summary.py <결과 폴더 .../results/<시각>/r1> [<결과 폴더> ...] [-o summary.json]

읽는 것(모드마다 jm/<모드>/):
  <단계>.{gen-*,watch,io,result}.json, <단계>.fresh.txt   단계 부하(5000·10000·20000·max). jm-recv/<모드>/도 같다(저장 끔)
  loss-<시나리오>.json                                    유실 시험(graceful·kill9·dbrestart)
  journal-ls.txt                                          압축 뒤 이벤트당 바이트
결과 폴더를 여러 개 주면(모드 순서를 바꾼 반복) 단계별로 나란히 낸다. 숫자는 고치지 않고 모아 계산만 한다.
docs/poc/journal-mode-compare.md가 이 출력을 옮겨 적는다.
"""
import glob
import json
import os
import re
import sys

MODES = ("performance", "durable")


def step_key(name):
    """단계 이름 정렬: 숫자(eps) 오름차순, 그다음 max(제한 없음)."""
    return (1, 0) if name == "max" else (0, int(name)) if name.isdigit() else (2, 0)


# fresh.txt 첫 몇 초는 아직 저장된 행이 없거나(빈 DB) 앞 단계의 마지막 행을 본다. 부하가 자리 잡은 뒤만 쓴다.
FRESH_WARMUP_SAMPLES = 10
# 저장된 행이 없으면 max(recv_time)이 1970년이라 지연이 수십 년(ms)으로 나온다. 이보다 큰 값은 표본이 아니다.
FRESH_MAX_VALID_MS = 3_600_000


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def pct(values, q):
    """가까운 순위 백분위(값이 적을 때 보간하지 않는다). 표본이 없으면 None — 0과 '모른다'를 섞지 않는다."""
    if not values:
        return None
    s = sorted(values)
    k = max(0, min(len(s) - 1, int(round(q / 100 * len(s) + 0.5)) - 1))
    return s[k]


def target(watch, name, stat):
    try:
        return watch["targets"]["ingest"]["series"][name][stat]
    except (KeyError, TypeError):
        return None


def proc(watch, who, key, stat):
    try:
        return watch["procs"][who][key][stat]
    except (KeyError, TypeError):
        return None


def gen_sum(prefix, key):
    total = 0.0
    found = False
    for f in glob.glob(prefix + ".gen-*.json"):
        v = load(f)
        x = v.get(key)
        if x is None and key.startswith("stream."):
            x = (v.get("stream") or {}).get(key.split(".", 1)[1])
        if x is not None:
            total += x
            found = True
    return total if found else None


def fresh(path):
    vals = []
    try:
        with open(path, encoding="utf-8") as f:
            lines = f.read().split("\n")
    except OSError:
        return []
    for line in lines[FRESH_WARMUP_SAMPLES:]:
        parts = line.split()
        if len(parts) != 2:
            continue
        try:
            v = float(parts[1])
        except ValueError:
            continue
        if 0 <= v <= FRESH_MAX_VALID_MS:
            vals.append(v)
    return vals


def step_row(prefix):
    res = load(prefix + ".result.json")
    io = load(prefix + ".io.json")
    w = load(prefix + ".watch.json")
    sec = res["seconds"]
    elapsed = io["elapsed_seconds"] or None
    sent = res["sent"]
    stored = res["stored"] - res["stored_before"]
    lag = fresh(prefix + ".fresh.txt")
    dropped = 0
    for st in ("recv", "parse", "journal_append", "store_insert"):
        dropped += target(w, f"stages[{st}].dropped_total", "max") or 0
    row = {
        "target_eps": res["target_eps"],
        "recv_eps": gen_sum(prefix, "actual_eps"),  # 송신기가 실제로 넣은 속도 = ingest가 받아 준 속도(역압이면 낮아진다)
        "sent": sent,
        "stored": stored,
        "missing": sent - stored,
        "failed_events": res.get("failed_events"),
        "dropped": dropped,
        "drain_seconds": res["drain_seconds"],
        "drained": res["drained"],
        "stored_eps": stored / (sec + res["drain_seconds"]) if sec else None,
        "lag_records_max": target(w, "consumers[store].lag_records", "max"),
        "lag_records_median": target(w, "consumers[store].lag_records", "median"),
        "fresh_p50_ms": pct(lag, 50),
        "fresh_p95_ms": pct(lag, 95),
        "fresh_samples": len(lag),
        "append_p99_ms_median": target(w, "latency.journal_append_p99_ms", "median"),
        "append_p99_ms_max": target(w, "latency.journal_append_p99_ms", "max"),
        "ingest_cpu_median": proc(w, "ingest", "cpu_percent", "median"),
        "ingest_cpu_max": proc(w, "ingest", "cpu_percent", "max"),
        "ingest_rss_max_mib": (proc(w, "ingest", "rss_bytes", "max") or 0) / 2**20,
        "ch_cpu_median": proc(w, "clickhouse", "cpu_percent", "median"),
        "elapsed_seconds": elapsed,
        "ingest_write_mbps": (io["ingest_write_bytes"] / 1e6 / elapsed) if elapsed and io["ingest_write_bytes"] is not None else None,
        "ch_write_mbps": (io["clickhouse_write_bytes"] / 1e6 / elapsed) if elapsed and io["clickhouse_write_bytes"] is not None else None,
        "disk_write_mbps": io["disk_write_bytes"] / 1e6 / elapsed if elapsed else None,
        "disk_flush_per_sec": (io["disk_flushes"] / elapsed) if elapsed and io["disk_flushes"] is not None else None,
        "disk_flushes": io["disk_flushes"],
    }
    return row


def bytes_per_event(path):
    """journal-ls.txt의 '데이터' 칸(압축 뒤) 합 / 레코드 수. 레코드 수는 journal-stat이 아니라 단계 결과의 보낸 건수 합으로 준다."""
    unit = {"B": 1, "KiB": 2**10, "MiB": 2**20, "GiB": 2**30}
    total = 0.0
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                m = re.match(r"^\d+\s+\S+\s+\S+\s+([\d.]+)(B|KiB|MiB|GiB)\s", line)
                if m:
                    total += float(m.group(1)) * unit[m.group(2)]
    except OSError:
        return None
    return total or None


def collect(run, sub="jm"):
    out = {"run": run, "sub": sub, "modes": {}, "loss": []}
    for mode in MODES:
        d = os.path.join(run, sub, mode)
        if not os.path.isdir(d):
            continue
        steps = {}
        for f in glob.glob(os.path.join(d, "*.result.json")):
            name = os.path.basename(f)[: -len(".result.json")]
            steps[name] = step_row(os.path.join(d, name))
        total_sent = sum(r["sent"] for r in steps.values())
        jb = bytes_per_event(os.path.join(d, "journal-ls.txt"))
        out["modes"][mode] = {
            "steps": dict(sorted(steps.items(), key=lambda kv: step_key(kv[0]))),
            "journal_bytes": jb,
            "journal_bytes_per_event": jb / total_sent if jb and total_sent else None,
        }
        for f in sorted(glob.glob(os.path.join(d, "loss-*.json"))):
            if ".gen-" in f:
                continue
            out["loss"].append(load(f))
    return out


def fmt(v, digits=0):
    if v is None:
        return "–"
    if isinstance(v, float):
        return f"{v:,.{digits}f}"
    return f"{v:,}"


def ratio(a, b, digits=2):
    # 기준이 0에 가까우면(performance의 ingest 디스크 쓰기는 사실상 0이다) 비율이 수만 배로 튀어 뜻이 없다. 값을 따로 읽는다.
    if a is None or b is None or abs(b) < 0.05:
        return "–"
    return f"{a / b:.{digits}f}"


def print_tables(results):
    cols = [
        ("recv_eps", "받은 eps", 0), ("stored_eps", "저장 완료 eps", 0), ("drain_seconds", "부하 뒤 따라잡기(초)", 0),
        ("lag_records_max", "적체 최대(건)", 0), ("missing", "못 저장(건)", 0), ("dropped", "버림(건)", 0),
        ("fresh_p50_ms", "지연 p50(ms)", 0), ("fresh_p95_ms", "지연 p95(ms)", 0),
        ("append_p99_ms_median", "Journal 쓰기 p99 중앙(ms)", 1), ("append_p99_ms_max", "Journal 쓰기 p99 최대(ms)", 1),
        ("ingest_cpu_median", "ingest CPU 중앙(%)", 0), ("ingest_rss_max_mib", "ingest 메모리 최대(MiB)", 0),
        ("ch_cpu_median", "ClickHouse CPU 중앙(%)", 0),
        ("ingest_write_mbps", "ingest 디스크 쓰기(MB/s)", 2), ("disk_write_mbps", "장치 전체 쓰기(MB/s)", 1),
        ("disk_flush_per_sec", "장치 flush(회/s)", 1),
    ]
    for res in results:
        print(f"\n## {res['run']} — {res['sub']}\n")
        for mode, m in res["modes"].items():
            print(f"\n### {mode} (압축 뒤 이벤트당 {fmt(m['journal_bytes_per_event'], 0)} B)\n")
            names = list(m["steps"].keys())
            print("| 지표 | " + " | ".join(names) + " |")
            print("|---|" + "---|" * len(names))
            for key, label, dg in cols:
                print(f"| {label} | " + " | ".join(fmt(m["steps"][n][key], dg) for n in names) + " |")
        if "performance" in res["modes"] and "durable" in res["modes"]:
            p, d = res["modes"]["performance"]["steps"], res["modes"]["durable"]["steps"]
            names = [n for n in p if n in d]
            print("\n### 비율 durable / performance\n")
            print("| 지표 | " + " | ".join(names) + " |")
            print("|---|" + "---|" * len(names))
            for key, label, _ in cols:
                print(f"| {label} | " + " | ".join(ratio(d[n][key], p[n][key]) for n in names) + " |")
        if res["loss"]:
            print("\n### 유실 시험\n")
            print("| 모드 | 시나리오 | 보냄 | Journal 기록 | DB 고유 | DB 행 | Journal→DB 유실 | 보냄→Journal 차이 | 세대 | 따라잡기(초) |")
            print("|---|---|---|---|---|---|---|---|---|---|")
            for l in res["loss"]:
                print(f"| {l['mode']} | {l['scenario']} | {fmt(l['sent'])} | {fmt(l['journal_records'])} | {fmt(l['db_unique'])} | "
                      f"{fmt(l['db_rows'])} | {fmt(l['journal_records'] - l['db_unique'])} | {fmt(l['sent'] - l['journal_records'])} | "
                      f"{l['generations']} | {l['drain_seconds']} |")


def main(argv):
    out = None
    runs = []
    i = 0
    while i < len(argv):
        if argv[i] == "-o":
            out = argv[i + 1]
            i += 2
            continue
        runs.append(argv[i])
        i += 1
    if not runs:
        print(__doc__, file=sys.stderr)
        return 2
    # jm: e2e(수신 → ClickHouse). jm-recv: 저장을 끈 수신 + Journal만(JM_STORE=0). 있는 것만 낸다.
    results = [c for r in runs for c in (collect(r, "jm"), collect(r, "jm-recv")) if c["modes"]]
    print_tables(results)
    if out:
        with open(out, "w", encoding="utf-8") as f:
            json.dump(results, f, ensure_ascii=False, indent=2)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
