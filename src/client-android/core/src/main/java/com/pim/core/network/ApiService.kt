package com.pim.core.network

/**
 * 与 `pim-api` 的接口边界。
 *
 * 请求/响应类型全部来自 `com.pim.core.contract`（由 `contract/modules/` 生成，
 * 见 `scripts/contract/generate-kotlin.py`）—— 字段名/类型写错会在编译期报错。
 * 路径与查询参数由 `verifyContractEndpoints` 在编译期对照契约校验（不存在的端点/参数直接编译失败），
 * 生成物本身另有一致性门禁 `scripts/ci/check-contract-kotlin.sh`。
 *
 * 需要契约里没有的端点时：不要在这里加方法，按 `AGENTS.md` 的「接口契约与门禁」把需求交给后端。
 */
interface ApiService :
    AdminApi,
    AuthApi,
    CalendarApi,
    DevicesApi,
    MobileApi,
    NativeNotesApi,
    OperationsApi,
    PcApi,
    QuickNotesApi,
    SystemApi,
    WorkspaceApi
