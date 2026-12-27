# FreshIndex

A product search service in Java that aims to stay correct while prices and stock
keep changing, and to keep every confirmed update through a crash.

**Status: in progress.** Stage 1 is done: durable, versioned product updates.
There is no text search yet. On-disk index segments and BM25 come next.

## Results so far

Real servers are killed at random moments under load, then restarted on the same data.
Afterwards every product must be at least as new as what clients were told, with
matching content. Each row is one run of 100 kills: 80 under load and 20 during startup.
Four servers run side by side, each with 16 clients and 300 products.

| When a write is confirmed | Confirmed writes | Lost | Kills with loss |
|---|---|---|---|
| After the log is synced to disk (default) | 90,098 | **0** | 0 |
| Before the log is written, which happens every 200 ms | 168,672 | 39,000 | 59 |
| No log | 166,129 | 166,129 | 78 |

The last two rows are controls. They show that the test can detect loss.
Raw files with commands and commits are in [`results/crash`](results/crash).
Windows 11, JDK 25, one laptop.

The same test on Linux (Ubuntu 24.04, ext4, JDK 25, a 4-core cloud machine):

| When a write is confirmed | Confirmed writes | Lost | Kills with loss |
|---|---|---|---|
| After the log is synced to disk (default) | 50,325 | **0** | 0 |
| Before the log is written, which happens every 200 ms | 25,601 | 6,884 | 61 |
| No log | 23,279 | 23,279 | 69 |

The default ran alone and the two controls ran together, so the numbers of confirmed writes
do not compare speed. A system call trace of two writes on Linux showed the log written, then
`fdatasync`, then the reply. It also showed the data directory and its parent synced at startup.

What this does not show:

- **Rare loss.** No loss in 80 kills under load still allows a true rate of up to about
  3.7% per kill (95% bound).
- **Every write one by one.** A confirmed write that a newer version replaced is covered only
  through that newer version.
- **Half-written logs.** No restart that finished reported one. Unit tests and the simulation below cover that case.
- **Speed.** The runs shared the machine with each other and with other work.
- **Power loss.** The operating system still writes its cache after a process dies.

`PowerLossTest` simulates power loss with a disk that drops, zeroes or scrambles unsynced
sectors, mixed with process crashes: 1,000 random histories with 6 starts each, and nothing
confirmed or readable was lost. The same test does report losses when the simulated disk
ignores sync. No real power cut has been tested, on Windows or Linux.

An independent check of the first version found two ways to lose confirmed data that all
tests had missed: [incident 001](docs/incidents/001-recovery-lost-confirmed-data.md).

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
- Damage to the last synced frame alone looks like an unfinished write and is cut off. So does
  damage that destroys every later frame header within 16 MB of the end. A log that lost whole
  frames from its end shows no damage at all.
- A title that contains the frame marker and its own exact file offset, in a frame that was only
  half written, makes the server refuse to start. Nothing is deleted.
- After a failed sync on Linux, a restart may read data from the system's cache that never reached
  the disk, and syncing again may not reveal it. Check the disk before restarting.
- Windows cannot sync a directory, so there a new log file's name may not survive a power cut.
  On Linux only the data directory and its parent are synced, so create deeper paths beforehand.
- One machine, no replication. The server listens on localhost only and has no login.
