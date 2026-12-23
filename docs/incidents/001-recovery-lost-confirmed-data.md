# 001: Recovery could lose confirmed data

Found on 2026-12-23 by an independent check, before release. All 16 tests and 100 kills had passed.
Both problems were reproduced with simulated failures. Neither was seen on a real disk.

## Problem 1: data was served before it was on disk

- **Symptom.** A product was readable after a restart, and a retry was answered with "already saved".
  After a power loss it was gone.
- **Cause.** If the process died between writing and syncing the log, the last frame was still in the
  operating system's cache. The next start read it as valid but did not sync it.
- **Why tests missed it.** They covered process crashes and power losses separately. This needs
  a process crash followed by a power loss, with no new write in between.
- **Fix.** Recovery always syncs the log before the store opens.

## Problem 2: a damaged log was cut without warning

- **Symptom.** With about 50 of 100 confirmed frames damaged, the server started normally with 50 products.
- **Cause.** Recovery looked for an intact frame after the bad bytes. When the damage reached the end
  there was none, so everything after the first bad byte was treated as one unfinished write.
- **Fix.** An unfinished write has one frame header. A second header, even of a damaged frame, now
  stops the start and leaves the file untouched.
- **Still undetectable.** Damage to the last frame alone, damage that destroys all later headers,
  or a file that lost whole frames from its end.

## Untested promise

The order "sync, then make visible" was right in the code, but reversing it broke no test, and 100 kills
did not notice either. A test now blocks the sync and checks that readers still see the old version.

## Check

Each of the three errors was put back on purpose. The new tests failed each time.

## Lesson

Zero losses in a kill test says little about the cases it cannot create. For every promise, break the
code on purpose and see whether a test fails.
