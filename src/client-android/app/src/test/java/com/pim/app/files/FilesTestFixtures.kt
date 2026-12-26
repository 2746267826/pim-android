package com.pim.app.files

import com.pim.core.contract.FileItemDto
import com.pim.core.contract.FileProviderDto
import com.pim.core.contract.StorageSnapshotDto
import com.pim.core.contract.StorageUsageBreakdown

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

internal fun testStorageSnapshot(
    providerId: String = "11111111-1111-4111-8111-111111111111",
    provider: String = "local",
    usedBytes: Long? = 1024L,
    quotaBytes: Long? = 4096L,
    remainingBytes: Long? = 3072L,
    allocatableBytes: Long? = 2048L,
    verificationIssue: String? = null,
    state: String = "connected",
): StorageSnapshotDto = StorageSnapshotDto(
    accountName = if (provider == "local") "内置存储（服务器）" else "account-a",
    allocatableBytes = allocatableBytes,
    breakdown = StorageUsageBreakdown(
        fileBytes = 128L,
        legacyNoteBytes = 128L,
        noteBytes = 128L,
        otherBytes = 128L,
        recycledBytes = 128L,
        shareBytes = 128L,
        sharedBytes = 128L,
        transferBytes = 128L,
    ),
    driveBytes = null,
    measurementScope = if (provider == "local") "pim-server-account" else "google-account",
    objectCount = 8,
    objectQuota = 100_000,
    overLimitBytes = null,
    provider = provider,
    providerId = providerId,
    quotaBytes = quotaBytes,
    quotaState = null,
    refreshedAt = "2026-12-15T00:00:00Z",
    remainingBytes = remainingBytes,
    reservedBytes = 1024L,
    state = state,
    trashBytes = null,
    usedBytes = usedBytes,
    verificationIssue = verificationIssue,
)
