package com.pim.app

import androidx.core.content.FileProvider

/**
 * Robolectric reuses a sandbox across test classes, but each test gets a fresh cache dir.
 * FileProvider keeps its parsed path roots in a static cache keyed by authority, so a later
 * test would otherwise resolve paths against a stale cache directory from an earlier test.
 */
internal fun resetFileProviderPathCache() {
    val field = FileProvider::class.java.getDeclaredField("sCache")
    field.isAccessible = true
    (field.get(null) as? MutableMap<*, *>)?.clear()
}
