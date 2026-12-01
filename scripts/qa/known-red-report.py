#!/usr/bin/env python3
# ---------------------------------------------------------------------------
# A02/A04 已知 RED 清单的判定与报告（只用 python3 标准库；离线、确定性）。
#
# 为什么需要它：未交付的已知业务场景必须仍在 API 34 实跑并留具名 XML，
# 但它们的失败不能让 174 个已通过用例的回归判定失效，也不能让新回归借
# “忽略/整类排除/continue-on-error” 变绿。本脚本把「哪几条允许红」写成
# 仓内清单，并对**每条用例的实际结果**做判定：
#
#   * 清单内 known-red + 失败且首条消息含登记锚点 → 预期业务失败（不红）
#   * 清单内 known-red + 失败但锚点不符 / 出错 → 装配或断言漂移（红）
#   * 清单内 known-red + 通过        → 已达标，必须迁回正式回归（红）
#   * 清单内 known-red + 跳过 / 缺失 → 证据丢失（红）
#   * 清单内 promoted + 通过         → 正式回归通过（绿）
#   * 非清单用例失败 / 出错          → 新增意外失败（红）
#   * 非清单用例跳过（未登记）        → 新增跳过，须显式登记原因（红）
#   * 用例总数少于基线               → 覆盖率缩水（红）
#   * 无 TEST-*.xml / 未拿到 gradle rc / rc 与 XML 不一致 → 判定不可信（红）
#
# 用法：
#   python3 scripts/qa/known-red-report.py \
#     --inventory src/client-android/qa/known-red/a02-a04-known-red.json \
#     --results src/client-android/app/build/outputs/androidTest-results/connected/debug \
#     --gradle-rc-file <step 写下的 rc> \
#     --out <markdown> [--json-out <json>]
#
# `--scope suite`（默认）判定完整的 stable 套件；`--scope inventory` 判定只跑清单
# 内用例的报告通道：此时基准是清单条数，其他用例出现即说明 class 过滤没有逐条精确生效。
# 本轮执行的 SHA/run/job 由 `--execution-*` 参数（或 GITHUB_* 环境变量）单独展示，
# 不与清单里登记的基线 run 混为一谈。
#
# 退出码：0 = 与清单一致（仅有预期业务失败与已登记跳过）；1 = 有人工待办的红灯；
#         2 = 输入/清单本身不可用（fail-closed）。
# ---------------------------------------------------------------------------
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import xml.etree.ElementTree as ET
from typing import Any

STATUS_KNOWN_RED = "known-red"
STATUS_PROMOTED = "promoted"
ALLOWED_ENTRY_STATUSES = (STATUS_KNOWN_RED, STATUS_PROMOTED)

CAT_PASS = "通过（正式回归）"
CAT_EXPECTED = "预期业务失败"
CAT_UNEXPECTED = "意外失败"
CAT_SKIP = "跳过"
CAT_ABSENT = "未执行"

RESULT_PASS = "pass"
RESULT_FAIL = "failure"
RESULT_ERROR = "error"
RESULT_SKIP = "skip"

SCOPE_SUITE = "suite"
SCOPE_STABLE = "stable"
SCOPE_INVENTORY = "inventory"

# 当前执行的信息（CI 里由 GITHUB_* 推导），只在报告里标注“本轮执行”，
# 不能用来替换清单登记的基线，也不能把基线 SHA 误写成结果 SHA。
EXECUTION_ENV = {
    "sha": ("GITHUB_SHA",),
    "tree": (),
    "run": ("GITHUB_RUN_ID",),
    "job": ("GITHUB_JOB",),
    "ref": ("GITHUB_REF_NAME", "GITHUB_REF"),
    "event": ("GITHUB_EVENT_NAME",),
    "artifact": (),
}


class FatalInput(Exception):
    """输入不可用：清单缺失/形状不对/结果缺失/证据自相矛盾。"""


def sha256_of(path: str) -> str | None:
    try:
        with open(path, "rb") as handle:
            return hashlib.sha256(handle.read()).hexdigest()
    except OSError:
        return None


def load_inventory(path: str) -> dict[str, Any]:
    if not os.path.isfile(path):
        raise FatalInput(f"清单不存在：{path}")
    try:
        with open(path, encoding="utf-8") as handle:
            inventory = json.load(handle)
    except (OSError, json.JSONDecodeError) as exc:
        raise FatalInput(f"清单无法解析：{path}（{exc}）") from exc

    problems: list[str] = []
    cases = inventory.get("cases")
    if not isinstance(cases, list) or not cases:
        problems.append("cases 必须是非空数组")
    else:
        seen: set[str] = set()
        for index, case in enumerate(cases):
            if not isinstance(case, dict):
                problems.append(f"cases[{index}] 不是对象")
                continue
            for field in ("id", "class", "method", "ticket", "expected", "actual_first_difference"):
                if not str(case.get(field) or "").strip():
                    problems.append(f"cases[{index}] 缺 {field}")
            ident = case.get("id")
            if ident in seen:
                problems.append(f"cases[{index}] id 重复：{ident}")
            seen.add(ident)
            if "class" in case and "method" not in case:
                problems.append(f"cases[{index}] 只有类没有方法（禁止整类登记）")
            status = case.get("status")
            if status not in ALLOWED_ENTRY_STATUSES:
                problems.append(f"cases[{index}] status 非法：{status!r}")
            if status == STATUS_KNOWN_RED and not str(case.get("failure_anchor") or "").strip():
                problems.append(f"cases[{index}] known-red 必须登记 failure_anchor（否则无法区分预期失败与装配故障）")
            if status == STATUS_PROMOTED and case.get("failure_anchor"):
                problems.append(f"cases[{index}] promoted 不应保留 failure_anchor")

    baseline_skips = inventory.get("baselineSkips")
    if not isinstance(baseline_skips, list):
        problems.append("baselineSkips 必须是数组（可为空）")
    else:
        for index, skip in enumerate(baseline_skips):
            if not isinstance(skip, dict) or not str(skip.get("class") or "").strip() \
                    or not str(skip.get("method") or "").strip() or not str(skip.get("reason") or "").strip():
                problems.append(f"baselineSkips[{index}] 需要 class/method/reason")

    counts = (inventory.get("baseline") or {}).get("counts") or {}
    if not isinstance(counts.get("tests"), int):
        problems.append("baseline.counts.tests 必须是整数")

    if problems:
        raise FatalInput("清单形状不合法：\n  - " + "\n  - ".join(problems))
    return inventory


def collect_results(results_dir: str) -> tuple[dict[tuple[str, str], dict[str, Any]], list[str]]:
    if not os.path.isdir(results_dir):
        raise FatalInput(f"结果目录不存在：{results_dir}")
    xml_paths: list[str] = []
    for root, _dirs, files in os.walk(results_dir):
        for name in sorted(files):
            if name.startswith("TEST-") and name.endswith(".xml"):
                xml_paths.append(os.path.join(root, name))
    if not xml_paths:
        raise FatalInput(f"结果目录内没有 TEST-*.xml：{results_dir}")

    records: dict[tuple[str, str], dict[str, Any]] = {}
    conflicts: list[str] = []
    for path in sorted(xml_paths):
        try:
            tree = ET.parse(path)
        except ET.ParseError as exc:
            raise FatalInput(f"XML 无法解析：{path}（{exc}）") from exc
        for testcase in tree.getroot().iter("testcase"):
            klass = (testcase.get("classname") or "").strip()
            name = (testcase.get("name") or "").strip()
            key = (klass, name)
            if not klass or not name:
                continue
            failure = testcase.find("failure")
            error = testcase.find("error")
            skipped = testcase.find("skipped")
            if failure is not None:
                status, message = RESULT_FAIL, (failure.text or "").strip()
            elif error is not None:
                status, message = RESULT_ERROR, (error.text or "").strip()
            elif skipped is not None:
                status, message = RESULT_SKIP, (skipped.get("message") or skipped.text or "").strip()
            else:
                status, message = RESULT_PASS, ""
            existing = records.get(key)
            if existing and existing["status"] != status:
                conflicts.append(f"{klass}#{name}: {existing['status']} vs {status}（{path}）")
                continue
            records[key] = {
                "class": klass,
                "method": name,
                "status": status,
                "message": message,
                "first_line": (message.splitlines() or [""])[0],
                "time": testcase.get("time"),
                "file": os.path.basename(path),
            }
    if conflicts:
        raise FatalInput("同一用例出现互相矛盾的结果：\n  - " + "\n  - ".join(conflicts))
    return records, [os.path.basename(p) for p in xml_paths]


def read_gradle_rc(path: str | None) -> int | None:
    if not path:
        return None
    if not os.path.isfile(path):
        raise FatalInput(f"未找到 gradle rc 文件：{path}（测试命令可能没有执行）")
    text = open(path, encoding="utf-8").read().strip()
    try:
        return int(text)
    except ValueError as exc:
        raise FatalInput(f"gradle rc 文件内容不是整数：{path}={text!r}") from exc


def classify(inventory: dict[str, Any], records: dict[tuple[str, str], dict[str, Any]],
             gradle_rc: int | None, scope: str) -> dict[str, Any]:
    inventory_cases = inventory["cases"]
    baseline_skips = {(s["class"], s["method"]): s for s in inventory["baselineSkips"]}
    baseline_tests = int(inventory["baseline"]["counts"]["tests"])
    integration = inventory.get("integrationBaseline") or {}
    integration_tests = int((integration.get("counts") or {}).get("tests") or baseline_tests)
    known_red_count = sum(1 for case in inventory_cases if case["status"] == STATUS_KNOWN_RED)
    if scope == SCOPE_INVENTORY:
        expected_total = len(inventory_cases)
    elif scope == SCOPE_STABLE:
        expected_total = integration_tests - known_red_count
    else:
        expected_total = integration_tests

    inventory_keys = {(case["class"], case["method"]) for case in inventory_cases}
    blocking: list[dict[str, Any]] = []
    expected: list[dict[str, Any]] = []
    passed_regression: list[dict[str, Any]] = []
    promotion_needed: list[dict[str, Any]] = []
    skipped: list[dict[str, Any]] = []
    absent: list[dict[str, Any]] = []
    unexpected: list[dict[str, Any]] = []

    for case in inventory_cases:
        key = (case["class"], case["method"])
        record = records.get(key)
        base = {
            "id": case["id"],
            "class": case["class"],
            "method": case["method"],
            "ticket": case["ticket"],
            "acceptance": case.get("acceptance", ""),
            "expected": case["expected"],
            "actual": case["actual_first_difference"],
            "adjudication": case.get("adjudication", ""),
            "entry_status": case["status"],
        }
        if scope == SCOPE_STABLE and case["status"] == STATUS_KNOWN_RED:
            if record is None:
                continue  # stable 通道按清单精确排除，缺省即预期
            unexpected.append(dict(base, kind="stable 通道仍执行了已知 RED 用例",
                                   first_line=record["first_line"]))
            blocking.append(dict(base, reason="stable 通道仍执行了清单内 known-red：notClass 精确排除没有生效"))
            continue
        if record is None:
            absent.append(dict(base, reason="XML 中没有该用例"))
            blocking.append(dict(base, reason="清单内用例未执行（证据丢失）"))
            continue
        if record["status"] == RESULT_SKIP:
            skipped.append(dict(base, reason=f"skip：{record['first_line'] or '无消息'}"))
            blocking.append(dict(base, reason="清单内用例被跳过（证据丢失）"))
            continue
        if case["status"] == STATUS_KNOWN_RED:
            if record["status"] == RESULT_PASS:
                promotion_needed.append(dict(base, reason=f"实际通过（{record['time']}s），需把 status 改为 promoted 迁回正式回归"))
                blocking.append(dict(base, reason="清单内用例已达标但仍登记为 known-red：必须迁回正式必过回归"))
            elif record["status"] == RESULT_FAIL:
                if case["failure_anchor"] in record["message"]:
                    expected.append(dict(base, first_line=record["first_line"], line=case.get("first_failure_line", "")))
                else:
                    unexpected.append(dict(base, kind="锚点不符（断言漂移或装配变化）",
                                           first_line=record["first_line"]))
                    blocking.append(dict(base, reason="失败消息不含登记锚点：不能当作预期业务失败"))
            else:
                unexpected.append(dict(base, kind="装配/环境错误（error）", first_line=record["first_line"]))
                blocking.append(dict(base, reason="清单内用例报 error，属装配故障而非预期业务失败"))
        else:  # promoted
            if record["status"] == RESULT_PASS:
                passed_regression.append(dict(base, time=record["time"]))
            else:
                unexpected.append(dict(base, kind=f"已迁回正式回归但结果为 {record['status']}", first_line=record["first_line"]))
                blocking.append(dict(base, reason="promoted 用例未通过：正式回归红灯"))

    for key, record in records.items():
        if key in inventory_keys:
            continue
        if scope == SCOPE_INVENTORY:
            unexpected.append({
                "id": "(清单外执行)", "class": key[0], "method": key[1], "ticket": "-",
                "acceptance": "-", "expected": "报告通道只执行清单内用例",
                "actual": record["first_line"], "kind": "报告通道出现清单外用例",
                "first_line": record["first_line"],
            })
            blocking.append({
                "id": "(清单外执行)", "class": key[0], "method": key[1], "ticket": "-",
                "reason": "报告通道出现清单外用例：class 过滤没有逐条精确生效",
            })
            continue
        if record["status"] in (RESULT_FAIL, RESULT_ERROR):
            unexpected.append({
                "id": "(未登记)", "class": key[0], "method": key[1], "ticket": "-",
                "acceptance": "-", "expected": "作为正式回归必须通过", "actual": record["first_line"],
                "kind": "新增意外失败（清单外用例）", "first_line": record["first_line"],
            })
            blocking.append({
                "id": "(未登记)", "class": key[0], "method": key[1], "ticket": "-",
                "reason": f"清单外用例 {record['status']}，不得按忽略/整类排除吞掉",
            })
        elif record["status"] == RESULT_SKIP:
            declared = baseline_skips.get(key)
            skipped.append({
                "id": "(基线跳过)", "class": key[0], "method": key[1], "ticket": "-",
                "acceptance": "-", "expected": declared["reason"] if declared else "未登记的跳过",
                "actual": record["first_line"] or "assumeTrue 跳过",
                "reason": declared["reason"] if declared else "未登记原因",
                "first_line": record["first_line"],
                "declared": bool(declared),
            })
            if not declared:
                blocking.append({
                    "id": "(未登记跳过)", "class": key[0], "method": key[1], "ticket": "-",
                    "reason": "新增跳过未在 baselineSkips 登记：等于静默放弃回归，须显式登记原因",
                })
        else:
            passed_regression.append({
                "id": "(正式回归)", "class": key[0], "method": key[1], "ticket": "-",
                "time": record["time"],
            })

    if scope in (SCOPE_SUITE, SCOPE_STABLE):
        for key, skip in baseline_skips.items():
            record = records.get(key)
            if record is None:
                blocking.append({
                    "id": "(基线跳过)", "class": key[0], "method": key[1], "ticket": "-",
                    "reason": "基线登记的环境跳过用例完全没有出现在结果里（可能被删除）",
                })

    total_tests = sum(1 for record in records.values())
    if total_tests < expected_total:
        if scope == SCOPE_INVENTORY:
            detail = f"少于应执行 {expected_total}（stable 基线 {baseline_tests}）"
        else:
            detail = f"少于基线 {expected_total}"
        blocking.append({
            "id": "(覆盖率)", "class": "-", "method": "-", "ticket": "-",
            "reason": f"实际用例数 {total_tests} {detail}：用例减少等于静默放弃回归",
        })

    counts = {
        "executed_inventory": len(inventory_cases) - len(absent),
        "inventory": len(inventory_cases),
        "expected_failures": len(expected),
        "promotion_needed": len(promotion_needed),
        "unexpected_failures": len(unexpected),
        "skipped": len(skipped),
        "absent": len(absent),
        "regression_passed": len(passed_regression),
        "tests": total_tests,
        "expected_tests": expected_total,
        "baseline_tests": baseline_tests,
        "integration_tests": integration_tests,
        "scope": scope,
    }
    verdict = "PASS" if not blocking else "FAIL"
    return {
        "verdict": verdict,
        "blocking": blocking,
        "expected": expected,
        "promotion_needed": promotion_needed,
        "passed_regression": passed_regression,
        "skipped": skipped,
        "absent": absent,
        "unexpected": unexpected,
        "counts": counts,
        "gradle_rc": gradle_rc,
    }


def render_markdown(inventory: dict[str, Any], verdict: dict[str, Any], meta: dict[str, Any]) -> str:
    counts = verdict["counts"]
    baseline = inventory["baseline"]
    lines: list[str] = []
    add = lines.append
    add(f"# A02/A04 已知 RED 报告 — {verdict['verdict']}")
    add("")
    add("> 本报告由 `scripts/qa/known-red-report.py` 依据实际执行的 app XML 与仓内清单生成；"
        "清单内 `known-red` 只按全限定类名 + 方法名 + 登记锚点豁免，其余一律按正式回归判定。")
    add("")
    add("| 项 | 值 |")
    add("| --- | --- |")
    add(f"| 判定 | **{verdict['verdict']}** |")
    scope_label = {
        SCOPE_INVENTORY: "清单内用例（报告通道）",
        SCOPE_STABLE: "stable 通道（已知 RED 已按清单逐条排除）",
        SCOPE_SUITE: f"完整套件（集成基线 {counts['integration_tests']} 例）",
    }[counts["scope"]]
    add(f"| 判定范围 | {scope_label} |")
    add(f"| 清单 | `{meta['inventory_display']}`（sha256 `{meta['inventory_sha']}`） |")
    add(f"| 基线（清单登记） | `{baseline.get('commit')}`（检出 `{baseline.get('checkedOutCommit')}`，树 `{baseline.get('tree')}`） |")
    add(f"| 基线作业 | run `{baseline.get('run')}` / job `{baseline.get('job')}` / artifact `{baseline.get('artifact')}` |")
    integration = inventory.get("integrationBaseline") or {}
    if integration:
        add(f"| 集成基线（#118） | `{integration.get('commit')}`（检出 `{integration.get('checkedOutCommit')}`，树 `{integration.get('tree')}`） |")
        add(f"| 集成基线作业 | run `{integration.get('run')}` / job `{integration.get('job')}` / artifact `{integration.get('artifact')}` |")
    for key, label in (("sha", "本轮提交"), ("tree", "本轮树"), ("run", "本轮 run"),
                       ("job", "本轮 job"), ("artifact", "本轮 artifact"),
                       ("ref", "本轮 ref"), ("event", "本轮事件")):
        value = meta["execution"].get(key)
        if value:
            add(f"| {label} | `{value}` |")
    add(f"| 设备与过滤 | `{baseline.get('device')}`；`{baseline.get('filter')}`；{meta['filter_note']} |")
    add(f"| XML | {', '.join(f'`{name}`' for name in meta['xml_files'])}（sha256 {', '.join(f'`{h}`' for h in meta['xml_sha']) or '-'}） |")
    add(f"| gradle rc | `{verdict['gradle_rc'] if verdict['gradle_rc'] is not None else '未提供'}` |")
    add("")
    add("| 分类 | 数量 |")
    add("| --- | --- |")
    add(f"| 正式回归通过 | {counts['regression_passed']} |")
    add(f"| 预期业务失败（清单内） | {counts['expected_failures']} / {counts['inventory']} |")
    add(f"| 意外失败 / 装配故障 | {counts['unexpected_failures']} |")
    add(f"| 跳过 | {counts['skipped']} |")
    add(f"| 未执行（清单内缺失） | {counts['absent']} |")
    if counts["scope"] == SCOPE_INVENTORY:
        add(f"| 实际用例总数 | {counts['tests']}（应执行清单 {counts['expected_tests']}，stable 基线 {counts['baseline_tests']}） |")
    elif counts["scope"] == SCOPE_STABLE:
        add(f"| 实际用例总数 | {counts['tests']}（stable 应执行 {counts['expected_tests']} = 集成基线 {counts['integration_tests']} − 清单内 known-red） |")
    else:
        add(f"| 实际用例总数 | {counts['tests']}（集成基线 {counts['integration_tests']}） |")
    add("")

    if verdict["blocking"]:
        add("## 门禁阻塞项")
        add("")
        for item in verdict["blocking"]:
            add(f"- `{item['class']}#{item['method']}` — {item['reason']}")
        add("")

    add(f"## {CAT_UNEXPECTED}")
    add("")
    if verdict["unexpected"]:
        add("| 用例 | 类别 | 实际首行 |")
        add("| --- | --- | --- |")
        for item in verdict["unexpected"]:
            add(f"| `{item['class']}#{item['method']}` | {item['kind']} | {escape_cell(item['first_line'])} |")
    else:
        add("无。")
    add("")

    add(f"## {CAT_EXPECTED}")
    add("")
    if verdict["expected"]:
        add("| 编号 | 用例 | 工单 / 验收 | 预期 | 实际（首差） |")
        add("| --- | --- | --- | --- | --- |")
        for item in verdict["expected"]:
            add(f"| {item['id']} | `{item['class']}#{item['method']}` | {item['ticket']} / {item['acceptance']} | "
                f"{escape_cell(item['expected'])} | {escape_cell(item['first_line'])} |")
    else:
        add("无（清单内用例没有一条以登记锚点失败，需确认清单是否过期）。")
    add("")

    add(f"## {CAT_PASS}")
    add("")
    if counts["scope"] == SCOPE_INVENTORY:
        add(f"- 本报告通道按 `class=` 逐条执行清单，通过 {counts['regression_passed']} 例（仅 `promoted` 项在此计为正式回归通过）。")
    elif counts["scope"] == SCOPE_STABLE:
        known_red_count = sum(1 for case in inventory["cases"] if case["status"] == STATUS_KNOWN_RED)
        add(f"- stable 通道通过 {counts['regression_passed']} 例、跳过 {counts['skipped']} 例；"
            f"清单内 {known_red_count} 条 known-red 按 `notClass=` 精确排除，"
            "不计入本通道。")
    else:
        add(f"- 正式回归通过 {counts['regression_passed']} 例（明细见 app XML，未把清单外用例按类或忽略排除）。")
    if verdict["promotion_needed"]:
        add("")
        add("清单内**实际通过**、需要迁回正式必过回归（本项未完成前判定为红）：")
        add("")
        add("| 编号 | 用例 | 工单 / 验收 | 实际 |")
        add("| --- | --- | --- | --- |")
        for item in verdict["promotion_needed"]:
            add(f"| {item['id']} | `{item['class']}#{item['method']}` | {item['ticket']} / {item['acceptance']} | {escape_cell(item['reason'])} |")
    add("")

    add(f"## {CAT_SKIP}")
    add("")
    if verdict["skipped"]:
        add("| 用例 | 登记 | 原因 |")
        add("| --- | --- | --- |")
        for item in verdict["skipped"]:
            declared = "基线" if item.get("declared") else ("清单内" if item["id"] != "(基线跳过)" else "未登记")
            add(f"| `{item['class']}#{item['method']}` | {declared} | {escape_cell(item['reason'])} |")
    else:
        add("无。")
    add("")

    add(f"## {CAT_ABSENT}")
    add("")
    if verdict["absent"]:
        add("| 编号 | 用例 | 工单 / 验收 | 预期 |")
        add("| --- | --- | --- | --- |")
        for item in verdict["absent"]:
            add(f"| {item['id']} | `{item['class']}#{item['method']}` | {item['ticket']} / {item['acceptance']} | {escape_cell(item['expected'])} |")
    else:
        add("无。清单内用例全部在本轮实际执行。")
    add("")
    add("## 口径")
    add("")
    add("- 清单内未交付场景仍真实执行并留具名 XML；豁免范围是“类名 + 方法名 + 登记锚点”，不是类、包或注解。")
    add("- 清单外任何 failure/error、未登记跳过、清单内锚点漂移、清单内用例缺失或提前通过，都会让判定为 FAIL，`CI Gate` 随之变红。")
    add("- 已知项修好后须把该条的 `status` 改为 `promoted`：过滤不再豁免，该用例回到正式必过回归。")
    return "\n".join(lines) + "\n"


def escape_cell(text: str) -> str:
    return (text or "").replace("|", "\\|").replace("\n", " ").strip()


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="A02/A04 已知 RED 清单判定与报告")
    parser.add_argument("--inventory", required=True)
    parser.add_argument("--results", required=True, help="包含 TEST-*.xml 的目录（可递归）")
    parser.add_argument("--gradle-rc-file", default=None)
    parser.add_argument("--scope", default=SCOPE_SUITE,
                        choices=(SCOPE_SUITE, SCOPE_STABLE, SCOPE_INVENTORY),
                        help="suite = 完整套件；stable = stable 通道（清单内 known-red 应缺席）；"
                             "inventory = 只跑清单内用例的报告通道")
    parser.add_argument("--out", default=None, help="输出 Markdown 报告路径")
    parser.add_argument("--json-out", default=None, help="输出机器可读判定路径")
    parser.add_argument("--repo-root", default=None, help="清单路径展示用根（默认自动推导）")
    parser.add_argument("--execution-sha", default=None, help="本轮受测提交（默认 GITHUB_SHA）")
    parser.add_argument("--execution-tree", default=None, help="本轮受测树（默认 git rev-parse HEAD^{tree}）")
    parser.add_argument("--execution-run", default=None, help="本轮 run id（默认 GITHUB_RUN_ID）")
    parser.add_argument("--execution-job", default=None, help="本轮 job（默认 GITHUB_JOB）")
    parser.add_argument("--execution-ref", default=None, help="本轮 ref（默认 GITHUB_REF_NAME）")
    parser.add_argument("--execution-event", default=None, help="本轮事件（默认 GITHUB_EVENT_NAME）")
    parser.add_argument("--execution-artifact", default=None, help="本轮 artifact 名称")
    args = parser.parse_args(argv)

    try:
        inventory = load_inventory(args.inventory)
        records, xml_files = collect_results(args.results)
        gradle_rc = read_gradle_rc(args.gradle_rc_file)

        failures = [r for r in records.values() if r["status"] in (RESULT_FAIL, RESULT_ERROR)]
        if gradle_rc is None:
            raise FatalInput("未提供 gradle rc：无法证明测试命令真的执行过")
        if gradle_rc != 0 and not failures:
            raise FatalInput(f"gradle rc={gradle_rc} 但 XML 里没有任何失败：构建或结果收集失败，不能当作“全绿”")
        if gradle_rc == 0 and failures:
            raise FatalInput(f"gradle rc=0 但 XML 有 {len(failures)} 条失败：结果与退出码矛盾，判定不可信")

        verdict = classify(inventory, records, gradle_rc, args.scope)
    except FatalInput as exc:
        print(f"❌ {exc}", file=sys.stderr)
        if args.out:
            os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
            with open(args.out, "w", encoding="utf-8") as handle:
                handle.write(f"# A02/A04 已知 RED 报告 — FAIL（输入不可用）\n\n- {exc}\n")
        return 2

    repo_root = args.repo_root or derive_repo_root(args.inventory)
    inventory_display = os.path.relpath(os.path.abspath(args.inventory), repo_root) if repo_root else args.inventory
    xml_paths = walk_results(args.results)
    meta = {
        "inventory_display": inventory_display,
        "inventory_sha": sha256_of(args.inventory) or "-",
        "xml_files": [os.path.basename(path) for path in xml_paths],
        "xml_sha": [sha256_of(path) or "-" for path in xml_paths],
        "execution": collect_execution(args, repo_root),
        "filter_note": filter_note(args, inventory),
    }
    markdown = render_markdown(inventory, verdict, meta)

    if args.out:
        os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
        with open(args.out, "w", encoding="utf-8") as handle:
            handle.write(markdown)
    if args.json_out:
        os.makedirs(os.path.dirname(os.path.abspath(args.json_out)), exist_ok=True)
        with open(args.json_out, "w", encoding="utf-8") as handle:
            json.dump({"meta": meta, "verdict": verdict}, handle, ensure_ascii=False, indent=2)
            handle.write("\n")

    print(markdown)
    counts = verdict["counts"]
    print(
        f"known-red report: verdict={verdict['verdict']} "
        f"regression_pass={counts['regression_passed']} expected_failures={counts['expected_failures']} "
        f"unexpected={counts['unexpected_failures']} skipped={counts['skipped']} absent={counts['absent']} "
        f"promotion_needed={counts['promotion_needed']} tests={counts['tests']}",
        file=sys.stderr,
    )
    return 0 if verdict["verdict"] == "PASS" else 1


def collect_execution(args: argparse.Namespace, repo_root: str | None) -> dict[str, str]:
    """本轮执行信息：命令行优先，其次 GITHUB_*，最后尝试本地 git。"""
    execution: dict[str, str] = {}
    for key, env_names in EXECUTION_ENV.items():
        explicit = getattr(args, f"execution_{key}", None)
        if explicit:
            execution[key] = explicit
            continue
        for name in env_names:
            value = os.environ.get(name)
            if value:
                execution[key] = value
                break
    if not execution.get("tree") and repo_root:
        tree = git_output(repo_root, "rev-parse", "HEAD^{tree}")
        if tree:
            execution["tree"] = tree
    return execution


def git_output(repo_root: str, *args: str) -> str | None:
    import subprocess

    try:
        result = subprocess.run(
            ["git", "-C", repo_root, *args],
            check=True, capture_output=True, text=True, timeout=10,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    return result.stdout.strip() or None


def filter_note(args: argparse.Namespace, inventory: dict[str, Any]) -> str:
    if args.scope == SCOPE_INVENTORY:
        return f"报告通道使用 `class=` 逐条执行清单内 {len(inventory['cases'])} 条用例"
    return "stable 通道使用 `notClass=` 逐条排除清单内 `known-red` 用例（不含 `promoted`）"


def walk_results(results_dir: str) -> list[str]:
    paths: list[str] = []
    for root, _dirs, files in os.walk(results_dir):
        for name in sorted(files):
            if name.startswith("TEST-") and name.endswith(".xml"):
                paths.append(os.path.join(root, name))
    return sorted(paths)


def derive_repo_root(inventory_path: str) -> str | None:
    directory = os.path.dirname(os.path.abspath(inventory_path))
    while directory != os.path.dirname(directory):
        if os.path.isdir(os.path.join(directory, ".git")) or os.path.isfile(os.path.join(directory, "AGENTS.md")):
            return directory
        directory = os.path.dirname(directory)
    return None


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
