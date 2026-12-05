package com.sickworm.intellij.jugg.ai.skills

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.ai.skills.agents.InstallAgents
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import com.sickworm.intellij.jugg.project.runtime.withGlobalResourceLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.OverlappingFileLockException
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Auto-updates the Jugg CLI (~/.jugg/bin) and installed skill directories
 * when the plugin bundles a newer skill version. Skips if bin dir does not exist.
 * Version is tracked via ~/.jugg/skills/jugg-android-dev-loop/SKILL.md.
 */
object JuggCliAutoUpdater {

    private const val SKILL_NAME = "jugg-android-dev-loop"
    private const val SKILLS_BUNDLE_ZIP_RESOURCE = "docs/skills/docs-skills.zip"
    private const val SKILL_ROOT_PREFIX = "$SKILL_NAME/"
    private const val LOCAL_SKILL_MD_ENTRY = "SKILL.md"
    private const val BUNDLED_SKILL_MD_ENTRY = "${SKILL_ROOT_PREFIX}SKILL.md"
    private const val SCRIPTS_PREFIX = "${SKILL_ROOT_PREFIX}scripts/"
    private val SKILL_VERSION_REGEX = Regex("""^version:\s*([^\s]+)""", RegexOption.MULTILINE)
    private const val STANDALONE_BOOTSTRAP_MAIN = "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap"
    private const val JUGG_ROOT_ARGUMENT = "-Djugg.root.dir="
    private const val STOP_ALL_ARGUMENT = "--stop-all"
    private const val VERIFY_ARGUMENT = "--verify"
    private val MCP_PORT_RANGE = 12320..12329
    private const val PROBE_CONNECT_TIMEOUT_MS = 500
    private const val PROBE_READ_TIMEOUT_MS = 1000
    private val GSON = Gson()
    private var isNeedCheckAndUpdate = false

    fun resetForTest() {
        isNeedCheckAndUpdate = false
    }

    @Synchronized
    fun checkAndUpdate(logger: Logger, userHome: File = File(System.getProperty("user.home"))) {
        if (isNeedCheckAndUpdate) {
            logger.debug("Already auto-update check")
            return
        }
        isNeedCheckAndUpdate = true

        val juggRoot = JuggGlobalPathManager.rootDir
        var updated = false
        withGlobalResourceLock("Auto update Jugg CLI") {
            val binDir = JuggGlobalPathManager.binDir
            if (!binDir.exists()) {
                logger.info("Jugg CLI bin dir not found, skipping auto-update")
                return@withGlobalResourceLock
            }
            val juggSkillDir = File(JuggGlobalPathManager.skillsDir, SKILL_NAME)
            val bundledVersion = readVersionFromZip()
            if (bundledVersion == null) {
                logger.warn("Failed to read bundled skill version, skipping auto-update")
                return@withGlobalResourceLock
            }
            val localVersion = readVersionFromLocal(juggSkillDir) ?: "0.0.0"
            if (compareVersion(bundledVersion, localVersion) <= 0) {
                logger.info("Jugg CLI is up to date (local=$localVersion, bundled=$bundledVersion)")
                return@withGlobalResourceLock
            }
            logger.info("Updating Jugg CLI: $localVersion -> $bundledVersion")
            updateBinDir(binDir)
            setExecutable(binDir)
            updateJuggSkillDir(juggSkillDir)

            val installedClients = detectInstalledClients(userHome)
            if (installedClients.isNotEmpty()) {
                JuggSkillInstaller.install(File("."), installedClients, logger, userHome)
            }
            updated = true
            logger.info("Jugg CLI auto-update completed")
        }
        if (updated) {
            stopIdleStandaloneDaemons(juggRoot, logger)
        }
    }

    /** Reads version from SKILL.md in the bundled zip resource. */
    fun readVersionFromZip(): String? {
        val stream = JuggCliAutoUpdater::class.java.classLoader
            .getResourceAsStream(SKILLS_BUNDLE_ZIP_RESOURCE) ?: return null
        return ZipInputStream(stream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == BUNDLED_SKILL_MD_ENTRY) {
                    return@use extractSkillVersion(zip.readBytes().toString(Charsets.UTF_8))
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
            null
        }
    }

    /** Reads version from SKILL.md in the local skill dir. */
    fun readVersionFromLocal(skillDir: File): String? {
        val skillMd = File(skillDir, LOCAL_SKILL_MD_ENTRY)
        if (!skillMd.exists()) return null
        return extractSkillVersion(skillMd.readText())
    }

    private fun extractSkillVersion(content: String): String? {
        return SKILL_VERSION_REGEX.find(content)?.groupValues?.get(1)
    }

    /**
     * Detects which AI clients already have the skill installed,
     * by checking existence of their skill directories.
     */
    fun detectInstalledClients(userHome: File): Set<InstallClient> {
        return InstallClient.values().filter { client ->
            skillDirsForClient(client, userHome).any { it.exists() }
        }.toSet()
    }

    private fun skillDirsForClient(client: InstallClient, userHome: File): List<File> {
        val agent = InstallAgents.resolveAgentInstaller(client)
        val dirs = mutableListOf(
            File(agent.resolvePrimarySkillRoot(userHome), SKILL_NAME)
        )
        dirs.addAll(
            agent.resolveInternalSkillHomes(userHome)
                .map { internalHome -> File(internalHome, "skills/$SKILL_NAME") }
        )
        return dirs
    }

    private fun setExecutable(binDir: File) {
        File(binDir, "jugg").takeIf { it.exists() }?.setExecutable(true, false)
        File(binDir, "jugg.py").takeIf { it.exists() }?.setExecutable(true, false)
    }

    /**
     * Overwrites binDir with scripts/ content from the bundled zip.
     */
    private fun updateBinDir(binDir: File) {
        binDir.deleteRecursively()
        binDir.mkdirs()
        val stream = JuggCliAutoUpdater::class.java.classLoader
            .getResourceAsStream(SKILLS_BUNDLE_ZIP_RESOURCE)
            ?: throw IOException("Bundled zip resource not found: $SKILLS_BUNDLE_ZIP_RESOURCE")
        ZipInputStream(stream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name.startsWith(SCRIPTS_PREFIX) && !entry.isDirectory) {
                    val outFile = File(binDir, entry.name.removePrefix(SCRIPTS_PREFIX))
                    val canonicalParent = binDir.canonicalPath + File.separator
                    if (!outFile.canonicalPath.startsWith(canonicalParent)) {
                        throw IOException("Invalid zip entry path: ${entry.name}")
                    }
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { zip.copyTo(it) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    /** Overwrites ~/.jugg/skills/jugg-android-dev-loop/ with full skill content from bundled zip. */
    private fun updateJuggSkillDir(skillDir: File) {
        skillDir.deleteRecursively()
        skillDir.mkdirs()
        val stream = JuggCliAutoUpdater::class.java.classLoader
            .getResourceAsStream(SKILLS_BUNDLE_ZIP_RESOURCE)
            ?: throw IOException("Bundled zip resource not found: $SKILLS_BUNDLE_ZIP_RESOURCE")
        ZipInputStream(stream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name.startsWith(SKILL_ROOT_PREFIX)) {
                    val relativePath = entry.name.removePrefix(SKILL_ROOT_PREFIX)
                    if (relativePath.isNotEmpty()) {
                        val outFile = File(skillDir, relativePath)
                        val canonicalParent = skillDir.canonicalPath + File.separator
                        if (!outFile.canonicalPath.startsWith(canonicalParent)) {
                            throw IOException("Invalid zip entry path: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { zip.copyTo(it) }
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun compareVersion(a: String, b: String): Int {
        val cleanA = a.replace("-SNAPSHOT", "")
        val cleanB = b.replace("-SNAPSHOT", "")

        val (versionA, suffixA) = parseVersionAndSuffix(cleanA)
        val (versionB, suffixB) = parseVersionAndSuffix(cleanB)

        val versionResult = compareVersionNumbers(versionA, versionB)
        if (versionResult != 0) {
            return versionResult
        }
        return compareSuffix(suffixA, suffixB)
    }

    private fun parseVersionAndSuffix(version: String): Pair<String, String> {
        val parts = version.split("-", limit = 2)
        return if (parts.size == 2) {
            parts[0] to parts[1]
        } else {
            parts[0] to ""
        }
    }

    private fun compareVersionNumbers(a: String, b: String): Int {
        val partsA = a.split(".").map { it.toIntOrNull() ?: 0 }
        val partsB = b.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLength = maxOf(partsA.size, partsB.size)
        for (index in 0 until maxLength) {
            val partA = if (index < partsA.size) partsA[index] else 0
            val partB = if (index < partsB.size) partsB[index] else 0
            if (partA != partB) {
                return partA.compareTo(partB)
            }
        }
        return 0
    }

    private fun compareSuffix(a: String, b: String): Int {
        val priorityA = suffixPriority(a)
        val priorityB = suffixPriority(b)
        if (priorityA != priorityB) {
            return priorityA.compareTo(priorityB)
        }
        return if (a.startsWith("rc") && b.startsWith("rc")) {
            val rcNumA = a.substring(2).toIntOrNull() ?: 0
            val rcNumB = b.substring(2).toIntOrNull() ?: 0
            rcNumA.compareTo(rcNumB)
        } else {
            a.compareTo(b)
        }
    }

    private fun suffixPriority(suffix: String): Int {
        return when {
            suffix.isEmpty() -> 3
            suffix.startsWith("rc") -> 2
            suffix.startsWith("feature") -> 1
            else -> 0
        }
    }

    /** Best-effort graceful stop for idle standalone daemons under the same Jugg root. */
    private fun stopIdleStandaloneDaemons(juggRoot: File, logger: Logger) {
        runCatching {
            val daemons = findStandaloneDaemons(juggRoot)
            if (daemons.isEmpty()) return

            val standalonePorts = MCP_PORT_RANGE.filter { isStandalonePort(it) }
            if (standalonePorts.size != daemons.size) {
                logger.info("Skip stopping standalone daemons after skill update: " +
                        "running=${daemons.size}, discoveredPorts=${standalonePorts.size}")
                return
            }
            if (!standalonePorts.all { isStandalonePortIdle(it) }) {
                logger.info("Skip stopping standalone daemons after skill update: " +
                        "active task detected")
                return
            }

            val stoppedPids = daemons.filter { it.destroy() }.map { it.pid() }
            logger.info("Requested graceful stop for idle standalone daemons after skill update: " +
                    "pids=$stoppedPids")
        }.onFailure { error ->
            logger.debug("Best-effort stop of idle standalone daemons skipped: ${error.message}", error)
        }
    }

    internal fun findStandaloneDaemons(juggRoot: File): List<ProcessHandle> {
        val currentPid = ProcessHandle.current().pid()
        val targetRoot = juggRoot.canonicalFile
        val discovered = LinkedHashMap<Long, ProcessHandle>()
        // Primary cross-platform discovery via active process leases (works on Windows where ProcessHandle arguments are empty).
        JuggProcessLease.liveProcesses("standalone", targetRoot)
            .filter { it != currentPid }
            .forEach { pid ->
                ProcessHandle.of(pid).orElse(null)?.takeIf { it.isAlive }?.let { discovered[pid] = it }
            }
        ProcessHandle.allProcesses().use { processes ->
            processes.iterator().asSequence().filter { process ->
                process.pid() != currentPid && isStandaloneDaemon(process, targetRoot)
            }.forEach { process ->
                discovered.putIfAbsent(process.pid(), process)
            }
        }
        return discovered.values.sortedBy { it.pid() }
    }

    internal fun isStandaloneDaemon(process: ProcessHandle, targetRoot: File): Boolean {
        val arguments = extractProcessArguments(process.info())
        if (STANDALONE_BOOTSTRAP_MAIN !in arguments) return false
        if (STOP_ALL_ARGUMENT in arguments || VERIFY_ARGUMENT in arguments) return false
        val processRoot = arguments.firstOrNull { it.startsWith(JUGG_ROOT_ARGUMENT) }
            ?.substringAfter('=')
            ?.trim('"')
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: JuggGlobalPathManager.configuredRootDir
        return pathKey(processRoot) == pathKey(targetRoot)
    }

    private fun extractProcessArguments(info: ProcessHandle.Info): List<String> {
        val rawArguments = info.arguments()?.orElse(null)
        if (!rawArguments.isNullOrEmpty()) return rawArguments.toList()
        return tokenizeCommandLine(info.commandLine()?.orElse(null))
    }

    private fun tokenizeCommandLine(commandLine: String?): List<String> {
        if (commandLine.isNullOrBlank()) return emptyList()
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var hasToken = false
        for (ch in commandLine) {
            when {
                ch == '"' -> {
                    inQuotes = !inQuotes
                    hasToken = true
                }
                ch.isWhitespace() && !inQuotes -> {
                    if (hasToken) {
                        tokens += current.toString()
                        current.setLength(0)
                        hasToken = false
                    }
                }
                else -> {
                    current.append(ch)
                    hasToken = true
                }
            }
        }
        if (hasToken) tokens += current.toString()
        return tokens
    }

    private fun pathKey(file: File): String {
        val canonical = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        val osName = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        return if (osName.contains("mac") || osName.contains("win")) {
            canonical.lowercase(Locale.ROOT)
        } else {
            canonical
        }
    }

    internal fun isStandalonePort(port: Int): Boolean {
        val structured = callMcpTool(port, "version", emptyMap()) ?: return false
        if (structured.get("status")?.asString != "OK") return false
        val data = structured.getAsJsonObject("data") ?: return false
        return data.get("runtimeType")?.asString == "standalone"
    }

    internal fun isStandalonePortIdle(port: Int): Boolean {
        val projects = listProjects(port) ?: return false
        return projects.all { projectDir ->
            isProjectIdleViaMcp(port, projectDir) && !isProjectLockHeld(File(projectDir))
        }
    }

    private fun listProjects(port: Int): List<String>? {
        val structured = callMcpTool(port, "list-projects", emptyMap()) ?: return null
        if (structured.get("status")?.asString != "OK") return null
        val projects = structured.getAsJsonObject("data")?.getAsJsonArray("projects") ?: return null
        return projects.mapNotNull { element ->
            element.asJsonObject.get("projectDir")?.asString?.takeIf { it.isNotBlank() }
        }
    }

    private fun isProjectIdleViaMcp(port: Int, projectDir: String): Boolean {
        val structured = callMcpTool(
            port,
            "status",
            mapOf("projectDir" to projectDir, "refreshChanges" to false),
        ) ?: return false
        if (structured.get("status")?.asString != "OK") return false
        val isCompiling = structured.getAsJsonObject("data")?.get("isCompiling") ?: return false
        return !isCompiling.asBoolean
    }

    internal fun isProjectLockHeld(projectDir: File): Boolean {
        val lockFile = File(projectDir, "build/jugg/runtime.lock")
        if (!lockFile.isFile) return false
        return try {
            RandomAccessFile(lockFile, "rw").channel.use { channel ->
                val lock = channel.tryLock() ?: return true
                lock.release()
                false
            }
        } catch (_: OverlappingFileLockException) {
            true
        } catch (_: IOException) {
            true
        }
    }

    private fun callMcpTool(port: Int, toolName: String, arguments: Map<String, Any>): JsonObject? {
        return runCatching {
            val connection = (URL("http://127.0.0.1:$port/jugg-mcp").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = PROBE_CONNECT_TIMEOUT_MS
                readTimeout = PROBE_READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            try {
                val payload = GSON.toJson(
                    mapOf(
                        "jsonrpc" to "2.0",
                        "id" to 1,
                        "method" to "tools/call",
                        "params" to mapOf("name" to toolName, "arguments" to arguments),
                    )
                )
                connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JsonParser.parseString(body).asJsonObject
                    .getAsJsonObject("result")
                    ?.getAsJsonObject("structuredContent")
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }
}
