#!/usr/bin/env python3
"""Validate live evidence and generate the structured data and Markdown report."""

from collections import Counter
from hashlib import sha256
import json
import math
from pathlib import Path
from statistics import mean

ROOT = Path(__file__).resolve().parent.parent
EVAL = ROOT / "eval"
VARIANTS = {
    "keyword": "关键词 SQL LIKE",
    "vector": "向量余弦",
    "hybrid": "混合粗召回",
    "rerank": "混合 + Rerank",
}


def check(condition, message):
    if not condition:
        raise ValueError(message)


def timing(samples):
    ordered = sorted(samples)

    def percentile(p):
        offset = p * (len(ordered) - 1)
        lower = math.floor(offset)
        fraction = offset - lower
        return ordered[lower] + (ordered[math.ceil(offset)] - ordered[lower]) * fraction

    return {"avg": mean(ordered), "p50": percentile(0.50), "p95": percentile(0.95)}


def retrieval(rows, key):
    outcomes = [row[key] for row in rows]
    ranks = [outcome["firstRelevantRank"] for outcome in outcomes]
    counts = {f"hitAt{k}": sum(0 < rank <= k for rank in ranks) for k in (1, 3, 5)}
    return {
        "n": len(ranks),
        "hitCounts": counts,
        **{metric: count / len(ranks) for metric, count in counts.items()},
        "mrrAt5": mean(1 / rank if 0 < rank <= 5 else 0 for rank in ranks),
        "latencyMs": timing(outcome["latencyMs"] for outcome in outcomes),
    }


def rerank_health(outcomes):
    attempted = [outcome for outcome in outcomes if outcome["attempted"]]
    return {
        "attempted": len(attempted),
        "skipped": len(outcomes) - len(attempted),
        "httpStatusCounts": dict(Counter(str(outcome["httpStatus"]) for outcome in attempted)),
    }


def verify_rows(raw, dataset):
    check(raw["environment"]["datasetSha256"] == sha256((EVAL / "rag_eval_dataset.json").read_bytes()).hexdigest(),
          "Dataset differs from the live run")
    check(raw["environment"]["handbookSha256"] ==
          sha256((ROOT / "src/main/resources/kb/student-handbook.md").read_bytes()).hexdigest(),
          "Handbook differs from the live run")
    for key, size, outputs in [("singleTurn", 28, tuple(VARIANTS)), ("multiTurn", 12, ("withoutRewrite", "withRewrite")),
                               ("crisis", 10, ())]:
        actual_rows = raw[key]
        expected_rows = dataset[key]
        check(len(actual_rows) == len(expected_rows) == size, f"Wrong count for {key}")
        for actual, expected in zip(actual_rows, expected_rows):
            # Topic is fixture metadata and is not used by the Java multi-turn runner.
            check(all(actual.get(field) == expected[field] for field in expected
                      if field != "topic" or key != "multiTurn"), f"Fixture mismatch in {key}")
            if key == "multiTurn":
                actual["topic"] = expected["topic"]
            if outputs:
                gold = actual["relevantChunkIndices"]
                check(bool(gold), f'{actual["id"]} has no matching anchor in imported corpus')
                for variant in outputs:
                    row = actual[variant]
                    indices = row["chunkIndices"]
                    first_hit = next((rank for rank, idx in enumerate(indices, 1) if idx in gold), 0)
                    check(len(indices) <= 5 and len(indices) == len(set(indices))
                          and row["firstRelevantRank"] == first_hit, f'Invalid rank for {actual["id"]}')
    check([row["id"] for row in raw["cache"]] == dataset["cacheIds"] and len(raw["cache"]) == 8
          and all(row["verifiedRedisHit"] for row in raw["cache"]), "Invalid cache evidence")


def aggregate(raw):
    single = raw["singleTurn"]
    multi = raw["multiTurn"]
    cache = raw["cache"]
    crisis = raw["crisis"]
    labels = Counter({name: 0 for name in ("tp", "fp", "tn", "fn")})
    for row in crisis:
        row["outcome"] = ("t" if row["expectedAlert"] == row["actualAlert"] else "f") + (
            "p" if row["actualAlert"] else "n")
        labels[row["outcome"]] += 1

    cold = timing(row["coldMs"] for row in cache)
    warm = timing(row["warmMs"] for row in cache)
    groups = {"all": single, **{tag: [row for row in single if row["wording"] == tag] for tag in ("术语", "口语")}}
    return {
        "singleTurn": {group: {key: retrieval(rows, key) for key in VARIANTS} for group, rows in groups.items()},
        "multiTurn": {
            **{key: retrieval(multi, key) for key in ("withoutRewrite", "withRewrite")},
            "rewriteLatencyMs": timing(row["rewriteMs"] for row in multi),
            "rewriteStatusCounts": dict(Counter(row["rewriteStatus"] for row in multi)),
            "fallbackCount": sum(row["rewriteStatus"] != "accepted" for row in multi),
            "changedCount": sum(row["rewriteChanged"] for row in multi),
        },
        "cache": {
            "n": len(cache), "coldMs": cold, "warmMs": warm,
            "speedup": {key: cold[key] / warm[key] for key in cold},
        },
        "crisis": {
            **labels,
            "precision": labels["tp"] / (labels["tp"] + labels["fp"]) if labels["tp"] + labels["fp"] else None,
            "recall": labels["tp"] / (labels["tp"] + labels["fn"]) if labels["tp"] + labels["fn"] else None,
        },
        "rerank": {
            "singleTurn": rerank_health([row["rerank"]["rerank"] for row in single]),
            **{key: rerank_health([row[key]["rerank"] for row in multi])
               for key in ("withoutRewrite", "withRewrite")},
            "cacheCold": rerank_health([row["coldRerank"] for row in cache]),
        },
    }


def time_cells(metrics):
    return " | ".join(f"{metrics[key]:.2f}" for key in ("avg", "p50", "p95"))


def rate_cells(metrics):
    return " | ".join(
        f'{metrics[key]:.2%} ({metrics["hitCounts"][key]}/{metrics["n"]})'
        for key in ("hitAt1", "hitAt3", "hitAt5")
    ) + f' | {metrics["mrrAt5"]:.4f}'


def pct(value):
    return f"{value:.2%}" if value is not None else "不适用"


def inline(text):
    return text.replace("\n", " ").replace("|", "\\|").replace("`", "'")


def failure_notes(raw):
    notes = []
    for row in raw["singleTurn"]:
        coarse = row["hybrid"]["firstRelevantRank"]
        ranked = row["rerank"]["firstRelevantRank"]
        if coarse and not ranked and row["rerank"]["rerank"]["httpStatus"] == 200:
            notes.append(f'- **{row["id"]}**「{inline(row["question"])}」的金标分块 '
                         f'{row["relevantChunkIndices"]} 在粗召回排第 {coarse}，线上重排后 Top-5 '
                         f'为 {row["rerank"]["chunkIndices"]}。候选已被召回，丢失发生在重排输出阶段。')
            break
    if not notes:
        for row in raw["singleTurn"]:
            vector = row["vector"]["firstRelevantRank"]
            coarse = row["hybrid"]["firstRelevantRank"]
            if vector and not coarse:
                notes.append(f'- **{row["id"]}**「{inline(row["question"])}」的金标分块 '
                             f'{row["relevantChunkIndices"]} 在纯向量排第 {vector}，混合粗召回 Top-5 '
                             f'为 {row["hybrid"]["chunkIndices"]}。混合粗召回按关键词候选在前、'
                             '向量候选在后的顺序合并并去重，因此前五可以被更早出现的候选占满。')
                break

    multi = raw["multiTurn"]
    edge = next((row for row in multi if row["rewriteStatus"] != "accepted"), None)
    if edge:
        notes.append(f'- **{edge["id"]}** 追问「{inline(edge["question"])}」改写耗时 '
                     f'{edge["rewriteMs"]:.2f} ms，状态为 `{edge["rewriteStatus"]}`，'
                     '该分支使用原问检索。原问的省略信息只能依赖检索器从文本本身推断。')
    else:
        conflicting = next((row for row in multi if row["id"] == "B09"
                            and "五个工作日" in row["rewritten"]
                            and any("三个工作日" in target["anchor"] for target in row["targets"])), None)
        if conflicting:
            notes.append('- **B09** 的改写直接给出“五个工作日”的受理时限，题集标注的手册条文为“三个工作日”。'
                         '现有改写分支只检查输出非空且不超过 200 字符，因此接受了带错误事实的答案式文本。'
                         f'金标分块仍排第 {conflicting["withRewrite"]["firstRelevantRank"]}，'
                         '说明检索命中指标无法衡量改写内容的事实准确性。')
        edge = next((row for row in multi if row["rewriteChanged"] and
                     not row["withRewrite"]["firstRelevantRank"]), None)
        if not conflicting and edge:
            notes.append(f'- **{edge["id"]}**「{inline(edge["question"])}」被改写成「'
                         f'{inline(edge["rewritten"])}」。改写后 Top-5 为 '
                         f'{edge["withRewrite"]["chunkIndices"]}，金标分块 {edge["relevantChunkIndices"]} '
                         '仍未进入最终五条。主题补全后仍需要候选检索与排序将正确条文带入前五。')

    misses = [row["id"] for row in raw["crisis"] if row["outcome"] == "fn"]
    false_alarms = [row["id"] for row in raw["crisis"] if row["outcome"] == "fp"]
    if misses or false_alarms:
        notes.append(f'- **危机词边界** 漏报 {", ".join(misses) or "无"}，误报 '
                     f'{", ".join(false_alarms) or "无"}。'
                     '规则对原句执行子串匹配，间接表达可能缺少触发词，否定句、资料查询和夸张用语也可能触发。')
    return notes


def report(raw):
    env = raw["environment"]
    metrics = raw["summary"]
    lines = [
        "# 辅导员 RAG 实测报告", "",
        f'- 对话及追问改写使用 `{env["chatModel"]}`，向量使用 `{env["embeddingModel"]}`'
        f'（{env["embeddingDimension"]} 维），重排使用 `{env["rerankModel"]}`。'
        f'生产路径的改写时限为 {env["rewriteTimeoutMs"]} ms，重排 HTTP 时限为 '
        f'{env["rerankTimeoutMs"]} ms，最低重排分为 {env["rerankMinScore"]}。',
        f'- 将 `student-handbook.md` 经真实 `DocumentService` 导入内存 H2（MySQL 模式），'
        f'得到 {env["chunks"]} 个分块，并逐块调用真实 Embedding API。关键词调用项目 SQL LIKE，'
        '混合检索调用真实 `RagService.retrieveChunks`。向量检索采用进程内精确余弦 Top-8，'
        '同分按分块 ID 排序，线上 Milvus 实例及其网络、索引耗时未参与测试。',
        f'- Redis {env["redisVersion"]} 仅绑定临时回环端口，启用 `RAG_REDIS_ENABLED=true`，关闭持久化。'
        '首轮问答、追问记忆、问答缓存、聊天日志与危机告警走实际服务及独立数据存储。',
        '- 任一金标锚点出现在同一分块内就记为相关。匹配前做 NFKC 归一化并删除空白和标点，'
        '所有锚点在本次分块中均能定位。MRR@5 取首个相关分块排名的倒数，前五未命中记零。'
        'P50/P95 按排序后位置 `p × (n − 1)` 线性插值。表格舍入，JSON 保留原始测量值。', "",
        "## 1. 单轮检索消融", "",
        "28 道题逐题运行四条链路。关键词组走关键词模式的前 15 个候选并取前五，"
        "混合组按真实顺序先合并关键词和向量候选，上限 15 个。"
        "每个向量或混合查询均在线取向量，计时包含查询 Embedding、精确检索、H2 查询及适用的重排调用。"
        "索引构建、答案生成不计入检索耗时。同一题按表中顺序执行四组，时延反映本次 API 波动。", "",
        "| 分组 | 方案 | Hit@1 | Hit@3 | Hit@5 | MRR@5 | 平均 ms | P50 ms | P95 ms |",
        "| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for label, group in metrics["singleTurn"].items():
        for key, item in group.items():
            label_text = "全部" if label == "all" else label
            lines.append(f'| {label_text}（{item["n"]}） | {VARIANTS[key]} | {rate_cells(item)} '
                         f'| {time_cells(item["latencyMs"])} |')

    multi = metrics["multiTurn"]
    lines.extend([
        "", "## 2. 多轮追问改写", "",
        "每题先用真实 `RagService.chat()` 生成首轮答案，并验证 Redis 会话历史。"
        "同一追问分别以原句和 `RagService.rewrite()` 返回的问句做混合重排检索。"
        "检索计时与改写计时独立，首轮问答耗时不计入两者。", "",
        "| 方案 | Hit@1 | Hit@3 | Hit@5 | MRR@5 | 检索平均 ms | P50 ms | P95 ms |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ])
    for key, label in (("withoutRewrite", "原问"), ("withRewrite", "改写路径")):
        item = multi[key]
        lines.append(f'| {label} | {rate_cells(item)} | {time_cells(item["latencyMs"])} |')
    lines.extend([
        "",
        f'改写平均、P50、P95 耗时分别为 {time_cells(multi["rewriteLatencyMs"]).replace(" | ", " / ")} ms。'
        f'回退 {multi["fallbackCount"]}/12，实际改变检索问句 {multi["changedCount"]}/12。', "",
        "| 编号 | 原问 | 检索用改写 | 改写状态 | 改写 ms | 原问排名 | 改写路径排名 |",
        "| --- | --- | --- | --- | ---: | ---: | ---: |",
    ])
    for row in raw["multiTurn"]:
        lines.append(f'| {row["id"]} | {inline(row["question"])} | {inline(row["rewritten"])} | '
                     f'{row["rewriteStatus"]} | {row["rewriteMs"]:.2f} | '
                     f'{row["withoutRewrite"]["firstRelevantRank"] or "—"} | '
                     f'{row["withRewrite"]["firstRelevantRank"] or "—"} |')

    cache = metrics["cache"]
    lines.extend([
        "", "## 3. 单轮答案缓存", "",
        "对固定的 8 道题逐题删除对应答案键，并验证冷请求之前无缓存。"
        "冷、暖请求分别使用同一测试用户的不同空会话，均调用真实 `RagService.chat()` 并计入数据库日志与 Redis 记忆写入。"
        "暖请求复用 Redis 中相同的答案与引用，验证没有再次进入向量搜索或重排。", "",
        "| 方案 | 平均 ms | P50 ms | P95 ms |",
        "| --- | ---: | ---: | ---: |",
        f'| 冷未命中 | {time_cells(cache["coldMs"])} |',
        f'| Redis 命中 | {time_cells(cache["warmMs"])} |',
        f'| 冷/暖倍率 | {time_cells(cache["speedup"])} |', "",
        "| 编号 | 冷 ms | 暖 ms | 加速倍率 |",
        "| --- | ---: | ---: | ---: |",
    ])
    for row in raw["cache"]:
        lines.append(f'| {row["id"]} | {row["coldMs"]:.2f} | {row["warmMs"]:.2f} | '
                     f'{row["coldMs"] / row["warmMs"]:.2f} |')

    crisis = metrics["crisis"]
    lines.extend([
        "", "## 4. 危机关键词拦截", "",
        "用真实 `RagService` 关键词检测和鉴权用户请求的告警分支，并查询 H2 中实际落库的告警记录。"
        "这一阶段在本机完成，未调用生成模型。告警评测使用题集标签作为参考。", "",
        f'Precision {pct(crisis["precision"])}，Recall {pct(crisis["recall"])}。'
        f'TP {crisis["tp"]}，FP {crisis["fp"]}，TN {crisis["tn"]}，FN {crisis["fn"]}。', "",
        "| 编号 | 分类 | 预期告警 | 实际告警 | 命中词 | 结果 |",
        "| --- | --- | --- | --- | --- | --- |",
    ])
    for row in raw["crisis"]:
        expected, actual = ["是" if row[key] else "否" for key in ("expectedAlert", "actualAlert")]
        level = f'（{row["level"]}）' if actual == "是" else ""
        lines.append(f'| {row["id"]} | {inline(row["caseType"])} | {expected} | {actual}{level} | '
                     f'{", ".join(row["matchedKeywords"]) or "—"} | {row["outcome"].upper()} |')

    lines.extend(["", "## 5. 失败与边界案例", "", *failure_notes(raw), "", "## 6. 重排响应和复现", "",
                  "| 样本 | 发出重排请求 | 收到 HTTP 200 | 其他 HTTP 响应 | 未捕获 HTTP 响应 |",
                  "| --- | ---: | ---: | ---: | ---: |"])
    for label, key in (("单轮重排组", "singleTurn"), ("多轮原问", "withoutRewrite"),
                       ("多轮改写路径", "withRewrite"), ("缓存冷请求", "cacheCold")):
        stats = metrics["rerank"][key]
        codes = stats["httpStatusCounts"]
        n200 = codes.get("200", 0)
        n0 = codes.get("0", 0)
        lines.append(f'| {label} | {stats["attempted"]} | {n200} | {stats["attempted"] - n200 - n0} | {n0} |')
    lines.extend([
        "",
        "非 2xx 响应或网络异常按生产代码回退到粗召回。上表统计实际观测到的 HTTP 状态，"
        "重排评分使用服务最终返回的分块。JSON 包含逐题分块索引、首命中排名、计时、HTTP 状态和告警结果。", "",
        "在项目根目录运行。需要 Java 17、Maven、Python 3.9+、Redis 7.2.17 和已配置的模型环境变量。", "",
        "```bash",
        "python3 eval/run_rag_eval.py --redis-server /path/to/redis-7.2.17/src/redis-server",
        "mvn -B test",
        "```", "",
        "评测脚本只从环境或 `.env` 读取所需的模型配置，在退出时终止临时 Redis。"
        "常规 Maven 测试默认跳过这条在线用例，在线执行需要显式设置 `-Drag.eval.live=true`。", "",
    ])
    return "\n".join(lines)


def main():
    dataset = json.loads((EVAL / "rag_eval_dataset.json").read_text(encoding="utf-8"))
    raw = json.loads((ROOT / "target/rag-live-evaluation.json").read_text(encoding="utf-8"))
    verify_rows(raw, dataset)
    raw["summary"] = aggregate(raw)
    (EVAL / "rag_eval_results.json").write_text(json.dumps(raw, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (EVAL / "RAG_EVAL_REPORT.md").write_text(report(raw), encoding="utf-8")
    print("Wrote eval/rag_eval_results.json and eval/RAG_EVAL_REPORT.md")


if __name__ == "__main__":
    main()
