# 002: A damaged manifest made the server delete good files

Found on 2026-12-23 by an independent check, before release. All 28 tests, 1,000 simulated
power-loss histories and 100 kills had passed. It was reproduced by flipping one bit on purpose and
was never seen on a real disk.

- **Symptom.** After one damaged bit in the manifest, the server started normally with 8 of 56 products.
  The segment file with the others was deleted.
- **Cause.** The manifest lists the valid files and is stored as a log. Damage to the last entry of a log
  looks like an unfinished write, so recovery cut it off and used the entry before. By that older list
  the newest segment file was a leftover. The log it had replaced was already gone.
- **Why tests missed it.** This limit of the log was known and written down in
  [incident 001](001-recovery-lost-confirmed-data.md). For product data it costs the last write. When
  the same log format was reused for the manifest, nobody asked what it would cost there.
- **Fix.** The oldest log that the manifest names must exist. A flush deletes the old log only after
  the new manifest is safe, so a missing one proves that the list is outdated. The server then refuses to
  start, before it deletes anything. This also catches a log file that was lost.
- **Check.** Without the fix, the two new tests fail.
- **Still undetected.** The newest log disappears while an older one is still in use.

## Lesson

Reusing a tested part also reuses its limits. Look at each known limit again in the new place, above all
before code that deletes files.
