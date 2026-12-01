#!/usr/bin/env python3
# ---------------------------------------------------------------------------
# 从已知 RED 清单生成 AndroidJUnitRunner 的精确过滤参数（只用标准库）。
#
# 两个通道都只按「全限定类名#方法名」放行或排除，绝不生成整类、整包或注解过滤：
#
#   * stable 通道：--selector known-red --argument notClass
#       输出 `类#方法,...`，交给 `-Pandroid.testInstrumentationRunnerArguments.notClass=`；
#       清单里 status=promoted 的用例不在输出里，自动回到正式必过回归。
#   * report 通道：--selector all --argument class
#       输出 `类#方法,...`，交给 `-Pandroid.testInstrumentationRunnerArguments.class=`；
#       清单内所有用例（含 promoted）都在 API 34 实际执行并留具名 XML。
#
# 输出为空表示「清单里没有该状态的用例」（例如全部已迁回）。调用方不得用空值
# 生成 `notClass=`/`class=` 参数：空的 class 过滤等于不跑任何用例。
#
# 用法：
#   python3 scripts/qa/known-red-filter.py \
#     --inventory src/client-android/qa/known-red/a02-a04-known-red.json \
#     --selector known-red --argument notClass
#
# 退出码：0 = 正常（可能输出空串）；2 = 清单不可用/含整类条目（fail-closed）。
# ---------------------------------------------------------------------------
from __future__ import annotations

import argparse
import json
import os
import re
import sys

STATUS_KNOWN_RED = "known-red"
STATUS_PROMOTED = "promoted"
SELECTORS = {
    "known-red": (STATUS_KNOWN_RED,),
    "promoted": (STATUS_PROMOTED,),
    "all": (STATUS_KNOWN_RED, STATUS_PROMOTED),
}
ARGUMENTS = ("class", "notClass")

# Android 类名/方法名在 Kotlin/Java 里可以是中文，但绝不能含逗号、井号或空白，
# 否则 runner 会把一条用例拆成两条，或把方法过滤退化成整类过滤。
CLASS_PATTERN = re.compile(r"^[A-Za-z_$][\w.$]*$")
METHOD_PATTERN = re.compile(r"^[^\s,#]+$")


def fail(message: str) -> "NoReturn":
    print(f"known-red-filter: {message}", file=sys.stderr)
    raise SystemExit(2)


def load_cases(path: str) -> list[dict]:
    if not os.path.isfile(path):
        fail(f"清单不存在：{path}")
    try:
        with open(path, encoding="utf-8") as handle:
            inventory = json.load(handle)
    except (OSError, json.JSONDecodeError) as exc:
        fail(f"清单无法解析：{path}（{exc}）")

    cases = inventory.get("cases")
    if not isinstance(cases, list) or not cases:
        fail("cases 必须是非空数组")
    for index, case in enumerate(cases):
        if not isinstance(case, dict):
            fail(f"cases[{index}] 不是对象")
        klass = str(case.get("class") or "").strip()
        method = str(case.get("method") or "").strip()
        if not klass or not method:
            fail(f"cases[{index}] 必须是 全限定类名#方法名（禁止整类登记）：{case.get('id')!r}")
        if not CLASS_PATTERN.match(klass):
            fail(f"cases[{index}] 类名不是全限定类名：{klass!r}")
        if not METHOD_PATTERN.match(method):
            fail(f"cases[{index}] 方法名含分隔符或空白：{method!r}")
        if case.get("status") not in (STATUS_KNOWN_RED, STATUS_PROMOTED):
            fail(f"cases[{index}] status 非法：{case.get('status')!r}")
    return cases


def select(cases: list[dict], selector: str) -> list[dict]:
    statuses = SELECTORS[selector]
    return [case for case in cases if case["status"] in statuses]


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="生成精确到方法的 instrumentation 过滤参数")
    parser.add_argument("--inventory", required=True)
    parser.add_argument("--selector", required=True, choices=sorted(SELECTORS))
    parser.add_argument("--argument", required=True, choices=ARGUMENTS,
                        help="class（报告通道）或 notClass（stable 通道）；只用于交叉校验")
    parser.add_argument("--format", default="value", choices=("value", "assignment"),
                        help="value 只输出值；assignment 输出 -Pandroid.testInstrumentationRunnerArguments.<argument>=<value>")
    args = parser.parse_args(argv)

    cases = load_cases(args.inventory)
    chosen = select(cases, args.selector)
    specs = [f"{case['class']}#{case['method']}" for case in chosen]
    if len(specs) != len(set(specs)):
        fail("同一 类#方法 在清单里重复登记")

    value = ",".join(specs)
    if args.format == "assignment":
        if not value:
            print("known-red-filter: 选中集合为空，拒绝生成空的 class/notClass 参数", file=sys.stderr)
            return 2
        value = f"-Pandroid.testInstrumentationRunnerArguments.{args.argument}={value}"
    print(value)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
