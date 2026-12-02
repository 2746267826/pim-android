package com.pim.app.ui.theme

import com.pim.app.mobile.logs.StructuredLogRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Routes appearance save failures through the app's real structured diagnostic log. */
@Singleton
class StructuredAppearanceFailureSink @Inject constructor(
    private val logs: StructuredLogRepository,
) : AppearanceFailureSink {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun record(mode: AppearanceMode, cause: Throwable?) {
        scope.launch {
            logs.error(
                operation = "appearance.preference.save",
                message = "外观偏好写入失败：${mode.name}",
                throwable = cause,
                details = mapOf("mode" to mode.name),
            )
        }
    }
}
