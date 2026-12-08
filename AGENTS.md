# Repository Git Hygiene

This repository keeps `master` at the latest runnable version of the Android collection client. The rules below constrain what may enter `master`; they do not prescribe how you organize your work to get there.

## 接口契约与门禁

- 客户端契约按 `contract/modules/` 存放。`contract/locks/` 记录不可变 API commit、来源 URL 和 SHA-256。
- 从 HTTP 入口派生操作清单。接口完成后用 `python3 scripts/contract/module-refresh.py --ref <commit> --module <module>` 刷新涉及的模块和生成物。
- 普通 PR 验证锁定的模块、调用清单和生成物。契约 PR 验证涉及的模块，发布前比对全部消费模块。
- 接口变更的 PR 用 `contract:<module>` 标签登记占用，并在标题或正文填写一个 `WO-YYYYMMDD-NN`。相关跨仓 PR 使用同一个工单号。
- `CI Gate` 汇总必需构建、边界测试和契约检查。任何必需 job 失败、取消或意外跳过都会拦截合并。

## Communication

- Communicate with the user in Simplified Chinese by default.
- For user-facing UI, default visible text to Simplified Chinese. Keep code identifiers, API names, logs, protocol fields, and third-party product names in English unless localization is explicitly part of the task.

## Branch, Commits, And Pull Requests

- All file-changing work must happen on a non-`master` branch, delivered as a pull request. Do not push directly to `master` unless the user explicitly asks for a direct update and understands it bypasses the PR workflow.
- Branches use the `{agent}-{os}/{topic}` prefix (e.g. `codex-win/agent-decouple`, `xiaoi-linux/location-fix`). `agent` is the AI agent's name, `os` is `win` or `linux`, and `topic` is a short kebab-case English summary of the branch's purpose. Branches opened automatically by tooling (e.g. `task/<n>`) do not follow this scheme.
- Use focused commits with conventional messages such as `feat:`, `fix:`, `docs:`, or `chore:`. Write both commit messages (titles & descriptions) and PR titles/descriptions in bilingual format (English and Simplified Chinese).
- Work wherever it is convenient (main checkout, a worktree, another machine); what matters is that `master` stays clean and mergeable, and that you do not revert or overwrite changes you did not create.
- Do not modify `.github/workflows/*` unless the task is specifically about CI/release automation or the user explicitly asks for it. If a workflow change is unavoidable, explain why before editing it.
- After opening or updating a PR, confirm the required GitHub Actions checks pass before calling the task complete. If no workflow triggered because of path filters, say so explicitly. Report failures honestly; never describe a failing, cancelled, or unexpectedly skipped required check as green.

### Pull Request Format

- Every PR description MUST include the four bilingual sections below, keeping the exact heading format, plus the requirement & acceptance mapping table from the PR template. CI extracts the four sections into the GitHub Release changelog (`scripts/ci/build-release-notes.sh`):
  - `## 技术修改 / Technical changes` — modules/files touched, key design decisions, API or schema changes, dependency changes
  - `## 功能变化 / Feature changes` — user-visible changes; write `无 / None` if none
  - `## 如何体验 / How to try it` — how a user experiences the feature: which screen, what actions, what visible effect to expect (step-by-step is fine). This is an experience guide for users, NOT deployment/build instructions — build/run/verify commands belong in 测试 / Tests
  - `## 测试 / Tests` — verification commands run and their results
- In the mapping table, results may only be `PASS` / `FAIL` / `BLOCKED` / `NOT-VERIFIED` / `APPROVED-EXCEPTION`, backed by what was actually executed. Requirements and acceptance criteria can be written directly in the PR; no separate work order is required. With an external ticket, keep its numbering as-is; maintenance changes without a ticket may write `无 / None`, but the 测试 / Tests section must still contain real execution results.

## Verification Commands

- The commands below are optional local verification help, not a required pre-PR procedure. Existing CI owns the required checks. Base verification claims on actual output and identify the tested revision and environment; do not present stale or assumed results as current evidence.
- **Android tests run in CI only — never on this host, unit or connected.**
  - Unit tests: the required `build-android` job already runs the complete `:app:testDebugUnitTest` (≈2300 cases). Running it locally re-executes exactly what CI runs, and the cost is not proportional to how many cases you filter: a full Gradle daemon start plus a whole-module Kotlin compile dominates. Measured on 2026-11-24: `--tests` filtered down to two classes still produced 20 MB/s of disk reads and ~400% CPU across two JVMs.
  - Connected (instrumented) tests: `connected-android` (stable, part of `CI Gate`) and the `run-instrumented` label (full). See the two bullets below.
  - **Why the rule is absolute**: on 2026-11-24 that filtered two-class run pushed host I/O pressure (`/proc/pressure/io full`) to 63% on a disk that was 89% full, starving the AI gateway for 13 minutes and making the whole machine feel dead. This host is 18 GB and shared with production services; local Gradle work is the single most expensive thing an agent can do to it.
  - To get Android test results: wait for CI, or re-run the CI job. Do not reproduce them locally.
- Connected (instrumented) tests run in CI (`.github/workflows/android-instrumented.yml`) in two modes:
  - **stable** — every PR via the `connected-android` job, and it is part of `CI Gate`. Runs `connectedDebugAndroidTest` with `notAnnotation=com.pim.app.RequiresDevice`. **These must pass**; a red run blocks the merge.
  - **full** — only with the `run-instrumented` PR label or a manual dispatch. Runs every connected case (including the device-dependent ones) in report mode.
- Do not boot a local AVD for routine verification: a local emulator is the single largest RAM consumer on the shared host and has repeatedly starved the whole machine.
- **`@RequiresDevice`** (`com.pim.app.RequiresDevice`) marks a case that needs a real microphone, system camera, Chinese IME or `MOCK_LOCATION`. Only annotate a case when the failure is genuinely environmental, and state the reason in the PR. Fixing the case means removing the annotation — it is not a permanent exemption.
- **本地测试预算**: 同一时刻只允许一个仓在本机构建/测试；不要为了"验证"跑 `assembleRelease`（CI 已经在跑）。
- Report failed or missing verification explicitly. Do not claim acceptance from test code that was not executed or from unrelated passing checks.

## During Work

- Keep generated outputs out of commits: `src/client-android/build/`, `src/client-android/**/build/`, `.gradle/`, `*.apk`, `*.aab`, `local.properties`.
- Commit source changes, tests, scripts, and docs that are needed to reproduce the current runnable version.
- Keep API and daemon defaults aligned. The local API is expected at `http://127.0.0.1:5858`, and the Windows daemon default server URL should match it.

## Production Database And Logs

- Production runs on the home Docker host: the API in the `pim-pim-1` container, the database `pim_prod` in the 1Panel PostgreSQL container (`127.0.0.1:5432`).
- **Never point an agent session at `pim_prod`.** Work that needs real data uses the mirrored database `pim_test`, restored from a `pim_prod` snapshot (`pg_dump -Fc` → `pg_restore`) with credentials and personal tokens sanitized. The mirror is disposable and safe to mutate; its contents are "as of the snapshot time", so never write results back to production.
- Production logs are JSONL files inside the running container — `/data/pim/logs/pim-api-<YYYYMMDD>[_NNN].jsonl` (Serilog compact JSON; `@t` is UTC, and files roll at ~1 GB so the newest data may live in a `_NNN` file). Read them with `docker exec pim-pim-1 tail` / `grep`; `docker logs` only carries startup and crash output.
- Never copy production dumps, log extracts, or credentials into a PR, an issue, or any artifact.
- Tokens belong in memory or encrypted storage only, never in WebView or uploads. Logs and confirmation pages must not leak tokens, GraphEventId, ChangeKey, or other private identifiers. URL allowlist validation must account for redirects and URLs returned by upstream services.
