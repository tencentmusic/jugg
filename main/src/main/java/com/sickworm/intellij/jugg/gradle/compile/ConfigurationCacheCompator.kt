package com.sickworm.intellij.jugg.gradle.compile

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.logger.getInstance
import java.io.File
import java.util.Properties

/**
 * Disables Gradle configuration cache when project or user gradle.properties enables it.
 */
@Suppress("unused")
object ConfigurationCacheCompatHelper {

    // works on gradle 8.1+.
    const val CONFIGURATION_CACHE_ARG = "org.gradle.configuration-cache"
    const val CONFIGURATION_CACHE_WARN_ONLY_ARG = "org.gradle.configuration-cache.problems" // yes, it's different

    // works in gradle 7.0 ~ 8.x.
    const val OLD_CONFIGURATION_CACHE_ARG = "org.gradle.unsafe.configuration-cache"
    const val OLD_CONFIGURATION_CACHE_WARN_ONLY_ARG = "org.gradle.unsafe.configuration-cache-problems" // yes, it's different

    private const val CONFIGURATION_CACHE_CLI_FLAG = "--configuration-cache"
    private const val NO_CONFIGURATION_CACHE_CLI_FLAG = "--no-configuration-cache"
    private const val CONFIGURATION_CACHE_PROBLEMS_CLI_FLAG = "--configuration-cache-problems"
    private const val GRADLE_USER_HOME_ENV = "GRADLE_USER_HOME"
    private const val GRADLE_USER_HOME_SYS_PROP = "gradle.user.home"
    private val GRADLE_EXECUTABLES = setOf("gradle", "gradlew", "gradle.bat", "gradlew.bat")

    fun getDisableArgsIfEnabled(
        projectDir: File,
        compileCommand: String,
        loggerArg: Logger? = null,
        compileEnv: List<String>? = null,
        includeUserGradleProperties: Boolean = true,
    ): String {
        val logger = loggerArg?.getInstance("ConfigurationCacheCompatHelper")
        val gradleArgs = extractGradleArgs(compileCommand)
        if (hasExplicitConfigurationCacheArg(gradleArgs)) {
            logger?.debug("isNeedAddArg compileCommand $compileCommand explicitly specifies configuration cache options")
            return ""
        }

        val effectiveProjectDir = resolveProjectDir(projectDir, gradleArgs)
        val propertiesFiles = mutableListOf(File(effectiveProjectDir, "gradle.properties"))
        if (includeUserGradleProperties) {
            // Gradle user home properties override project gradle.properties, so append after project.
            resolveGradleUserHome(effectiveProjectDir, gradleArgs, compileEnv)?.let { userHome ->
                propertiesFiles.add(File(userHome, "gradle.properties"))
            }
        }

        var isCacheEnable: String? = null
        var isOldCacheEnable: String? = null
        var hasExistingProperties = false
        for (propertiesFile in propertiesFiles) {
            if (!propertiesFile.isFile) {
                logger?.debug("isNeedAddArg gradlePropertiesFile $propertiesFile not exists")
                continue
            }
            hasExistingProperties = true
            try {
                val properties = Properties()
                propertiesFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    properties.load(reader)
                }
                properties.getProperty(CONFIGURATION_CACHE_ARG)?.let { isCacheEnable = it.trim() }
                properties.getProperty(OLD_CONFIGURATION_CACHE_ARG)?.let { isOldCacheEnable = it.trim() }
            } catch (e: Exception) {
                logger?.debug("isNeedAddArg failed to read $propertiesFile", e)
            }
        }

        if (!hasExistingProperties) {
            return ""
        }

        logger?.debug("isNeedAddArg isCacheEnable $isCacheEnable, isOldCacheEnable $isOldCacheEnable")
        val disableArgs = mutableListOf<String>()
        if (isCacheEnable.equals("true", ignoreCase = true)) {
            disableArgs.add("-D$CONFIGURATION_CACHE_ARG=false")
        }
        if (isOldCacheEnable.equals("true", ignoreCase = true)) {
            disableArgs.add("-D$OLD_CONFIGURATION_CACHE_ARG=false")
        }
        return if (disableArgs.isEmpty()) "" else " ${disableArgs.joinToString(" ")}"
    }

    private fun hasExplicitConfigurationCacheArg(gradleArgs: List<String>): Boolean {
        return gradleArgs.any { token ->
            token == CONFIGURATION_CACHE_CLI_FLAG ||
                    token == NO_CONFIGURATION_CACHE_CLI_FLAG ||
                    token == CONFIGURATION_CACHE_PROBLEMS_CLI_FLAG ||
                    token.startsWith("$CONFIGURATION_CACHE_PROBLEMS_CLI_FLAG=") ||
                    token.contains(CONFIGURATION_CACHE_ARG) ||
                    token.contains(CONFIGURATION_CACHE_WARN_ONLY_ARG) ||
                    token.contains(OLD_CONFIGURATION_CACHE_ARG) ||
                    token.contains(OLD_CONFIGURATION_CACHE_WARN_ONLY_ARG)
        }
    }

    private fun resolveProjectDir(defaultProjectDir: File, gradleArgs: List<String>): File {
        var cliProjectDir: String? = null
        var index = 0
        while (index < gradleArgs.size) {
            val token = gradleArgs[index]
            when {
                token == "-p" || token == "--project-dir" -> {
                    cliProjectDir = gradleArgs.getOrNull(index + 1)?.takeIf { it.isNotBlank() }
                    index += 2
                }
                token.startsWith("--project-dir=") -> {
                    cliProjectDir = token.substringAfter('=').takeIf { it.isNotBlank() }
                    index++
                }
                else -> index++
            }
        }
        return cliProjectDir?.let { resolveDirectoryPath(it, defaultProjectDir) } ?: defaultProjectDir
    }

    private fun resolveGradleUserHome(
        projectDir: File,
        gradleArgs: List<String>,
        compileEnv: List<String>?,
    ): File? {
        var cliFlagHome: String? = null
        var cliSysPropHome: String? = null
        var index = 0
        while (index < gradleArgs.size) {
            val token = gradleArgs[index]
            when {
                token == "-g" || token == "--gradle-user-home" -> {
                    cliFlagHome = gradleArgs.getOrNull(index + 1)?.takeIf { it.isNotBlank() }
                    index += 2
                }
                token.startsWith("--gradle-user-home=") -> {
                    cliFlagHome = token.substringAfter('=').takeIf { it.isNotBlank() }
                    index++
                }
                token.startsWith("-D$GRADLE_USER_HOME_SYS_PROP=") -> {
                    cliSysPropHome = token.substringAfter('=').takeIf { it.isNotBlank() }
                    index++
                }
                token.startsWith("--system-prop=$GRADLE_USER_HOME_SYS_PROP=") -> {
                    cliSysPropHome = token.substringAfter("$GRADLE_USER_HOME_SYS_PROP=").takeIf { it.isNotBlank() }
                    index++
                }
                token == "-D" || token == "--system-prop" -> {
                    val value = gradleArgs.getOrNull(index + 1)
                    if (value != null && value.startsWith("$GRADLE_USER_HOME_SYS_PROP=")) {
                        cliSysPropHome = value.substringAfter('=').takeIf { it.isNotBlank() }
                    }
                    index += 2
                }
                else -> index++
            }
        }

        val cliHome = cliFlagHome ?: cliSysPropHome
        if (cliHome != null) {
            return resolveDirectoryPath(cliHome, projectDir)
        }

        val envHome = readGradleUserHomeFromEnv(compileEnv)
        if (envHome != null) {
            return resolveDirectoryPath(envHome, projectDir)
        }

        val userHome = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
        return File(userHome, ".gradle")
    }

    private fun readGradleUserHomeFromEnv(compileEnv: List<String>?): String? {
        if (!compileEnv.isNullOrEmpty()) {
            var resolved: String? = null
            for (entry in compileEnv) {
                val separator = entry.indexOf('=')
                if (separator <= 0) continue
                val key = entry.substring(0, separator)
                if (key.equals(GRADLE_USER_HOME_ENV, ignoreCase = isWindows)) {
                    resolved = entry.substring(separator + 1).trim().takeIf { it.isNotEmpty() }
                }
            }
            return resolved
        }
        return System.getenv(GRADLE_USER_HOME_ENV)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun resolveDirectoryPath(rawPath: String, baseDir: File): File {
        val trimmed = rawPath.trim()
        val expanded = expandLeadingTilde(trimmed)
        val file = File(expanded)
        return if (file.isAbsolute) file else File(baseDir, expanded)
    }

    private fun expandLeadingTilde(path: String): String {
        val userHome = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return path
        return when {
            path == "~" -> userHome
            path.startsWith("~/") || path.startsWith("~\\") -> "$userHome${path.substring(1)}"
            else -> path
        }
    }

    private fun extractGradleArgs(compileCommand: String): List<String> {
        val tokens = tokenizeCommand(compileCommand)
        val executableIndex = tokens.indexOfLast { token ->
            token.substringAfterLast('/').substringAfterLast('\\').lowercase() in GRADLE_EXECUTABLES
        }
        return if (executableIndex >= 0) {
            tokens.drop(executableIndex + 1)
        } else {
            tokens
        }
    }

    private fun tokenizeCommand(command: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var index = 0
        while (index < command.length) {
            val ch = command[index]
            if (quote != null) {
                if (quote == '"' && ch == '\\' && index + 1 < command.length) {
                    val next = command[index + 1]
                    if (next == '"' || (!isWindows && next == '\\')) {
                        current.append(next)
                        index += 2
                        continue
                    }
                }
                if (ch == quote) {
                    quote = null
                } else {
                    current.append(ch)
                }
                index++
                continue
            }
            when {
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    index++
                }
                !isWindows && ch == '\\' && index + 1 < command.length -> {
                    current.append(command[index + 1])
                    index += 2
                }
                ch.isWhitespace() -> {
                    if (current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.setLength(0)
                    }
                    index++
                }
                else -> {
                    current.append(ch)
                    index++
                }
            }
        }
        if (current.isNotEmpty()) {
            tokens.add(current.toString())
        }
        return tokens
    }
}