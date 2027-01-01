package com.pim.app.notes

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DeferredCloudPhotoSelectionTest {
    @Test
    fun deferredPhotoMustMatchTheCurrentBlockAssetAndSha256() {
        val photo = DeferredCloudPhoto(
            assetId = "11111111-1111-4111-8111-111111111111",
            path = "assets/11111111-1111-4111-8111-111111111111.png",
            fileIndex = 2,
            sha256 = "a".repeat(64),
            sizeBytes = 19,
        )

        assertSame(
            photo,
            selectDeferredCloudPhoto(listOf(photo), photo.assetId, photo.sha256),
        )
        assertNull(selectDeferredCloudPhoto(listOf(photo), photo.assetId, "b".repeat(64)))
        assertNull(selectDeferredCloudPhoto(listOf(photo), "22222222-2222-4222-8222-222222222222", photo.sha256))
    }

    @Test
    fun duplicateDeferredIdentityFailsClosed() {
        val photo = DeferredCloudPhoto(
            assetId = "11111111-1111-4111-8111-111111111111",
            path = "assets/11111111-1111-4111-8111-111111111111.png",
            fileIndex = 2,
            sha256 = "a".repeat(64),
            sizeBytes = 19,
        )

        assertNull(selectDeferredCloudPhoto(listOf(photo, photo), photo.assetId, photo.sha256))
    }
}
