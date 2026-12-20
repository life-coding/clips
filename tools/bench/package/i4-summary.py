#!/usr/bin/env python3
"""I4 엔진 최종 비교 — run-bench.sh 결과 폴더에서 리포트용 숫자를 뽑는다(파이썬 3 표준 라이브러리만).

  python3 i4-summary.py <결과 폴더 .../results/<시각>/r1> [-o summary.json]

bench report(D3 Q1~Q12·적재·자원)와 bench catalog report(질의 목록 행렬)가 못 읽는 것을 읽는다:
  d1s/<저장소>/{max,steady}.{result,watch}.json  저장 경로별 수신(I4)
  d3/<엔진>/<기간>d.catalog.csv                   질의 목록 — cold(w1) / warm 줄을 나눠 p50·p95
  d3/<엔진>/<기간>d.screens.jsonl                 화면 불러오기 — cold(round 1) / warm(2~) 화면별 시간
출력은 JSON(리포트 표의 원자료)과 표준출력의 짧은 표다. 숫자를 고치지 않고 모아 계산만 한다.
"""
import csv
import glob
import json
import os
import statistics
import sys


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def pct(values, q):
    """가까운 순위 백분위(값이 적을 때 보간하지 않는다)."""
    if not values:
        return None
    s = sorted(values)
    k = max(0, min(len(s) - 1, int(round(q / 100 * len(s) + 0.5)) - 1))
    return s[k]


def series(watch, target, name, stat):
    try:
        return watch["targets"][target]["series"][name][stat]
    except KeyError:
        return None


def proc(watch, name, metric, stat):
    try:
        return watch["procs"][name][metric][stat]
    except KeyError:
        return None


def summed(watch, name, metric, stat):
    try:
        return watch["sums"][name][metric][stat]
    except KeyError:
        return None


def d1s(run):
    out = {}
    for store_dir in sorted(glob.glob(os.path.join(run, "d1s", "*"))):
        store = os.path.basename(store_dir)
        row = {}
        for step in ("max", "steady"):
            res = os.path.join(store_dir, f"{step}.result.json")
            wat = os.path.join(store_dir, f"{step}.watch.json")
            if not os.path.exists(res):
                continue
            r = load(res)
            w = load(wat) if os.path.exists(wat) else {}
            total = r["seconds"] + r["drain_seconds"]
            stored = r["stored"] - r["stored_before"]
            row[step] = {
                "sent": r["sent"],
                "stored": stored,
                "loss": (r["sent"] - stored) / r["sent"] if r["sent"] else None,
                "send_seconds": r["seconds"],
                "drain_seconds": r["drain_seconds"],
                "send_eps": r["sent"] / r["seconds"] if r["seconds"] else None,
                "sustained_eps": stored / total if total else None,
                "target_eps": r["target_eps"],
                "send_errors": r.get("send_errors"),
                "journal_bytes": r.get("journal_bytes"),
                "journal_append_p99_ms_median": series(w, "ingest", "latency.journal_append_p99_ms", "median"),
                "journal_append_p99_ms_max": series(w, "ingest", "latency.journal_append_p99_ms", "max"),
                "store_insert_p99_ms_median": series(w, "ingest", "latency.store_insert_p99_ms", "median"),
                "ingest_cpu_median": proc(w, "ingest", "cpu_percent", "median"),
                "ingest_rss_max_mib": (proc(w, "ingest", "rss_bytes", "max") or 0) / 2**20,
                "store_cpu_median": proc(w, "store", "cpu_percent", "median"),
                "store_rss_max_mib": (proc(w, "store", "rss_bytes", "max") or 0) / 2**20,
                "cost_cpu_median": summed(w, "storecost", "cpu_percent", "median"),
                "cost_rss_max_mib": (summed(w, "storecost", "rss_bytes", "max") or 0) / 2**20,
                "disk_write_mbs_mean": (w.get("disk") or {}).get("write_mb_per_sec", {}).get("mean"),
                "disk_write_iops_mean": (w.get("disk") or {}).get("write_iops", {}).get("mean"),
            }
        out[store] = row
    return out


def num(v):
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def catalog(run):
    """시나리오·변형마다 cold(w1, cache=cold) 한 값과 warm p50·p95(screen 줄의 client_ms), 결과(건수·행), 오류."""
    out = {}
    for path in sorted(glob.glob(os.path.join(run, "d3", "*", "*d.catalog.csv"))):
        eng = os.path.basename(os.path.dirname(path))
        span = os.path.basename(path).split(".")[0]
        rows = {}
        # 오류 칸은 run-catalog.sh가 바이트 길이로 잘라 UTF-8 글자가 깨질 수 있다 — 바꿔 읽는다.
        with open(path, encoding="utf-8", errors="replace") as f:
            for r in csv.DictReader(f):
                if r["part"] != "screen":
                    continue
                key = (r["scenario"], r["variant"])
                d = rows.setdefault(key, {"cold": [], "warm": [], "count": None, "rows": None, "errors": set(), "empty": False})
                ms = num(r["client_ms"])
                if r["error"]:
                    d["errors"].add(r["error"][:120])
                elif ms is not None:
                    (d["cold"] if r["cache"] == "cold" else d["warm"]).append(ms)
                if r["count"]:
                    d["count"] = num(r["count"])
                if r["rows"]:
                    d["rows"] = num(r["rows"])
                if r["empty"] == "yes":
                    d["empty"] = True
        out.setdefault(eng, {})[span] = {
            f"{s}|{v}": {
                "cold_ms": d["cold"][0] if d["cold"] else None,
                "warm_p50": pct(d["warm"], 50),
                "warm_p95": pct(d["warm"], 95),
                "warm_n": len(d["warm"]),
                "count": d["count"],
                "rows": d["rows"],
                "empty": d["empty"],
                "errors": sorted(d["errors"]),
            }
            for (s, v), d in rows.items()
        }
    return out


def screens(run):
    """화면·보기마다 cold(1회차)와 warm(2회차~) 가운데 값, 위젯 수·실패·빈 결과."""
    out = {}
    for path in sorted(glob.glob(os.path.join(run, "d3", "*", "*d.screens.jsonl"))):
        eng = os.path.basename(os.path.dirname(path))
        span = os.path.basename(path).split(".")[0]
        views = {}
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                x = json.loads(line)
                v = views.setdefault(f"{x['board']}|{x['view']}", {"cold": None, "warm": [], "widgets": x["widgets"], "failed": 0, "empty": 0, "queries": x["queries"]})
                if x["round"] == 1:
                    v["cold"] = x["ms"]
                else:
                    v["warm"].append(x["ms"])
                v["failed"] = max(v["failed"], x["failed"])
                v["empty"] = max(v["empty"], x["empty"])
        out.setdefault(eng, {})[span] = {
            k: {"cold_ms": v["cold"], "warm_median_ms": statistics.median(v["warm"]) if v["warm"] else None, "widgets": v["widgets"],
                "failed": v["failed"], "empty": v["empty"], "queries": v["queries"]}
            for k, v in views.items()
        }
    return out


def main():
    run = sys.argv[1]
    out_path = sys.argv[3] if len(sys.argv) > 3 and sys.argv[2] == "-o" else None
    result = {"run": run, "d1s": d1s(run), "catalog": catalog(run), "screens": screens(run)}
    if out_path:
        with open(out_path, "w", encoding="utf-8") as f:
            json.dump(result, f, ensure_ascii=False, indent=1)
    for store, row in result["d1s"].items():
        for step, x in row.items():
            print(f"d1s {store:10s} {step:6s} sent {x['sent']:>9} sustained {x['sustained_eps'] or 0:>8.0f} eps  loss {x['loss']:.4%}  "
                  f"journal p99 med {x['journal_append_p99_ms_median']} ms  cost cpu {x['cost_cpu_median']} rss {x['cost_rss_max_mib']:.0f} MiB")
    for eng, spans in result["screens"].items():
        for span, views in spans.items():
            cold = [v["cold_ms"] for v in views.values() if v["cold_ms"] is not None]
            warm = [v["warm_median_ms"] for v in views.values() if v["warm_median_ms"] is not None]
            print(f"screens {eng:10s} {span} views {len(views)} cold median {statistics.median(cold) if cold else None} warm median {statistics.median(warm) if warm else None}")


if __name__ == "__main__":
    main()
