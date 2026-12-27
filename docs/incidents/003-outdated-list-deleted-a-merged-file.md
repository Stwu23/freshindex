# 003: A damaged manifest could still delete the only copy of merged products

Found on 2026-12-27 by a second check of the fix for [incident 002](002-damaged-manifest-deleted-good-files.md),
before release. All 33 tests and 100 kills had passed. It was reproduced by flipping one bit on purpose and was
never seen on a real disk.

- **Symptom.** After one damaged bit in the manifest, the server refused to start, as it should. But it
  had already deleted the newest segment file, so repairing the manifest did not help.
- **Cause.** Recovery deleted files that were not on the list, and only then opened the files on it. If the
  last entry came from a merge, the older list names the files that the merge replaced. They were gone, and
  the merged file, the only copy, looked like a leftover.
- **Why the first fix missed it.** It checks that the oldest log on the list exists. That proves a flush is
  missing from the list. A merge does not change the logs, so the check passed.
- **Fix.** Leftovers are deleted last, after every file and log on the list was opened and read.
- **Check.** Without the fix, the new test fails. In a one-off run, not in this repository, the last entry was
  damaged in 400 random histories: every start was refused, and with the manifest restored nothing was missing.
- **Still true.** A refused start cuts the damaged entry off the manifest. The product files are kept, but the
  list has to be repaired by hand.

## Lesson

The first fix looked for one sign of the problem. The safe rule is about order: delete only after
everything that is needed was read.
