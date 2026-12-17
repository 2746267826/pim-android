# PR #106 RED — AtomicFile replacement window (head 391969a9)

- Run: 47016777287, event pull_request, attempt 1, head 391969a94a233c8f3da9acfb1ba7886133f64927
- build-android job 143948169903: failure. Unit tests 2575 tests / 1 failed.
  - NoteLibraryReadRecoveryTest.checkpointDoesNotAdvanceSavedRevisionWhenAtomicReplacementIsLost
  - java.lang.AssertionError at NoteLibraryReadRecoveryTest.kt:334 (Gradle reports the inline runBlocking declaration frame)
- Connected tests (stable) job 143948170130: failure.
  - NoteA03StorageRecoveryUiTest.atomicReplacementWindowIsReportedAndSamePageRetryCommitsNewRevision (2.645s)
  - java.lang.AssertionError: 替换失败时不得推进 savedRevisions expected:<0> but was:<1>
    at NoteA03StorageRecoveryUiTest.kt:463
  - This is the reviewed false-success: the reader deleted note.json.new and checkpoint still advanced savedRevisions.
- CI Gate job 143957087389: failure. release 143955835542: skipped.
- stable artifact 15677263480: 1559543 bytes, sha256 91de1794b0120a1860b3538746ec439248d69abdb4c3b84d2fb76fd92dec0dae
- XML: TEST-emulator-5554 - 14-_app-.xml, 37655 bytes, sha256 c92f9b1bee2f4ea9015f07d93438c71a6f2b7a3dc8eca78c923eaf13581b881e
  - tests=250 passed=223 failures=1 errors=0 skipped=26 time=371.75s timestamp=2026-12-03T02:23:56
