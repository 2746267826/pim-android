package com.pim.app.nativework

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

class NativeCalendarViewPreference @Inject constructor(@ApplicationContext context: Context) {
    private val preferences = context.getSharedPreferences("pim_calendar_view", Context.MODE_PRIVATE)

    fun read(): NativeCalendarViewMode {
        val value = preferences.all["view"] as? String
        return NativeCalendarViewMode.entries.firstOrNull { it.name == value } ?: NativeCalendarViewMode.Day
    }

    fun write(mode: NativeCalendarViewMode) {
        preferences.edit().putString("view", mode.name).apply()
    }
}
