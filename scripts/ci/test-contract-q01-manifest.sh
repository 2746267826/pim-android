#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# Q01 契约清单与生成物的确定性校验（离线；不联网、不跑 gradle）。
#
# 证明：
#   * client-operations.json 精确包含 GET /api/setup/status 与 POST /api/setup/initialize；
#   * 不再包含公开注册 POST /api/v1/auth/register，也不含 register apiService；
#   * 清单里的每个 operation 都存在于仓内契约，且没有重复；
#   * setup 的请求/响应 schema 形状与生成物类型都存在；
#   * 生成物不再包含公开注册 DTO。
#
# 允许用环境变量覆盖输入，便于在基线提交上采集 RED 证据：
#   PIM_CONTRACT_Q01_CONTRACT / PIM_CONTRACT_Q01_OPERATIONS / PIM_CONTRACT_Q01_GENERATED
# ---------------------------------------------------------------------------
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
# shellcheck source=scripts/ci/python-runtime.sh
. "$HERE/python-runtime.sh"

PYTHON="$(pim_contract_python)" || {
  echo "需要可运行的 Python 3 才能校验契约清单。" >&2
  exit 2
}

CONTRACT="${PIM_CONTRACT_Q01_CONTRACT:-$ROOT/contract/modules/system.json}"
OPERATIONS="${PIM_CONTRACT_Q01_OPERATIONS:-$ROOT/scripts/contract/operations/system.json}"
GENERATED="${PIM_CONTRACT_Q01_GENERATED:-$ROOT/src/client-android/core/src/main/java/com/pim/core/contract/ContractModelsSystem.kt}"

"$PYTHON" - "$CONTRACT" "$OPERATIONS" "$GENERATED" <<'PY'
import json
import pathlib
import sys

contract_path, operations_path, generated_path = (pathlib.Path(arg) for arg in sys.argv[1:4])
failures = []


def check(condition, message):
    if condition:
        print(f"  ✅ {message}")
    else:
        failures.append(message)
        print(f"  ❌ {message}")


def operation_key(entry):
    return f"{entry['method'].upper()} {entry['path']}"


contract = json.loads(contract_path.read_text(encoding="utf-8"))
operations_doc = json.loads(operations_path.read_text(encoding="utf-8"))
entries = operations_doc["operations"]
keys = [operation_key(entry) for entry in entries]

contract_operations = {
    f"{method.upper()} {path}"
    for path, item in contract["paths"].items()
    for method in item
    if method.lower() in {"get", "post", "put", "delete", "patch", "head", "options"}
}

print("== Q01 操作清单 ==")
status_entries = [
    entry for entry in entries
    if entry["method"].upper() == "GET" and entry["path"] == "/api/setup/status"
]
initialize_entries = [
    entry for entry in entries
    if entry["method"].upper() == "POST" and entry["path"] == "/api/setup/initialize"
]
check(len(status_entries) == 1, "operation 清单精确包含一次 GET /api/setup/status")
check(len(initialize_entries) == 1, "operation 清单精确包含一次 POST /api/setup/initialize")
check(
    not any(operation_key(entry) == "POST /api/v1/auth/register" for entry in entries),
    "operation 清单不再包含公开注册 POST /api/v1/auth/register",
)
check(
    not any(entry.get("apiService") == "register" for entry in entries),
    "operation 清单不再包含 apiService=register",
)
check(len(keys) == len(set(keys)), "operation 清单没有重复 operation")

missing = sorted(set(keys) - contract_operations)
check(not missing, f"operation 清单的每个端点都存在于契约（缺失：{missing or '无'}）")

print("")
print("== Q01 setup schema ==")
schemas = contract["components"]["schemas"]
status_schema = schemas.get("SetupStatusResponse", {})
check(status_schema.get("type") == "object", "SetupStatusResponse 是 object")
check(status_schema.get("required") == ["needsSetup"], "SetupStatusResponse 只要求 needsSetup")
check(
    status_schema.get("properties", {}).get("needsSetup", {}).get("type") == "boolean",
    "SetupStatusResponse.needsSetup 是 boolean",
)

initialize_schema = schemas.get("SetupInitializeRequest", {})
expected_initialize_fields = {"token", "username", "password"}
check(
    set(initialize_schema.get("required", [])) == expected_initialize_fields,
    "SetupInitializeRequest 要求 token/username/password",
)
check(
    set(initialize_schema.get("properties", {})) == expected_initialize_fields,
    "SetupInitializeRequest 只声明 token/username/password",
)

status_operation = contract["paths"].get("/api/setup/status", {}).get("get", {})
status_ref = (
    status_operation.get("responses", {})
    .get("200", {})
    .get("content", {})
    .get("application/json", {})
    .get("schema", {})
    .get("$ref")
)
check(
    status_ref == "#/components/schemas/SetupStatusResponse",
    "GET /api/setup/status 的 200 直接返回 SetupStatusResponse",
)

initialize_operation = contract["paths"].get("/api/setup/initialize", {}).get("post", {})
request_ref = (
    initialize_operation.get("requestBody", {})
    .get("content", {})
    .get("application/json", {})
    .get("schema", {})
    .get("$ref")
)
check(
    request_ref == "#/components/schemas/SetupInitializeRequest",
    "POST /api/setup/initialize 的请求体是 SetupInitializeRequest",
)
response_ref = (
    initialize_operation.get("responses", {})
    .get("201", {})
    .get("content", {})
    .get("application/json", {})
    .get("schema", {})
    .get("$ref")
)
check(
    response_ref == "#/components/schemas/StringApiResponse",
    "POST /api/setup/initialize 的 201 是 StringApiResponse",
)

print("")
print("== 生成物 ==")
generated = generated_path.read_text(encoding="utf-8")
for type_name in ("SetupInitializeRequest", "SetupStatusResponse"):
    check(f"data class {type_name}(" in generated, f"生成物包含 {type_name}")
check("data class RegisterRequest(" not in generated, "生成物不再包含公开注册 RegisterRequest")

if failures:
    print("")
    print(f"结果：失败 {len(failures)} 项。")
    sys.exit(1)
print("")
print("结果：全部通过。")
PY
