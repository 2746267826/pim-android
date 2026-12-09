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

    fun readLayers(): Set<NativeCalendarLayer> {
        val saved = preferences.all["visible_layers"] as? Set<*> ?: return NativeCalendarLayer.all
        val layers = NativeCalendarLayer.entries.filterTo(mutableSetOf()) { it.tag in saved }
        return if (layers.size == saved.size) layers else NativeCalendarLayer.all
    }

    fun writeLayers(layers: Set<NativeCalendarLayer>) {
        preferences.edit().putStringSet("visible_layers", layers.mapTo(mutableSetOf()) { it.tag }).apply()
    }

    fun write(mode: NativeCalendarViewMode) {
        preferences.edit().putString("view", mode.name).apply()
    }
}
