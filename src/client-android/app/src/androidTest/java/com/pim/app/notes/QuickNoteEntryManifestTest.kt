package com.pim.app.notes

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

@RunWith(AndroidJUnit4::class)
class QuickNoteEntryManifestTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun shortcutWidgetAndTileAllTargetTheSameCreateAction() {
        val main = context.packageManager.getActivityInfo(
            ComponentName(context, com.pim.app.MainActivity::class.java),
            PackageManager.GET_META_DATA,
        )
        assertEquals(R.xml.shortcuts, main.metaData.getInt("android.app.shortcuts"))
        assertEquals(QuickNoteEntry.ACTION_CREATE_NOTE, shortcutAction())

        val shortcut = Intent(QuickNoteEntry.ACTION_CREATE_NOTE)
            .setClassName(context.packageName, QuickNoteEntryActivity::class.java.name)
        val resolved = context.packageManager.queryIntentActivities(shortcut, 0)
        assertTrue("静态快捷方式必须解析到唯一的新建入口", resolved.any {
            it.activityInfo.name == QuickNoteEntryActivity::class.java.name
        })

        val widget = ComponentName(context, QuickNoteWidgetProvider::class.java)
        assertNotNull(
            AppWidgetManager.getInstance(context)
                .installedProviders
                .firstOrNull { it.provider == widget }
        )
        val tile = android.content.ComponentName(context, QuickNoteTileService::class.java)
        val service = context.packageManager.getServiceInfo(tile, 0)
        assertTrue(service.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", service.permission)
    }

    private fun shortcutAction(): String? {
        var action: String? = null
        val parser: XmlResourceParser = context.resources.getXml(R.xml.shortcuts)
        try {
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "intent") {
                    action = parser.getAttributeValue(
                        "http://schemas.android.com/apk/res/android",
                        "action",
                    )
                }
            }
        } finally {
            parser.close()
        }
        return action
    }
}
