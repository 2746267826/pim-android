package com.pim.app.notes

import java.io.Closeable
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 进程内短暂占用登记。清理只读取它，不反过来等待或取消播放、导出或编辑。
 * 进程重启后占用自然消失，持久原件仍按回执与冲突规则处理。
 */
@Singleton
class NoteMaterialUsage @Inject constructor() {
    private val locks = Any()
    private val holds = mutableMapOf<String, Int>()

    fun acquire(key: String): Closeable {
        require(key.isNotBlank())
        synchronized(locks) { holds[key] = (holds[key] ?: 0) + 1 }
        var closed = false
        return Closeable {
            synchronized(locks) {
                if (closed) return@Closeable
                closed = true
                val count = (holds[key] ?: 1) - 1
                if (count <= 0) holds.remove(key) else holds[key] = count
            }
        }
    }

    fun firstHeld(keys: Collection<String>): String? = synchronized(locks) {
        keys.firstOrNull { (holds[it] ?: 0) > 0 }
    }

    fun snapshot(): Map<String, Int> = synchronized(locks) { holds.toMap() }
}
