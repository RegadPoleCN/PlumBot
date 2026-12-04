// SPDX-FileCopyrightText: 2026 RegadPoleCN
// SPDX-License-Identifier: AGPL-3.0-or-later

package me.regadpole.plumbot

import me.regadpole.plumbot.api.platform.LogLevel
import me.regadpole.plumbot.api.platform.PlatformTaskHandle
import me.regadpole.plumbot.config.LoggingConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.io.path.pathString

class DebugProvider(private val plugin: PlumBot) {
    // 双端队列：写盘失败时按原序放回，不丢批次；积压超上限丢弃最旧日志防无限膨胀。
    private val loggerList = ConcurrentLinkedDeque<String>()
    private val diskWriteLock = ReentrantLock()

    private lateinit var loggerFile: File

    @Volatile
    private var initialized = false

    @Volatile
    private var timerHandle: PlatformTaskHandle? = null

    @Volatile
    private var fileLevel: LogLevel = LogLevel.DEBUG

    @Volatile
    private var maxSizeBytes: Long = DEFAULT_MAX_SIZE_MB * 1024L * 1024L

    @Volatile
    private var maxFiles: Int = DEFAULT_MAX_FILES

    /**
     * debug 是否真正启用（文件 sink 已打开）。
     *
     * 平台层不再用它决定控制台是否显示 DEBUG：控制台由 logging.console / hytale.console_debug
     * 独立控制，这里只表示 debug.log 文件 sink 的状态。
     */
    val isEnabled: Boolean get() = initialized

    fun load() {
        val config = plugin.config
        // 配置级别非法时由 platform.configureLogging 统一告警，避免启动时重复 WARN 两次。
        val logging = LoggingConfig.from(config)
        if (!logging.fileEnabled) return

        val filePath = logging.filePath.replace("%plugin_folder%", plugin.dataDirectory.pathString)
        loggerFile = File(filePath)
        loggerFile.parentFile?.mkdirs()
        fileLevel = logging.fileLevel
        maxSizeBytes = logging.maxSizeMb * 1024L * 1024L
        maxFiles = logging.maxFiles

        val saveInterval = config.getLong("debug", "save_interval")
        if (saveInterval >= 1L) {
            // 绑定任务句柄，采用标准 Duration，避免时间单位混淆
            val handle = plugin.platform.scheduler.runRepeatingAsync(
                kotlin.time.Duration.ZERO,
                kotlin.time.Duration.parse("${saveInterval}s")
            ) {
                flushLogsToDisk()
            }
            timerHandle = handle
        }
        initialized = true
    }

    fun unload() {
        if (!initialized) return

        timerHandle?.cancel()
        timerHandle = null

        flushLogsToDisk()
        initialized = false
    }

    fun reload() {
        if (initialized) {
            unload()
        }
        load()
    }

    /** 兼容旧调用：默认按 INFO 级别写入文件。 */
    fun log(message: String) = log(LogLevel.INFO, message)

    /** 文件 sink 入口：按 logging.file.level 过滤，与平台控制台阈值无关。 */
    fun log(level: LogLevel, message: String) {
        if (!initialized || !::loggerFile.isInitialized) return
        if (level.ordinal < fileLevel.ordinal) return

        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date())
        val entry = "[$time] $message\n"
        val saveInterval = runCatching { plugin.config.getLong("debug", "save_interval") }.getOrDefault(0L)

        if (saveInterval == 0L) {
            // 实时写入：互斥锁保护，防止多协程写坏文件或 Windows 报占用异常
            diskWriteLock.withLock {
                try {
                    appendWithRotation(listOf(entry))
                } catch (e: Exception) {
                    System.err.println("[PlumBot-Debug] 实时写入日志失败: ${e.message}")
                }
            }
        } else {
            loggerList.addLast(entry)
            while (loggerList.size > MAX_BACKLOG) {
                loggerList.pollFirst()
            }
        }
    }

    private fun flushLogsToDisk() {
        if (!::loggerFile.isInitialized) return
        if (loggerList.isEmpty()) return

        diskWriteLock.withLock {
            val logs = ArrayList<String>()
            while (true) {
                val entry = loggerList.pollFirst() ?: break
                logs.add(entry)
            }
            if (logs.isNotEmpty()) {
                try {
                    appendWithRotation(logs)
                } catch (e: Exception) {
                    // 写失败按原序放回队首，下一周期重试；不放回会让排查时段整段空白。
                    for (i in logs.indices.reversed()) {
                        loggerList.addFirst(logs[i])
                    }
                    System.err.println("[PlumBot-Debug] 批量落盘日志失败: " + e.message)
                }
            }
        }
    }

    /** 写入前按当前文件大小轮转；max_files <= 1 时只保留当前文件。 */
    private fun appendWithRotation(entries: List<String>) {
        val text = entries.joinToString("")
        val incoming = text.toByteArray(Charsets.UTF_8).size.toLong()
        rotateIfNeeded(incoming)
        loggerFile.appendText(text)
    }

    private fun rotateIfNeeded(incomingBytes: Long) {
        if (maxSizeBytes <= 0L || loggerFile.length() + incomingBytes <= maxSizeBytes) return
        val basePath = loggerFile.toPath()
        if (maxFiles <= 1) {
            loggerFile.writeText("")
            return
        }
        val oldest = File(basePath.toString() + "." + (maxFiles - 1))
        if (oldest.exists()) oldest.delete()
        for (index in maxFiles - 2 downTo 1) {
            val source = File(basePath.toString() + "." + index)
            if (source.exists()) {
                source.renameTo(File(basePath.toString() + "." + (index + 1)))
            }
        }
        if (loggerFile.exists()) {
            loggerFile.renameTo(File(basePath.toString() + ".1"))
        }
        loggerFile = File(basePath.toString())
    }

    private companion object {
        /** 待写盘积压上限：超出即丢最旧日志，防止磁盘长时间不可写时内存无限膨胀。 */
        private const val MAX_BACKLOG = 50_000

        private const val DEFAULT_MAX_SIZE_MB = 20L
        private const val DEFAULT_MAX_FILES = 5
    }
}
