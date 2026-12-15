package com.pim.app.files

import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto

internal fun testProvider(
    id: String = "11111111-1111-4111-8111-111111111111",
    name: String? = "OneDrive",
    isDefault: Boolean? = true,
    provider: String = "onedrive",
): FileProviderDto = FileProviderDto(
    id = id,
    provider = provider,
    status = "connected",
    createdAt = "2026-12-15T00:00:00Z",
    updatedAt = "2026-12-15T00:00:00Z",
    accountName = name,
    isDefault = isDefault,
)

internal fun testItem(
    id: String,
    name: String = "item-$id",
    itemType: String = "file",
    providerId: String = "11111111-1111-4111-8111-111111111111",
    path: String = "/$name",
    indexStatus: String = "indexed",
    size: Long? = 128L,
): FileItemDto = FileItemDto(
    id = id,
    name = name,
    itemType = itemType,
    providerId = providerId,
    path = path,
    externalFileId = "ext-$id",
    indexStatus = indexStatus,
    isDeleted = false,
    createdAt = "2026-12-15T00:00:00Z",
    modifiedAt = "2026-12-15T00:00:00Z",
    syncedAt = "2026-12-15T00:00:00Z",
    size = size,
)
