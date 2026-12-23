# FreshIndex

A product search service in Java that aims to stay correct while prices and stock
keep changing, and to keep every confirmed update through a crash.

**Status: in progress.** Stage 1 is done: durable, versioned product updates.
There is no text search yet. On-disk index segments and BM25 come next.

## Results so far

A real server is killed at random moments while 16 clients write to it, then
restarted on the same data. Every product is compared with what clients were told.
Each row is 100 kills: about 80 under load, the rest during or just after startup.

| When a write is confirmed | Confirmed writes | Lost | Kills with loss |
|---|---|---|---|
| After the log is synced to disk (default) | 161,378 | **0** | 0 |
| Before the log is written, which happens every 200 ms | 205,047 | 67,819 | 76 |
| No log | 216,821 | 216,821 | 78 |

The last two rows are controls. They show that the test can detect loss.
Raw files with commands and commits are in [`results/crash`](results/crash).
Windows 11, JDK 25, one laptop. Do not read the write counts as throughput: the
runs shared the machine with each other and with other work.

**Killing a process does not test power loss**, because the operating system still
writes its cache to disk. `PowerLossTest` covers that with a simulated disk that
drops, zeroes or scrambles unsynced sectors: 1,000 random histories with 4 restarts
each, no confirmed write lost. The same test does report losses when the simulated
disk ignores sync. No real power cut has been tested.

## How it works

```text
PUT / DELETE -> queue -> one writer thread -> log: append, sync -> visible in memory -> reply
GET          -> memory
```

- **Order.** A change is synced, then made visible, then confirmed. So no client can
  read a value that a crash could still take away.
- **Shared syncs.** Requests that arrive during a sync are written together in the next one.
- **Versions.** A change applies only if its version is higher than the current one,
  so repeated and late updates are harmless. Deletes are kept as versions; otherwise a
  late update would bring a product back.
- **Whole updates.** Each version is one immutable object. Title, price and stock change together.
- **Recovery.** A crash can only damage the last frame of the log. Bad bytes at the end are
  an unfinished write and are cut off. Bad bytes with a valid frame after them mean
  the disk damaged confirmed data, so the server refuses to start instead of deleting it.
- **Failed sync.** The log accepts no more writes until it is reopened, because retrying a
  failed sync can report success for data that was never saved.

## Interface

| Request | Effect |
|---|---|
| `PUT /docs/{id}` with `version`, `title`, `priceCents`, `stock` | Add or update |
| `DELETE /docs/{id}?version=N` | Delete |
| `GET /docs/{id}` | Read the latest version |
| `GET /health` | 200, or 503 after a disk failure |

Writes return `{"applied": true|false, "version": current}`. A 503 means the outcome is
unknown; sending the same version again is safe.

## Run

Needs JDK 25 and Maven 3.9.

```bash
mvn package
java -jar target/freshindex.jar --data data --port 8080
java -cp target/freshindex.jar freshindex.KillTest sync 100 4 results/crash/sync.json
```

## Limits

- All products are held in memory and the log is never compacted. Segments will fix both.
- If the very last synced frame is damaged later, it looks like an unfinished write and is cut off.
- One machine, no replication. The server listens on localhost only and has no login.
