"""
run_eval.py — 批量跑评测集，落盘报告与指标。
用法: python run_eval.py [--base-url http://localhost:8080] [--out eval/results]
"""
import argparse
import json
import time
from pathlib import Path

import urllib.request


def call_research(base_url: str, question: str, timeout: int = 180) -> dict:
    req = urllib.request.Request(
        f"{base_url}/api/research/run",
        data=json.dumps({"question": question}).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def check_structure(report: dict) -> dict:
    """程序化结构校验：任务完成率的判定依据。"""
    issues = []
    if not report:
        return {"complete": False, "issues": ["report 为空"]}
    if not report.get("summary"):
        issues.append("缺摘要")
    sections = report.get("sections") or []
    if not sections:
        issues.append("无章节")
    for s in sections:
        if not s.get("content"):
            issues.append(f"章节 {s.get('subQuestionId')} 无正文")
    citations = report.get("citations") or []
    if not citations:
        issues.append("无引用列表")
    return {"complete": len(issues) == 0, "issues": issues}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://localhost:8080")
    ap.add_argument("--eval-set", default=str(Path(__file__).parent / "eval-set.json"))
    ap.add_argument("--out", default=str(Path(__file__).parent / "results"))
    args = ap.parse_args()

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)

    questions = json.loads(Path(args.eval_set).read_text(encoding="utf-8"))
    summary_rows = []

    for item in questions:
        qid, question = item["id"], item["question"]
        print(f"[{qid}] {question[:40]}...")
        start = time.time()
        record = {"id": qid, "difficulty": item["difficulty"], "question": question}
        try:
            resp = call_research(args.base_url, question)
            record["latency_s"] = round(time.time() - start, 2)
            record["iteration"] = resp.get("iteration")
            record["report"] = resp.get("report")
            record["structure"] = check_structure(resp.get("report") or {})
        except Exception as e:
            record["latency_s"] = round(time.time() - start, 2)
            record["error"] = str(e)
            record["structure"] = {"complete": False, "issues": [f"调用失败: {e}"]}
        (out_dir / f"{qid}.json").write_text(
            json.dumps(record, ensure_ascii=False, indent=2), encoding="utf-8")
        summary_rows.append({
            "id": qid,
            "difficulty": item["difficulty"],
            "latency_s": record["latency_s"],
            "iteration": record.get("iteration"),
            "complete": record["structure"]["complete"],
            "issues": "; ".join(record["structure"]["issues"]),
        })
        print(f"    -> {record['latency_s']}s, complete={record['structure']['complete']}")

    (out_dir / "_summary.json").write_text(
        json.dumps(summary_rows, ensure_ascii=False, indent=2), encoding="utf-8")
    done = sum(1 for r in summary_rows if r["complete"])
    lat = sorted(r["latency_s"] for r in summary_rows)
    p95 = lat[int(len(lat) * 0.95) - 1] if lat else 0
    print(f"\n任务完成率: {done}/{len(summary_rows)} = {done/len(summary_rows)*100:.1f}%")
    print(f"P95 延迟: {p95}s")


if __name__ == "__main__":
    main()
