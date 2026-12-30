# FreshIndex

A product search service in Java that aims to stay correct while prices and stock
keep changing, and to keep every confirmed update through a crash.

**Status: in progress.** Stage 2 is done: durable, versioned updates and BM25 search over
1.2 million products in files, measured under load. A small ranking model can reorder the best results.
Live update streams come next.

## Search quality

All 1,215,854 English products of Amazon's ESCI dataset, titles only, and the 8,956 English test
queries of its reduced version.

| Engine | nDCG@10 | FreshIndex minus this (95% CI) | Recall@100 | p50 | p99 |
|---|---|---|---|---|---|
| **FreshIndex** | **0.2640** | | 0.4787 | 1.7 ms | 8.5 ms |
| Lucene, same words | 0.2627 | +0.0014 (0.0009 to 0.0018) | 0.4786 | 0.24 ms | 1.4 ms |
| Lucene, EnglishAnalyzer | 0.2617 | +0.0023 (0.0008 to 0.0039) | 0.4795 | 0.21 ms | 1.2 ms |
| Lucene, StandardAnalyzer | 0.2402 | +0.0238 (0.0215 to 0.0262) | 0.4414 | 0.21 ms | 1.3 ms |

- **The target was to be within 0.02 of Lucene.** Both use BM25 with the same parameters, so equal
  quality is the expected result, not an improvement. With short titles every score agrees with
  Lucene's (`SearcherTest`). A one-off check, not in this repository, traced the small gap to "same
  words" to products with equal scores: FreshIndex orders them by id, Lucene by position. With the
  same rule the gap disappeared. It may also explain part of the gap to EnglishAnalyzer.
- **StandardAnalyzer keeps plurals apart.** That accounts for most of its gap.
- **FreshIndex is about seven times slower than Lucene here.** It scores every matching product, while
  Lucene skips those that cannot reach the top 10. The times are for one thread, the top 10
  and 1,000 of the queries, inside one process without updates or HTTP. They are not a load test.
- **The absolute numbers are low** because most products have no judgment and count as irrelevant.
  Use them only to compare engines.
- The rule for plurals was chosen on 2,000 training queries: 0.2482 without a rule, 0.2713 with
  Harman's, 0.2731 with the one used. The last two are too close to call. `dev-none`
  and `dev-harman` used a switch that was later removed.

Raw files are in [`results/quality`](results/quality). The table is from a Windows laptop. On a 4-core
Linux cloud machine every quality number was the same; p50 and p99 were 3.4 and 13.1 ms, against 0.32 and 2.0 ms
for EnglishAnalyzer.

## Reranking with a model

With `rerank=true`, a small model puts the best 20 BM25 products in a new order. It is the 2-layer student from
[product-search-ranking](https://github.com/Stwu23/product-search-ranking), with 8-bit weights, reading titles only.

| Test queries, Linux | nDCG@10 | One-thread p50 | p99 |
|---|---|---|---|
| BM25 | 0.2640 | 2.2 ms | 12 ms |
| BM25, then the model | **0.2811** | 25 ms | 48 ms |

The gain is 0.0171 (95% CI 0.0145 to 0.0199). The conditions are those of the table above.

**Why 20.** Measured on 2,000 queries that were kept out of the model's training
([`heldout-depth.json`](results/quality/heldout-depth.json)):

| Products reranked | 10 | 20 | 30 | 40 | 50 | 100 |
|---|---|---|---|---|---|---|
| Gain in nDCG@10 | 0.0076 | **0.0159** | 0.0149 | 0.0156 | 0.0139 | 0.0083 |
| One-thread p50 | 15 ms | 25 ms | 35 ms | 44 ms | 51 ms | – |

More products cost more time and gained nothing measurable. Unjudged products count as irrelevant and become more
common further down, so part of the drop at 100 may come from the metric.

**Under load.** The same setup as in [Load](#load), with 2,000 updates a second and every search asking for the model:

| Searches/s | Reranked | Search p50 | Search p99 | Refused | Failed |
|---|---|---|---|---|---|
| 20 | 100% | 28 ms | 51 ms | 0 | 0 |
| 50 | 98% | 27 ms | 52 ms | 0 | 0 |
| 100 | 63% | 23 ms | 53 ms | 0 | 0 |
| 200 | 33% | 13 ms | 55 ms | 0 | 0 |
| 400 | 8% | 16 ms | 53 ms | 0.04% | 0 |
| 800 | 0.03% | 54 ms | 72 ms | 24% | 0 |

- **A busy server reranks less instead of answering later.** It skips the model when another search is waiting, or
  when all but one of the search places are already reranking. The reply says `"reranked": false` and has the BM25 order.
- **So the quality gain needs spare processors.** This 4-core machine, which also runs the client, manages about 65 reranked
  searches a second.
- **The tokenizer** is written in Java. On all 1,215,854 titles it gave the same tokens as Hugging Face's `tokenizers`.
  They can differ on rare characters that newer Unicode versions classify differently, and on text like `[SEP]`, which is
  plain text here. This was a one-off check; the tests cover the rules and the scores published with the model.

## Searches during updates

One million searches ran while products were updated, written to files and merged. Each had to list
all 100 products exactly once, with title, price and stock from one version, and nothing older than
what had been confirmed before the search began.

| Search reads | Searches | With any error |
|---|---|---|
| One snapshot (default) | 1,000,000 | **0** |
| Whatever is current (control) | 100,000 | 6,136 |

During the million there were 116,894 updates, 373 flushes and 1,070 merges. The control
loses products that are replaced while the search runs. Both ran with 4 reader
threads inside one process, without HTTP, and without deletes. On Linux: 0 errors in 1,000,000
searches, and 8,390 of 100,000 for the control.
See [`results/consistency`](results/consistency).

## Load

A real server with all 1,215,854 products answers searches over HTTP while products are updated. Requests start at
fixed times and are timed from their planned start, so waiting behind a slow request counts. **The target was
a search p99 below 100 ms.** Server and client share one 4-core Linux cloud machine.

| Searches/s | Updates/s | Search p50 | Search p99 | Update p99 | Searches refused | Updates refused | Failed |
|---|---|---|---|---|---|---|---|
| 200 | 2,000 | 4.3 ms | **28 ms** | 44 ms | 0 | 0 | 0 |
| 400 | 2,000 | 6.7 ms | **30 ms** | 38 ms | 0 | 0 | 0 |
| 500 | 2,000 | 31 ms | **71 ms** | 46 ms | 3% | 0 | 0 |
| 800 | 2,000 | 55 ms | **78 ms** | 53 ms | 40% | 0 | 0 |
| 200 | 8,000 | 64 ms | 194 ms | 367 ms | 3% | 20% | 0 |

Each row is 30 seconds. p50 and p99 cover the requests that were answered, not the refused ones.

- **Overload.** The server runs at most one search per processor, minus one, and refuses a search that cannot start
  within 50 ms. It also refuses writes beyond 1,000 unanswered ones. A refusal is status 429 and means that
  nothing was done. When the load drops, the next requests are fast again.
- **Before these limits** the server accepted everything. At 800 searches a second the p99 was 19.8 seconds, and 18% of all
  requests failed ([`linux-steps.json`](results/load/linux-steps.json)).
- **The target is missed at 8,000 updates a second.** Requests that wait before the server reads them are not covered
  by the 50 ms.
- **Closed connections.** Most of the earlier failures were connections closed without an answer, so clients could not know
  whether an update was saved. The JDK's server closes connections beyond 200 idle ones. In a one-off comparison at
  500 searches a second, raising only that limit reduced failures from 2,143 to 0.
- **Background work.** An earlier run of 270 seconds at 200 searches and 2,000 updates a second, before the limits,
  included five new segment files and one merge of four: search p99 19.4 ms, 1 of 594,000 requests failed.
- **What this does not show:** a network between client and server, more cores, large merges of the 1.2 million
  products themselves, or searches with filters.

Raw files are in [`results/load`](results/load).

## Crashes

Real servers are killed at random moments under load, then restarted on the same data.
Afterwards every product must be at least as new as what clients were told, with
matching content, and a search must list exactly the live products. Each row is one run of
100 kills: 80 under load and 20 during startup.
Four servers run side by side, each with 16 clients and 300 products.

| When a write is confirmed | Confirmed writes | Lost | Kills with loss |
|---|---|---|---|
| After the log is synced to disk (default) | 42,401 | **0** | 0 |
| Before the log is written, which happens every 200 ms | 59,774 | 32,561 | 68 |
| No log | 46,652 | 46,652 | 75 |

The last two rows are controls. They show that the test can detect loss. Segment files are written every
8 KB of log here instead of every 16 MB, so that kills also hit file changes: 68 of the
restarts in the first row found segment files.
Raw files with commands and commits are in [`results/crash`](results/crash).
Windows 11, JDK 25, one laptop.

The same test on Linux (Ubuntu 24.04, ext4, a 4-core cloud machine):

| When a write is confirmed | Confirmed writes | Lost | Kills with loss |
|---|---|---|---|
| After the log is synced to disk (default) | 27,684 | **0** | 0 |
| Before the log is written, which happens every 200 ms | 19,085 | 10,007 | 61 |
| No log | 7,928 | 7,928 | 62 |

There the default ran alone and the controls ran together, so the numbers of confirmed writes do not compare speed.

What this does not show:

- **Rare loss.** No loss in 80 kills under load still allows a true rate of up to about
  3.7% per kill (95% bound).
- **Every write one by one.** A confirmed write that a newer version replaced is covered only
  through that newer version.
- **Half-written logs.** No restart that finished reported one. Unit tests and the simulation below cover that case.
- **Speed.** The runs shared the machine with each other and with other work.
- **Power loss.** The operating system still writes its cache after a process dies.

`PowerLossTest` simulates power loss with a disk that drops, zeroes or scrambles unsynced
sectors, loses new file names and brings deleted files back, mixed with process crashes: 1,000 random
histories with 6 starts each, and nothing confirmed or readable was lost. The same test does report losses when the simulated disk
ignores sync. No real power cut has been tested.

Independent checks found ways to lose confirmed data that all tests had missed:
[incident 001](docs/incidents/001-recovery-lost-confirmed-data.md),
[incident 002](docs/incidents/002-damaged-manifest-deleted-good-files.md) and
[incident 003](docs/incidents/003-outdated-list-deleted-a-merged-file.md).

## How it works

```text
PUT / DELETE -> queue -> one writer thread -> log: append, sync -> new snapshot -> reply
                                                 |
                            log reaches 16 MB -> background: write segment file -> manifest -> delete log
                                                 background: merge segment files -> manifest -> delete inputs
GET / search -> take the current snapshot -> read its segments -> optional: model reorders the best 20
```

- **Segments.** A segment is an immutable set of products with an inverted index. Recent changes live
  in small segments in memory, older ones in memory-mapped files, in the same format.
- **Snapshots.** Each commit has a number. When a product is replaced, its old entry is stamped with
  the number of the commit that replaced it. A search at commit 7 ignores entries stamped 7 or lower. So
  readers never wait for the writer, and each sees one version of every product.
- **File changes.** The manifest lists the valid files. It is itself a log: a crash leaves the old
  list or the new one. Files not on the list are leftovers. The next start deletes them, but only after it
  has read every file on the list. If one is missing, the list is outdated and the server refuses to start.
- **Old files.** A replaced file is deleted once the last search using it has finished.
- **Order.** A change is synced, then made visible, then confirmed. So no client can
  read a value that a crash could still take away.
- **Shared syncs.** Requests that arrive during a sync are written together in the next one.
- **Versions.** A change applies only if its version is higher than the current one,
  so repeated and late updates are harmless. Deletes are kept as versions; otherwise a
  late update would bring a product back.
- **Whole updates.** Each version is one immutable entry. Title, price and stock change together.
- **Recovery.** A crash can only damage the last frame of the log. One bad frame at the end is
  an unfinished write and is cut off. If another frame header follows the bad bytes, the disk
  damaged confirmed data, so the server refuses to start instead of deleting it. What remains is
  synced before anyone can read it.
- **Failed sync.** The log accepts no more writes, because retrying a failed sync can report
  success for data that was never saved.

## Interface

| Request | Effect |
|---|---|
| `PUT /docs/{id}` with `version`, `title`, `priceCents`, `stock` | Add or update |
| `DELETE /docs/{id}?version=N` | Delete |
| `GET /docs/{id}` | Read the latest version |
| `GET /search?q=TEXT` with optional `limit`, `maxPriceCents`, `inStock=true` | Products by BM25 |
| the same with `rerank=true` | The best 20 reordered by the model, if there is room. Needs `--model` |
| `GET /health` | Index sizes. 200, or 503 after a disk failure |

Writes return `{"applied": true|false, "version": current}`. A 503 means the outcome is
unknown; sending the same version again is safe. A 429 means the server is overloaded and did nothing.

## Run

Needs JDK 25 and Maven 3.9.

```bash
mvn package
java -jar target/freshindex.jar --data data/index --port 8080
java -cp target/freshindex.jar freshindex.KillTest sync 100 4 results/crash/sync.json

# With the ranking model (68 MB)
curl -LO https://github.com/Stwu23/product-search-ranking/releases/download/v0.1/student-l2-distilled.zip
unzip student-l2-distilled.zip -d data && mv data/student-l2-distilled data/model
java -jar target/freshindex.jar --data data/index --port 8080 --model data/model

mvn exec:java -Dexec.mainClass=freshindex.ConsistencyExperiment \
  -Dexec.args="snapshot 1000000 6 results/consistency/snapshot.json"

# Load: needs the exported ESCI files, see below
MAVEN_OPTS=-Xmx4g mvn exec:java -Dexec.mainClass=freshindex.LoadTest \
  -Dexec.args="data/esci 30 results/load/linux-rerank.json data/model 200:2000 100:2000:rerank"

# Search quality: about 80 seconds and 6 GB of memory. Needs the two ESCI parquet files.
python scripts/export_esci.py path/to/parquet/files
MAVEN_OPTS=-Xmx6g mvn exec:java -Dexec.mainClass=freshindex.QualityExperiment \
  -Dexec.args="data/esci test results/quality/linux-rerank.json data/model"
```

Without the model, leave out the last argument, or give `-` as the model folder for the load test.

ESCI is [published by Amazon](https://github.com/amazon-science/esci-data) under Apache-2.0 and is not
included here. It has no prices or stock, so those are made up.

## Limits

- A segment is built in memory before it is written, so a large merge needs memory for its whole output,
  and a segment cannot exceed 2 GB. Merges above 1 GB or a sixth of the memory are skipped, so with
  little memory there are more files and slower searches. If writing a file fails, the server
  stops accepting writes. Deletes are remembered forever, and the manifest is never shortened.
- If the end of the manifest is damaged, the server refuses to start and keeps all product files, but cuts
  the damaged entry off. The list then has to be repaired by hand.
- Word statistics still count replaced versions until a merge drops them, as in Lucene.
- Damage to the last synced frame alone looks like an unfinished write and is cut off. So does
  damage that destroys every later frame header within 16 MB of the end. A log that lost whole
  frames from its end shows no damage at all.
- A title that contains the frame marker and its own exact file offset, in a frame that was only
  half written, makes the server refuse to start. Nothing is deleted.
- After a failed sync on Linux, a restart may read data from the system's cache that never reached
  the disk, and syncing again may not reveal it. Check the disk before restarting.
- Windows cannot sync a directory, so there a new log file's name may not survive a power cut. A missing
  log is noticed only if it is the oldest one in use.
  On Linux only the data directory and its parent are synced, so create deeper paths beforehand.
- The server keeps up to 10,000 idle connections open. Each needs a file descriptor, so raise a low `ulimit -n`.
- One machine, no replication. The server listens on localhost only and has no login.
