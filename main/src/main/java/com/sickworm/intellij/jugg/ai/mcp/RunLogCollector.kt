package com.sickworm.intellij.jugg.ai.mcp

import com.intellij.openapi.diagnostic.Logger
import org.apache.log4j.Level
import java.util.concurrent.ConcurrentLinkedQueue

@Suppress("UNUSED_PARAMETER")
class RunLogCollector : Logger() {

    private val logs = ConcurrentLinkedQueue<String>()

    fun getAllLogs(): String {
        return logs.joinToString("\n")
    }

    private fun addLog(level: String, message: String, throwable: Throwable? = null) {
        logs.offer("[$level] $message")
        if (logs.size > 100000) {
            logs.poll()
        }
    }

    override fun isDebugEnabled(): Boolean {
        return true
    }

    override fun debug(message: String?) {
    }

    override fun debug(t: Throwable?) {
    }

    override fun debug(message: String?, t: Throwable?) {
    }

    override fun info(message: String?) {
        addLog("INFO", message.orEmpty())
    }

    override fun info(message: String?, t: Throwable?) {
        addLog("INFO", message ?: t?.toString().orEmpty(), t)
    }

    override fun warn(message: String?, t: Throwable?) {
        addLog("WARN", message ?: t?.toString().orEmpty(), t)
    }

    override fun error(message: String?, t: Throwable?, vararg details: String?) {
        val baseMessage = message ?: t?.toString().orEmpty()
        val fullMessage = if (details.isNotEmpty()) {
            "$baseMessage. Details: ${details.filterNotNull().joinToString(", ")}"
        } else {
            baseMessage
        }
        addLog("ERROR", fullMessage, t)
    }

    @Suppress("UnstableApiUsage")
    override fun setLevel(level: Level) {
    }
}
