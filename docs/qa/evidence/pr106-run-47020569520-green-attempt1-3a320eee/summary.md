# PR #106 intermediate RED — attempt 1 stable test bug (head 3a320eee)

- Run 47020569520, event pull_request, attempt 1, head 3a320eee2c5ce92a08be9e91bb3995c12546add1.
- build-android job 143961027628: SUCCESS — the serialized read/write fix and the JVM replacement-window regression pass.
- build-shell job 143961027624: SUCCESS; contract jobs success; resolve-version success.
- Connected tests (stable) job 143961027933: FAILURE, only NoteA03StorageRecoveryUiTest.atomicReplacementWindowIsReportedAndSamePageRetryCommitsNewRevision (3.919s)
  - java.lang.AssertionError: No node found that matches TestTag = 'note-save-problem-aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2' in scrollable container
  - The save-problem Text is a child of the clickable card (merged semantics), so it is not exposed in the merged tree.
- CI Gate 143969060216 failure; release 143969062002 skipped.
- stable artifact 15680470573: 1563002 bytes, sha256 a3a40734e44e94f721843116f44ab68eddc6a017ba5ba69c880f0132191a4c2a
- XML: 250 tests / 223 passed / 26 skipped / 1 failed / 0 errors, time 290.911s, timestamp 2026-12-03T02:46:57
  - XML 38141 bytes, sha256 114e6fddf2a64a0afc29493980e2f0673931859675a68ec4f4e6e54de1a7c9fc
- This is a test-semantics bug, not a product failure; fixed in 6832b5c8 by reading the unmerged tree.
