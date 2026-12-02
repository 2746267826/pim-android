package com.pim.app.notes

import java.io.Closeable
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 进程内短暂占用登记。清理只读取它，不反过来等待或取消播放、导出或编辑。
 * 进程重启后占用自然消失，持久原件仍按回执与冲突规则处理。
 *
 * 清理在最终复核后通过 [beginRetirement] 在同一把锁内同时完成“无占用”检查并把相关键
 * 标为正在退出。此后新的播放/导出/编辑登记会收到 [NoteMaterialBusyException]，不能再
 * 拿到一份即将被提交删除的原件；清理回滚时必须关闭返回的 [Retiring] 恢复登记。
 */
@Singleton
class NoteMaterialUsage @Inject constructor() {
    private val locks = Any()
    private val holds = mutableMapOf<String, Int>()
    private val retiring = mutableSetOf<String>()

    class Retiring internal constructor(
        private val keys: List<String>,
        private val owner: NoteMaterialUsage,
    ) : Closeable {
        private var closed = false

        override fun close() {
            if (closed) return
            closed = true
            owner.endRetirement(keys)
        }
    }

    fun acquire(key: String): Closeable {
        require(key.isNotBlank())
        synchronized(locks) {
            if (key in retiring) throw NoteMaterialBusyException(key)
            holds[key] = (holds[key] ?: 0) + 1
        }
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

    /**
     * 原子复核并关闭新登记。任何一个键已有占用或已在退出中时返回 null，调用方必须
     * 保留原件；成功返回的 [Retiring] 在删除提交完成或回滚后必须关闭。
     */
    fun beginRetirement(keys: Collection<String>): Retiring? = synchronized(locks) {
        val distinct = keys.filter { it.isNotBlank() }.distinct()
        if (distinct.any { (holds[it] ?: 0) > 0 || it in retiring }) return@synchronized null
        retiring += distinct
        Retiring(distinct, this)
    }

    internal fun endRetirement(keys: Collection<String>) {
        synchronized(locks) { retiring.removeAll(keys.toSet()) }
    }

    fun firstHeld(keys: Collection<String>): String? = synchronized(locks) {
        keys.firstOrNull { (holds[it] ?: 0) > 0 }
    }

    fun snapshot(): Map<String, Int> = synchronized(locks) { holds.toMap() }
}

class NoteMaterialBusyException(key: String) :
    IllegalStateException("该笔记材料正在完成本机清理，请稍后重试：$key")
