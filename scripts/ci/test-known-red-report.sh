#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# A02/A04 已知 RED 判定器的行为测试（离线，不跑 gradle、不连设备）。
#
# 门禁不能是摆设：这里用合成 XML 逐条证明判定器会红：
#   1) 清单一致（预期业务失败 + 已登记跳过）        → 绿
#   2) 清单外新增失败 / error                        → 红
#   3) 清单内失败锚点漂移（断言/装配变化）           → 红
#   4) 清单内用例提前通过（未迁回正式回归）          → 红
#   5) 清单内用例被跳过 / 未执行                     → 红
#   6) 清单内用例报 error（装配故障）                → 红
#   7) 未登记的新跳过                                → 红
#   8) 无 XML / 无 gradle rc / rc 与 XML 矛盾        → 红（fail-closed）
#   9) 用例总数少于基线（静默删测）                  → 红
#  10) 清单只有类没有方法（整类豁免）                → 拒绝
#  11) 真实清单 + 真实基线数量重构出的 XML           → 绿，且计数精确
#  12) 工作流里没有 continue-on-error / 整类排除      → 结构检查
#
# 用法：bash scripts/ci/test-known-red-report.sh
# ---------------------------------------------------------------------------
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
SCRIPT="$ROOT/scripts/qa/known-red-report.py"
FILTER="$ROOT/scripts/qa/known-red-filter.py"
REAL_INVENTORY="$ROOT/src/client-android/qa/known-red/a02-a04-known-red.json"
WORKFLOW="$ROOT/.github/workflows/android-instrumented.yml"

TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/pim-known-red-test.XXXXXX")"
cleanup() { rm -rf "$TMP_ROOT"; }
trap cleanup EXIT

PASSED=0
FAILED=0
log() { printf '%s\n' "$*"; }
ok()  { PASSED=$((PASSED + 1)); log "  ✅ $*"; }
bad() { FAILED=$((FAILED + 1)); log "  ❌ $*"; }

PYTHON=python3
command -v "$PYTHON" >/dev/null 2>&1 || { log "需要 python3"; exit 2; }

FIXTURE="$TMP_ROOT/fixture"
mkdir -p "$FIXTURE/results"

cat > "$FIXTURE/inventory.json" <<'JSON'
{
  "schemaVersion": 1,
  "inventoryId": "test-fixture",
  "workOrders": ["WO-TEST"],
  "baseline": {
    "commit": "fixture",
    "checkedOutCommit": "fixture",
    "tree": "fixture",
    "run": 1,
    "job": 1,
    "artifact": 1,
    "device": "fixture",
    "filter": "fixture",
    "counts": {"tests": 5, "passed": 2, "failed": 2, "errors": 0, "skipped": 1}
  },
  "cases": [
    {
      "id": "T-1", "class": "com.example.RedTest", "method": "redOne",
      "ticket": "WO-TEST", "acceptance": "T-1",
      "expected": "预期行为一", "actual_first_difference": "实际首差一",
      "failure_anchor": "锚点甲", "first_failure_line": "RedTest.kt:1",
      "status": "known-red"
    },
    {
      "id": "T-2", "class": "com.example.RedTest", "method": "redTwo",
      "ticket": "WO-TEST", "acceptance": "T-2",
      "expected": "预期行为二", "actual_first_difference": "实际首差二",
      "failure_anchor": "锚点乙", "first_failure_line": "RedTest.kt:2",
      "status": "known-red"
    },
    {
      "id": "T-3", "class": "com.example.GreenTest", "method": "promotedOne",
      "ticket": "WO-TEST", "acceptance": "T-3",
      "expected": "已迁回正式回归", "actual_first_difference": "-",
      "first_failure_line": "-", "status": "promoted"
    }
  ],
  "baselineSkips": [
    {"class": "com.example.SkipTest", "method": "envGuard", "reason": "assumeTrue：环境能力不足"}
  ]
}
JSON

write_xml() { # <path> <python 语句数组>
  local path="$1"; shift
  "$PYTHON" - "$path" "$@" <<'PY'
import sys, xml.etree.ElementTree as ET
path = sys.argv[1]
root = ET.Element("testsuite", name="fixture", tests="0")
for spec in sys.argv[2:]:
    kind, klass, method, text = spec.split("|", 3)
    case = ET.SubElement(root, "testcase", classname=klass, name=method, time="0.01")
    if kind == "fail":
        ET.SubElement(case, "failure").text = "java.lang.AssertionError: " + text
    elif kind == "error":
        ET.SubElement(case, "error").text = text
    elif kind == "skip":
        ET.SubElement(case, "skipped", message=text)
root.set("tests", str(len(list(root))))
ET.ElementTree(root).write(path, encoding="utf-8", xml_declaration=True)
PY
}

BASE_CASES=(
  "fail|com.example.RedTest|redOne|锚点甲：预期行为一"
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二"
  "pass|com.example.GreenTest|promotedOne|"
  "skip|com.example.SkipTest|envGuard|环境能力不足"
  "pass|com.example.GreenTest|formalOne|"
)

run_case() { # <name> <expected_rc> <must_contain> <must_not_contain> <cases...>
  local name="$1" expected_rc="$2" must="$3" must_not="$4"; shift 4
  local dir="$TMP_ROOT/$name"
  mkdir -p "$dir/results"
  write_xml "$dir/results/TEST-fixture-_app-.xml" "$@"
  printf '1\n' > "$dir/gradle.rc"
  "$PYTHON" "$SCRIPT" --inventory "$FIXTURE/inventory.json" --results "$dir/results" \
    --gradle-rc-file "$dir/gradle.rc" --out "$dir/report.md" > "$dir/stdout.txt" 2> "$dir/stderr.txt"
  local rc=$?
  local body; body="$(cat "$dir/report.md" 2>/dev/null || true)"
  if [ "$rc" != "$expected_rc" ]; then
    bad "$name：期望 rc=$expected_rc，实际 rc=$rc"; sed -n '1,20p' "$dir/stderr.txt"; return
  fi
  if [ -n "$must" ] && ! printf '%s' "$body" | grep -Fq -- "$must"; then
    bad "$name：报告缺少「$must」"; return
  fi
  if [ -n "$must_not" ] && printf '%s' "$body" | grep -Fq -- "$must_not"; then
    bad "$name：报告不应包含「$must_not」"; return
  fi
  ok "$name（rc=$rc）"
}

log "[1] 清单一致 → 绿"
run_case consistent 0 "预期业务失败" "门禁阻塞项" "${BASE_CASES[@]}"

log "[2] 清单外新增失败 → 红"
run_case new_failure 1 "新增意外失败" "" "${BASE_CASES[@]}" "fail|com.example.GreenTest|formalTwo|compose 崩溃"

log "[3] 清单内锚点漂移 → 红"
run_case anchor_drift 1 "锚点不符" "" \
  "fail|com.example.RedTest|redOne|完全不同的断言" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "skip|com.example.SkipTest|envGuard|环境能力不足" \
  "pass|com.example.GreenTest|formalOne|"

log "[4] 清单内提前通过 → 红（必须迁回正式回归）"
run_case promotion_needed 1 "已达标但仍登记为 known-red" "" \
  "pass|com.example.RedTest|redOne|" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "skip|com.example.SkipTest|envGuard|环境能力不足" \
  "pass|com.example.GreenTest|formalOne|"

log "[5] 清单内被跳过 → 红"
run_case known_red_skipped 1 "清单内用例被跳过" "" \
  "skip|com.example.RedTest|redOne|环境守卫跳过" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "skip|com.example.SkipTest|envGuard|环境能力不足" \
  "pass|com.example.GreenTest|formalOne|"

log "[6] 清单内未执行 → 红"
run_case known_red_absent 1 "清单内用例未执行" "" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "skip|com.example.SkipTest|envGuard|环境能力不足" \
  "pass|com.example.GreenTest|formalOne|"

log "[7] 清单内装配错误 → 红"
run_case assembly_error 1 "装配/环境错误" "" \
  "error|com.example.RedTest|redOne|java.lang.ClassCastException" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "skip|com.example.SkipTest|envGuard|环境能力不足" \
  "pass|com.example.GreenTest|formalOne|"

log "[8] 未登记的新跳过 → 红"
run_case new_skip 1 "新增跳过未在 baselineSkips 登记" "" \
  "fail|com.example.RedTest|redOne|锚点甲：预期行为一" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "skip|com.example.GreenTest|formalOne|突然跳过"

log "[9] promoted 用例失败 → 红"
run_case promoted_failed 1 "promoted 用例未通过" "" \
  "fail|com.example.RedTest|redOne|锚点甲：预期行为一" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "fail|com.example.GreenTest|promotedOne|回归失败" \
  "skip|com.example.SkipTest|envGuard|环境能力不足" \
  "pass|com.example.GreenTest|formalOne|"

log "[10] 无 XML → fail-closed"
mkdir -p "$TMP_ROOT/no_xml"
printf '1\n' > "$TMP_ROOT/no_xml/gradle.rc"
"$PYTHON" "$SCRIPT" --inventory "$FIXTURE/inventory.json" --results "$TMP_ROOT/no_xml" \
  --gradle-rc-file "$TMP_ROOT/no_xml/gradle.rc" >/dev/null 2>&1
[ "$?" = "2" ] && ok "无 XML（rc=2）" || bad "无 XML 未 fail-closed"

log "[11] rc 与 XML 矛盾 → fail-closed"
mkdir -p "$TMP_ROOT/rc_conflict"
write_xml "$TMP_ROOT/rc_conflict/TEST-x-_app-.xml" "${BASE_CASES[@]}"
printf '0\n' > "$TMP_ROOT/rc_conflict/gradle.rc"
"$PYTHON" "$SCRIPT" --inventory "$FIXTURE/inventory.json" --results "$TMP_ROOT/rc_conflict" \
  --gradle-rc-file "$TMP_ROOT/rc_conflict/gradle.rc" >/dev/null 2>&1
[ "$?" = "2" ] && ok "rc=0 但有失败（rc=2）" || bad "rc 与 XML 矛盾未 fail-closed"

log "[12] 缺 gradle rc → fail-closed"
"$PYTHON" "$SCRIPT" --inventory "$FIXTURE/inventory.json" --results "$TMP_ROOT/rc_conflict" \
  >/dev/null 2>&1
[ "$?" = "2" ] && ok "缺 gradle rc（rc=2）" || bad "缺 gradle rc 未 fail-closed"

log "[13] 用例总数少于基线 → 红"
run_case suite_shrunk 1 "少于基线" "" \
  "fail|com.example.RedTest|redOne|锚点甲：预期行为一" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "skip|com.example.SkipTest|envGuard|环境能力不足"

log "[14] 清单只有类没有方法 → 拒绝"
"$PYTHON" - "$FIXTURE/inventory.json" "$TMP_ROOT/class_only.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
data["cases"][0].pop("method")
json.dump(data, open(sys.argv[2], "w", encoding="utf-8"), ensure_ascii=False)
PY
"$PYTHON" "$SCRIPT" --inventory "$TMP_ROOT/class_only.json" --results "$TMP_ROOT/consistent/results" \
  --gradle-rc-file "$TMP_ROOT/consistent/gradle.rc" >/dev/null 2>&1
[ "$?" = "2" ] && ok "整类登记被拒绝（rc=2）" || bad "整类登记未被拒绝"

log "[15] 真实清单：按基线数量重构 XML → 绿且计数精确"
REAL_DIR="$TMP_ROOT/real"
mkdir -p "$REAL_DIR/results"
printf '1\n' > "$REAL_DIR/gradle.rc"
"$PYTHON" - "$REAL_INVENTORY" "$REAL_DIR/results/TEST-real-_app-.xml" <<'PY'
import json, sys, xml.etree.ElementTree as ET
inventory = json.load(open(sys.argv[1], encoding="utf-8"))
root = ET.Element("testsuite", name="real-fixture", tests="0")
def case(klass, method, kind, text=""):
    node = ET.SubElement(root, "testcase", classname=klass, name=method, time="0.01")
    if kind == "fail":
        ET.SubElement(node, "failure").text = "java.lang.AssertionError: " + text
    elif kind == "skip":
        ET.SubElement(node, "skipped", message=text)
for entry in inventory["cases"]:
    if entry["status"] == "known-red":
        case(entry["class"], entry["method"], "fail", entry["failure_anchor"] + "：登记首差")
    else:
        case(entry["class"], entry["method"], "pass")
for skip in inventory["baselineSkips"]:
    case(skip["class"], skip["method"], "skip", skip["reason"])
integration = inventory.get("integrationBaseline") or {}
total = (integration.get("counts") or {}).get("tests") or inventory["baseline"]["counts"]["tests"]
formal = total - len(inventory["cases"]) - len(inventory["baselineSkips"])
for index in range(formal):
    case("com.example.FormalRegression", f"formal{index:03d}", "pass")
root.set("tests", str(len(list(root))))
ET.ElementTree(root).write(sys.argv[2], encoding="utf-8", xml_declaration=True)
PY
"$PYTHON" "$SCRIPT" --inventory "$REAL_INVENTORY" --results "$REAL_DIR/results" \
  --gradle-rc-file "$REAL_DIR/gradle.rc" --out "$REAL_DIR/report.md" >/dev/null 2>&1
REAL_RC=$?
if [ "$REAL_RC" = "0" ] && grep -Fq "预期业务失败（清单内） | 5 / 8" "$REAL_DIR/report.md" \
   && grep -Fq "正式回归通过 | 181" "$REAL_DIR/report.md" \
   && grep -Fq "跳过 | 14" "$REAL_DIR/report.md" \
   && grep -Fq "实际用例总数 | 200（集成基线 200）" "$REAL_DIR/report.md"; then
  ok "真实清单：181 通过 / 5 预期失败 / 14 跳过 / 200 总数（3 条已 promoted）"
else
  bad "真实清单重构结果不符（rc=$REAL_RC）"; sed -n '1,40p' "$REAL_DIR/report.md"
fi

log "[16] 真实清单：任一条提前通过 → 红"
"$PYTHON" - "$REAL_DIR/results/TEST-real-_app-.xml" "$TMP_ROOT/real-pass/TEST-real-_app-.xml" "$REAL_INVENTORY" <<'PY'
import json, os, sys, xml.etree.ElementTree as ET
src, dst = sys.argv[1], sys.argv[2]
os.makedirs(os.path.dirname(dst), exist_ok=True)
inv = json.load(open(sys.argv[3], encoding="utf-8"))
target = next(c for c in inv["cases"] if c["status"] == "known-red")
tree = ET.parse(src)
for node in tree.getroot().iter("testcase"):
    if node.get("classname") == target["class"] and node.get("name") == target["method"]:
        failure = node.find("failure")
        if failure is not None:
            node.remove(failure)
tree.write(dst, encoding="utf-8", xml_declaration=True)
PY
printf '1\n' > "$TMP_ROOT/real-pass/gradle.rc"
"$PYTHON" "$SCRIPT" --inventory "$REAL_INVENTORY" --results "$TMP_ROOT/real-pass" \
  --gradle-rc-file "$TMP_ROOT/real-pass/gradle.rc" --out "$TMP_ROOT/real-pass/report.md" >/dev/null 2>&1
if [ "$?" = "1" ] && grep -Fq "已达标但仍登记为 known-red" "$TMP_ROOT/real-pass/report.md"; then
  ok "真实清单提前通过被判红"
else
  bad "真实清单提前通过未判红"; sed -n '1,30p' "$TMP_ROOT/real-pass/report.md"
fi

log "[17] 工作流结构：stable 与报告通道都不吞失败、排除均精确到方法"
# 解析真实 workflow：按 job/step 断言，而不是整文件 grep（full 通道的
# continue-on-error 是它自己的报告模式语义，不能因此误伤）。
"$PYTHON" - "$WORKFLOW" <<'PY'
import sys, yaml
try:
    import yaml
except ImportError:
    print("需要 PyYAML 解析工作流", file=sys.stderr)
    raise SystemExit(3)
doc = yaml.safe_load(open(sys.argv[1], encoding="utf-8"))
jobs = doc["jobs"]
problems = []

connected = jobs.get("connected", {})
stable = None
resolve = None
for step in connected.get("steps", []):
    if step.get("id") == "stable":
        stable = step
    if "Resolve known RED exclusions" in str(step.get("name", "")):
        resolve = step
if stable is None:
    problems.append("connected 缺 id=stable 的步骤")
else:
    if stable.get("continue-on-error"):
        problems.append("stable 步骤出现 continue-on-error")
    script = str(stable.get("with", {}).get("script", ""))
    if "android-emulator-runner" not in str(stable.get("uses", "")):
        problems.append("stable 步骤不是 android-emulator-runner")
    if "notAnnotation=com.pim.app.RequiresDevice" not in script:
        problems.append("stable 丢失 RequiresDevice 排除")
    if "KNOWN_RED_GRADLE_ARGS" not in script:
        problems.append("stable 没有按清单生成 notClass 精确排除")
    if "notPackage=" in script:
        problems.append("stable 出现注解/按包排除")
if resolve is None:
    problems.append("connected 缺 Resolve known RED exclusions 步骤")
else:
    run = str(resolve.get("run", ""))
    if "--selector known-red" not in run or "--argument notClass" not in run:
        problems.append("stable 排除不是从清单的 known-red 精确生成")
    if "notClass=" not in run:
        problems.append("stable 排除没有落到 notClass=")

report = jobs.get("known-red-report")
if report is None:
    problems.append("缺 known-red-report job")
else:
    if not str(report.get("if", "")).strip():
        problems.append("known-red-report 没有运行条件（会对 full 通道重复执行）")
    steps = report.get("steps", [])
    judge = [s for s in steps if "known-red-report.py" in str(s.get("run", ""))]
    runner = [s for s in steps if "Run known RED cases" in str(s.get("name", ""))]
    if not judge:
        problems.append("known-red-report 缺判定器步骤")
    if not runner:
        problems.append("known-red-report 缺实际执行 gradle 的步骤")
    for step in steps:
        run = str(step.get("run", ""))
        if "known-red-report.py" in run and "--scope inventory" not in run:
            problems.append("判定器没有使用 --scope inventory")
        if "known-red-filter.py" in run and "--selector all" not in run:
            problems.append("报告通道没有用 --selector all 逐条执行清单")
        if "continue-on-error" in step and step["continue-on-error"]:
            problems.append(f"报告通道步骤 {step.get('name')} 出现 continue-on-error")
    for step in runner:
        script = str(step.get("with", {}).get("script", ""))
        if "class=${KNOWN_RED_CLASSES}" not in script:
            problems.append("报告通道 gradle 命令没有用 class= 精确执行清单")
        if "gradle.rc" not in script:
            problems.append("报告通道没有写 gradle rc")
        if "exit 0" not in script:
            problems.append("报告通道没有把预期失败留给判定器")

for name, job in jobs.items():
    for step in job.get("steps", []) or []:
        run = str(step.get("run", ""))
        uses = str(step.get("uses", ""))
        if uses.endswith("android-emulator-runner@v2") or "android-emulator-runner@" in uses:
            script = str(step.get("with", {}).get("script", ""))
            for token in script.replace('"', " ").replace("'", " ").split():
                if token.startswith("notClass=") or token.startswith("-Pandroid.testInstrumentationRunnerArguments.notClass="):
                    value = token.split("notClass=", 1)[1]
                    if "#" not in value:
                        problems.append(f"{name}/{step.get('name')} 出现整类 notClass 排除：{value}")
        if "notPackage=" in run:
            problems.append(f"{name}/{step.get('name')} 出现按包排除")

if problems:
    for item in problems:
        print(f"  ❌ {item}")
    raise SystemExit(1)
print("  ✅ stable/报告通道均无 continue-on-error，notClass/class 都是 类#方法")
PY
if [ "$?" = "0" ]; then
  ok "工作流结构检查通过"
else
  bad "工作流结构检查不通过"
fi

log ""
log "通过 $PASSED 项，失败 $FAILED 项"
[ "$FAILED" -eq 0 ] || exit 1

log "[18] 过滤器：stable/report 参数都精确到方法"
"$PYTHON" "$FILTER" --inventory "$REAL_INVENTORY" --selector known-red --argument notClass \
  > "$TMP_ROOT/filter-notclass.txt" 2>/dev/null
NOTCLASS_RC=$?
"$PYTHON" "$FILTER" --inventory "$REAL_INVENTORY" --selector all --argument class \
  > "$TMP_ROOT/filter-class.txt" 2>/dev/null
CLASS_RC=$?
items_notclass="$(tr ',' '\n' < "$TMP_ROOT/filter-notclass.txt" | grep -c '#' || true)"
items_class="$(tr ',' '\n' < "$TMP_ROOT/filter-class.txt" | grep -c '#' || true)"
if [ "$NOTCLASS_RC" = "0" ] && [ "$CLASS_RC" = "0" ] \
   && [ "$items_notclass" = "5" ] && [ "$items_class" = "8" ] \
   && ! grep -Fq "libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause" "$TMP_ROOT/filter-notclass.txt" \
   && grep -Fq "libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause" "$TMP_ROOT/filter-class.txt" \
   && [ -z "$(tr ',' '\n' < "$TMP_ROOT/filter-class.txt" | grep -Ev '^[^#]*#[^#]*$' || true)" ]; then
  ok "stable 排除 5 条（3 条已 promoted 不再排除）、报告通道 8 条，且每条都带 #方法"
else
  bad "过滤器输出不是 5/8 条精确用例（notClass rc=$NOTCLASS_RC/$items_notclass, class rc=$CLASS_RC/$items_class）"
fi

log "[19] 过滤器：整类登记（无方法名）被拒绝"
"$PYTHON" - "$FIXTURE/inventory.json" "$TMP_ROOT/filter-class-only.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
data["cases"][0].pop("method")
json.dump(data, open(sys.argv[2], "w", encoding="utf-8"), ensure_ascii=False)
PY
"$PYTHON" "$FILTER" --inventory "$TMP_ROOT/filter-class-only.json" --selector all --argument class \
  >/dev/null 2>&1
[ "$?" = "2" ] && ok "整类条目被拒绝（rc=2）" || bad "整类条目未被拒绝"

log "[20] 过滤器：promoted 只留在 report，不再出现在 stable 排除"
"$PYTHON" - "$FIXTURE/inventory.json" "$TMP_ROOT/filter-promoted.json" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
data["cases"][0]["status"] = "promoted"
data["cases"][0].pop("failure_anchor")
json.dump(data, open(sys.argv[2], "w", encoding="utf-8"), ensure_ascii=False)
PY
"$PYTHON" "$FILTER" --inventory "$TMP_ROOT/filter-promoted.json" --selector known-red --argument notClass \
  > "$TMP_ROOT/filter-stable-promoted.txt" 2>/dev/null
"$PYTHON" "$FILTER" --inventory "$TMP_ROOT/filter-promoted.json" --selector all --argument class \
  > "$TMP_ROOT/filter-report-promoted.txt" 2>/dev/null
if ! grep -Fq "redOne" "$TMP_ROOT/filter-stable-promoted.txt" \
   && grep -Fq "promotedOne" "$TMP_ROOT/filter-report-promoted.txt"; then
  ok "promoted 项离开 stable 排除、仍留在 report 执行"
else
  bad "promoted 项的通道归属不对"
fi

log "[21] 判定器 --scope inventory：只跑清单也按条数判定，混入清单外用例即红"
INV_DIR="$TMP_ROOT/inventory-scope"
mkdir -p "$INV_DIR/results"
printf '1\n' > "$INV_DIR/gradle.rc"
"$PYTHON" - "$FIXTURE/inventory.json" "$INV_DIR/results/TEST-inv-_app-.xml" <<'PY'
import json, sys, xml.etree.ElementTree as ET
inv = json.load(open(sys.argv[1], encoding="utf-8"))
root = ET.Element("testsuite", name="inv", tests="0")
for entry in inv["cases"]:
    node = ET.SubElement(root, "testcase", classname=entry["class"], name=entry["method"], time="0.01")
    if entry["status"] == "known-red":
        ET.SubElement(node, "failure").text = entry["failure_anchor"] + "：登记首差"
root.set("tests", str(len(list(root))))
ET.ElementTree(root).write(sys.argv[2], encoding="utf-8", xml_declaration=True)
PY
"$PYTHON" "$SCRIPT" --inventory "$FIXTURE/inventory.json" --results "$INV_DIR/results" \
  --gradle-rc-file "$INV_DIR/gradle.rc" --scope inventory --out "$INV_DIR/report.md" >/dev/null 2>&1
if [ "$?" = "0" ] && grep -Fq "判定范围 | 清单内用例（报告通道）" "$INV_DIR/report.md"; then
  ok "scope=inventory 只按清单条数判定"
else
  bad "scope=inventory 判定不符"; sed -n '1,25p' "$INV_DIR/report.md"
fi
mkdir -p "$INV_DIR/extra"
write_xml "$INV_DIR/extra/TEST-inv-_app-.xml" \
  "fail|com.example.RedTest|redOne|锚点甲：预期行为一" \
  "fail|com.example.RedTest|redTwo|锚点乙：预期行为二" \
  "pass|com.example.GreenTest|promotedOne|" \
  "pass|com.example.GreenTest|formalOne|"
"$PYTHON" "$SCRIPT" --inventory "$FIXTURE/inventory.json" --results "$INV_DIR/extra" \
  --gradle-rc-file "$INV_DIR/gradle.rc" --scope inventory --out "$INV_DIR/extra.md" >/dev/null 2>&1
if [ "$?" = "1" ] && grep -Fq "报告通道出现清单外用例" "$INV_DIR/extra.md"; then
  ok "scope=inventory 混入清单外用例被判红"
else
  bad "scope=inventory 未拒绝清单外用例"; sed -n '1,25p' "$INV_DIR/extra.md"
fi

log "[22] 本轮执行信息与清单基线分开标注"
"$PYTHON" "$SCRIPT" --inventory "$FIXTURE/inventory.json" --results "$INV_DIR/results" \
  --gradle-rc-file "$INV_DIR/gradle.rc" --scope inventory \
  --execution-sha "feedface" --execution-run "999" --out "$INV_DIR/meta.md" >/dev/null 2>&1
if grep -Fq '| 本轮提交 | `feedface` |' "$INV_DIR/meta.md" \
   && grep -Fq '| 本轮 run | `999` |' "$INV_DIR/meta.md" \
   && grep -Fq '| 基线（清单登记） |' "$INV_DIR/meta.md"; then
  ok "本轮 SHA/run 与清单基线分开标注"
else
  bad "本轮执行信息未单独标注"; sed -n '1,20p' "$INV_DIR/meta.md"
fi

log "[23] 判定器 --scope stable：清单内 known-red 缺席为正常，出现即红"
STABLE_DIR="$TMP_ROOT/stable-scope"
mkdir -p "$STABLE_DIR/results"
printf '0\n' > "$STABLE_DIR/gradle.rc"
"$PYTHON" - "$REAL_INVENTORY" "$STABLE_DIR/results/TEST-stable-_app-.xml" <<'PY'
import json, sys, xml.etree.ElementTree as ET
inv = json.load(open(sys.argv[1], encoding="utf-8"))
root = ET.Element("testsuite", name="stable", tests="0")
def case(k, m, kind, text=""):
    node = ET.SubElement(root, "testcase", classname=k, name=m, time="0.01")
    if kind == "fail":
        ET.SubElement(node, "failure").text = text
    elif kind == "skip":
        ET.SubElement(node, "skipped", message=text)
for entry in inv["cases"]:
    if entry["status"] == "known-red":
        continue  # stable 通道应被 notClass 精确排除
    case(entry["class"], entry["method"], "pass")
for skip in inv["baselineSkips"]:
    case(skip["class"], skip["method"], "skip", skip["reason"])
integration = inv.get("integrationBaseline") or {}
total = (integration.get("counts") or {}).get("tests") or inv["baseline"]["counts"]["tests"]
formal = total - len(inv["cases"]) - len(inv["baselineSkips"])
for index in range(formal):
    case("com.example.FormalRegression", f"formal{index:03d}", "pass")
root.set("tests", str(len(list(root))))
ET.ElementTree(root).write(sys.argv[2], encoding="utf-8", xml_declaration=True)
PY
"$PYTHON" "$SCRIPT" --inventory "$REAL_INVENTORY" --results "$STABLE_DIR/results" \
  --gradle-rc-file "$STABLE_DIR/gradle.rc" --scope stable --out "$STABLE_DIR/report.md" >/dev/null 2>&1
STABLE_RC=$?
if [ "$STABLE_RC" = "0" ] && grep -Fq "判定范围 | stable 通道" "$STABLE_DIR/report.md"; then
  ok "scope=stable：5 条 known-red 缺席、3 条 promoted 用例通过仍为绿"
else
  bad "scope=stable 判定不符（rc=$STABLE_RC）"; sed -n '1,25p' "$STABLE_DIR/report.md"
fi
mkdir -p "$STABLE_DIR/leaked"
"$PYTHON" - "$STABLE_DIR/results/TEST-stable-_app-.xml" "$STABLE_DIR/leaked/TEST-leak-_app-.xml" "$REAL_INVENTORY" <<'PY'
import json, os, sys, xml.etree.ElementTree as ET
inv = json.load(open(sys.argv[3], encoding="utf-8"))
tree = ET.parse(sys.argv[1]); root = tree.getroot()
red = next(e for e in inv["cases"] if e["status"] == "known-red")
node = ET.SubElement(root, "testcase", classname=red["class"], name=red["method"], time="0.01")
node_fail = ET.SubElement(node, "failure")
node_fail.text = red["failure_anchor"] + "：登记首差"
root.set("tests", str(len(list(root))))
os.makedirs(os.path.dirname(sys.argv[2]), exist_ok=True)
tree.write(sys.argv[2], encoding="utf-8", xml_declaration=True)
PY
printf '1\n' > "$STABLE_DIR/leaked.rc"
"$PYTHON" "$SCRIPT" --inventory "$REAL_INVENTORY" --results "$STABLE_DIR/leaked" \
  --gradle-rc-file "$STABLE_DIR/leaked.rc" --scope stable --out "$STABLE_DIR/leaked.md" >/dev/null 2>&1
if [ "$?" = "1" ] && grep -Fq "stable 通道仍执行了清单内 known-red" "$STABLE_DIR/leaked.md"; then
  ok "scope=stable：known-red 漏进 stable 被判红"
else
  bad "scope=stable 未拦住漏进的 known-red"; sed -n '1,25p' "$STABLE_DIR/leaked.md"
fi

log "[24] 仓内基线 XML 与清单登记的 sha256/计数一致"
"$PYTHON" - "$REAL_INVENTORY" "$ROOT" <<'PY'
import hashlib, json, sys, xml.etree.ElementTree as ET
inv = json.load(open(sys.argv[1], encoding="utf-8"))
problems = []
for label, base in (("baseline", inv["baseline"]), ("integrationBaseline", inv.get("integrationBaseline") or {}), ("finalVerification.stable", (inv.get("finalVerification") or {}).get("stable") or {})):
    if not base:
        continue
    path = sys.argv[2] + "/" + (base.get("xmlEvidence") or base["xml"])
    digest = hashlib.sha256(open(path, "rb").read()).hexdigest()
    root = ET.parse(path).getroot()
    cases = list(root.iter("testcase"))
    counts = {
        "tests": len(cases),
        "failed": sum(1 for c in cases if c.find("failure") is not None),
        "errors": sum(1 for c in cases if c.find("error") is not None),
        "skipped": sum(1 for c in cases if c.find("skipped") is not None),
    }
    counts["passed"] = counts["tests"] - counts["failed"] - counts["errors"] - counts["skipped"]
    if digest != base["xmlSha256"]:
        problems.append(f"{label} sha256 不符：{digest}")
    for key, value in counts.items():
        if value != base["counts"][key]:
            problems.append(f"{label} {key}={value} != {base['counts'][key]}")
    print(f"  ✅ {label} XML sha256 一致，{counts}")
if problems:
    print("  ❌ " + "; ".join(problems))
    raise SystemExit(1)
PY
[ "$?" = "0" ] && ok "三份证据 XML（基线、#118、迁回实跑）与清单绑定" || bad "证据 XML 与清单不一致"
