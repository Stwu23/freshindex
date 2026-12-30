"""How many of the best BM25 products are worth reranking?

Reads the top 100 that QualityExperiment wrote for the "heldout" queries, which the model
did not see in training. Reports nDCG@10 and one-thread latency for several depths.

    pip install numpy onnxruntime==1.29.0 tokenizers==0.22.2
    python scripts/rerank_depth.py data/esci data/model results/quality/heldout-depth.json
"""

import json
import sys
import time
from multiprocessing import Pool
from pathlib import Path

import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer

DEPTHS = [10, 20, 30, 40, 50, 75, 100]
TIMED_DEPTHS, TIMED_QUERIES = [10, 20, 30, 40, 50], 200
BATCH = 10


def load(model: Path) -> None:
    global session, tokenizer
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    session = ort.InferenceSession(str(model / "model.int8.onnx"), options)
    tokenizer = Tokenizer.from_file(str(model / "tokenizer.json"))  # truncates titles at 128 tokens


def score(query: str, titles: list[str]) -> np.ndarray:
    pairs = tokenizer.encode_batch([(query, t) for t in titles])
    order = np.argsort([len(p.ids) for p in pairs], kind="stable")
    result = np.zeros(len(pairs), np.float32)
    for start in range(0, len(order), BATCH):
        rows = order[start : start + BATCH]
        ids, mask, types = np.zeros((3, len(rows), len(pairs[rows[-1]].ids)), np.int64)
        for i, row in enumerate(rows):
            n = len(pairs[row].ids)
            ids[i, :n], mask[i, :n], types[i, :n] = pairs[row].ids, 1, pairs[row].type_ids
        result[rows] = session.run(None, {"input_ids": ids, "attention_mask": mask, "token_type_ids": types})[0][:, 0]
    return result


def scores_by_depth(job: tuple[str, list[str]]) -> dict[int, np.ndarray]:
    # INT8 scores depend on the batch, so each depth is scored on its own.
    return {d: score(job[0], job[1][:d]) for d in DEPTHS}


def ndcg10(products: list[str], gains: dict[str, float]) -> float:
    weights = 1 / np.log2(np.arange(2, 12))
    ideal = sum(g * w for g, w in zip(sorted(gains.values(), reverse=True), weights))
    return sum(gains.get(p, 0) * w for p, w in zip(products, weights)) / ideal if ideal else 0


def main() -> None:
    data, model, out = map(Path, sys.argv[1:])
    rows = lambda name: [line.rstrip("\n").split("\t") for line in open(data / name, encoding="utf-8")]
    titles, queries = dict(rows("products.tsv")), dict(rows("heldout-queries.tsv"))
    gains, found = {q: {} for q in queries}, {q: [] for q in queries}
    for query, product, gain in rows("heldout-judgments.tsv"):
        gains[query][product] = float(gain)
    for query, product, _ in rows("heldout-freshindex.run"):
        found[query].append(product)

    load(model)
    rng = np.random.default_rng(0)
    sample = [q for q in rng.permutation(list(queries)) if len(found[q]) == 100][:TIMED_QUERIES]
    latency = {}
    for depth in TIMED_DEPTHS:
        ms = []
        for query in sample[:20] + sample:  # the first 20 only warm up
            start = time.perf_counter()
            score(queries[query], [titles[p] for p in found[query][:depth]])
            ms.append((time.perf_counter() - start) * 1000)
        latency[depth] = {f"one_thread_ms_p{p}": round(float(np.percentile(ms[20:], p)), 1) for p in (50, 99)}

    ids = [q for q in queries if found[q]]
    with Pool(initializer=load, initargs=(model,)) as pool:
        scores = dict(zip(ids, pool.map(scores_by_depth, [(queries[q], [titles[p] for p in found[q]]) for q in ids], 16)))
    base = np.array([ndcg10(found[q], gains[q]) for q in queries])
    report = {"queries": len(queries), "bm25_ndcg10": round(base.mean(), 4), "depths": []}
    for depth in DEPTHS:
        values = []
        for q in queries:
            order = np.argsort(-scores[q][depth], kind="stable") if q in scores else []
            values.append(ndcg10([found[q][i] for i in order] + found[q][depth:], gains[q]))
        gain = np.array(values) - base
        means = [rng.choice(gain, len(gain)).mean() for _ in range(2000)]
        report["depths"].append({"depth": depth, "ndcg10": round(np.mean(values), 4), "gain": round(gain.mean(), 4),
                                 "gain_ci95": [round(np.percentile(means, p), 4) for p in (2.5, 97.5)], **latency.get(depth, {})})
        print(report["depths"][-1], flush=True)
    out.write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
