#!/usr/bin/env python3
"""Shinsou 極端 EPUB 壓力測試檔生成器（docs/architecture/0012 §3、§8.3、§8.4）。

用法（Pillow 只裝在虛擬環境）：
  /tmp/shinsou-stress/venv/bin/python -I scripts/stress-epub/stress_epub.py gen   [--out DIR] [--only a,b] [--scale F] [--check]
  /tmp/shinsou-stress/venv/bin/python -I scripts/stress-epub/stress_epub.py check [--out DIR] [--only a,b]

所有輸出只寫到 --out（預設 /tmp/shinsou-stress/out），不進 repo。
"""
import argparse
import json
import os
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # python -I 不含腳本目錄

from common import sha256_file  # noqa: E402

DEFAULT_OUT = "/tmp/shinsou-stress/out"
DEFAULT_JAR = "/tmp/shinsou-stress/tools/epubcheck-5.1.0/epubcheck.jar"
SEED = "shinsou-stress-v1"
GENERATOR_VERSION = 1

BOOKS = ["image-webtoon", "image-resolution", "table-complex", "table-heavy", "image-heavy", "mixed-1gb", "malformed"]


def load_manifest(path):
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    return {"generator": "scripts/stress-epub/stress_epub.py", "generator_version": GENERATOR_VERSION, "seed": SEED, "files": {}}


def save_manifest(out, m):
    with open(os.path.join(out, "manifest.json"), "w", encoding="utf-8") as f:
        json.dump(m, f, ensure_ascii=False, indent=1, sort_keys=False)
    lines = []
    for root, _, files in os.walk(out):
        for fn in sorted(files):
            if fn.endswith(".epub"):
                p = os.path.join(root, fn)
                key = os.path.relpath(p, out)
                # 重用 manifest 內已記錄的雜湊，避免對 GB 級檔案重複計算
                h = m["files"].get(key, {}).get("sha256") or sha256_file(p)
                lines.append((key, h))
    lines.sort()
    with open(os.path.join(out, "SHA256SUMS"), "w") as f:
        f.write("".join(f"{h}  {k}\n" for k, h in lines))


def run_epubcheck(epub, jar, xmx, timeout):
    rep = epub + ".epubcheck.json"
    t0 = time.time()
    try:
        p = subprocess.run(["java", f"-Xmx{xmx}", "-jar", jar, epub, "-j", rep], capture_output=True, text=True, timeout=timeout)
        code = p.returncode
        tail = (p.stdout + p.stderr)[-1500:]
    except subprocess.TimeoutExpired:
        return {"status": "timeout", "seconds": round(time.time() - t0, 1), "timeout_s": timeout}
    res = {"status": "pass" if code == 0 else "fail", "exit_code": code, "seconds": round(time.time() - t0, 1)}
    if os.path.exists(rep):
        try:
            with open(rep, encoding="utf-8") as f:
                j = json.load(f)
            msgs = j.get("messages", [])
            sev = {}
            by_id = {}
            for m in msgs:
                sev[m["severity"]] = sev.get(m["severity"], 0) + 1
                e = by_id.setdefault((m["severity"], m["ID"]), {"severity": m["severity"], "id": m["ID"], "message": m["message"], "count": 0, "example": None})
                e["count"] += 1
                if e["example"] is None and m.get("locations"):
                    loc = m["locations"][0]
                    e["example"] = f'{loc.get("path")}:{loc.get("line")}'
            res["severity_counts"] = sev
            res["messages"] = sorted(by_id.values(), key=lambda e: (e["severity"], e["id"]))[:40]
            res["status"] = "pass" if not sev.get("ERROR") and not sev.get("FATAL") else "fail"
        except Exception as e:  # noqa
            res["report_error"] = str(e)
        os.remove(rep)
    else:
        res["output_tail"] = tail
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["gen", "check"])
    ap.add_argument("--out", default=DEFAULT_OUT)
    ap.add_argument("--only", default="", help="逗號分隔：" + ",".join(BOOKS))
    ap.add_argument("--scale", type=float, default=1.0, help="縮放 image-heavy 的小圖數量，1.0 = 規格")
    ap.add_argument("--target-mb", default="", help="覆寫目標大小，如 image-heavy=200,image-webtoon=100（image-heavy、mixed-1gb 為 MiB；其餘為 MB）")
    ap.add_argument("--check", action="store_true", help="gen 之後立刻跑 EPUBCheck")
    ap.add_argument("--jar", default=DEFAULT_JAR)
    ap.add_argument("--xmx", default="4g")
    ap.add_argument("--timeout", type=int, default=3600, help="EPUBCheck 逾時秒數")
    a = ap.parse_args()
    out = os.path.abspath(a.out)
    os.makedirs(out, exist_ok=True)
    only = [x for x in a.only.split(",") if x] or BOOKS
    targets = {}
    for kv in [x for x in a.target_mb.split(",") if x]:
        k, v = kv.split("=")
        targets[k] = float(v)
    mpath = os.path.join(out, "manifest.json")
    m = load_manifest(mpath)

    import books_img, books_tbl, books_mixed, malformed  # noqa: E402
    builders = {
        "image-webtoon": lambda: books_img.build_webtoon(out, targets.get("image-webtoon", 500)),
        "image-heavy": lambda: books_img.build_heavy(out, targets.get("image-heavy", 1024), scale=a.scale),
        "image-resolution": lambda: books_img.build_resolution(out, targets.get("image-resolution", 200)),
        "table-complex": lambda: books_tbl.build_table_complex(out),
        "table-heavy": lambda: books_tbl.build_table_heavy(out, targets.get("table-heavy", 100)),
        "mixed-1gb": lambda: books_mixed.build_mixed(out, targets.get("mixed-1gb", 1024)),
    }

    def record(rel_name, summary, cases=None):
        e = m["files"].setdefault(rel_name, {})
        e.update(summary)
        if cases is not None:
            e["cases"] = cases
        p = os.path.join(out, rel_name)
        e["sha256"] = sha256_file(p)
        e["bytes"] = os.path.getsize(p)

    if a.cmd == "gen":
        for name in only:
            if name == "malformed":
                t0 = time.time()
                results, cases = malformed.build_malformed(out)
                for r in results:
                    fcases = [c for c in cases if c["file"] == os.path.basename(r["file"])]
                    record(r["file"], r, fcases)
                    m["files"][r["file"]]["epubcheck"] = {"status": "skipped (malformed, expected to fail)"}
                print(f"malformed: {len(results)} files in {time.time() - t0:.1f}s")
                save_manifest(out, m)
                continue
            if name not in builders:
                print("unknown book", name, file=sys.stderr)
                continue
            print(f"[gen] {name} ...", flush=True)
            summary, cases = builders[name]()
            fn = summary["file"]
            m["files"].pop(fn, None)
            record(fn, summary, cases)
            print(f"[gen] {fn}: {summary['bytes'] / 1048576:.1f} MiB, {summary['entries']} entries, {summary['seconds']}s", flush=True)
            save_manifest(out, m)
            if a.check:
                print(f"[check] {fn} ...", flush=True)
                m["files"][fn]["epubcheck"] = run_epubcheck(os.path.join(out, fn), a.jar, a.xmx, a.timeout)
                print("   ", m["files"][fn]["epubcheck"].get("status"), m["files"][fn]["epubcheck"].get("severity_counts"), flush=True)
                save_manifest(out, m)
    else:
        for name in only:
            if name == "malformed":
                continue
            fn = name + ".epub"
            if fn not in m["files"]:
                print("not generated:", fn)
                continue
            print(f"[check] {fn} ...", flush=True)
            m["files"][fn]["epubcheck"] = run_epubcheck(os.path.join(out, fn), a.jar, a.xmx, a.timeout)
            print("   ", m["files"][fn]["epubcheck"].get("status"), m["files"][fn]["epubcheck"].get("severity_counts"), flush=True)
            save_manifest(out, m)
    save_manifest(out, m)


if __name__ == "__main__":
    main()
