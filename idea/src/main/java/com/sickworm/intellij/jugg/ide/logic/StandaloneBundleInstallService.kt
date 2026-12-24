package com.sickworm.intellij.jugg.ide.logic

import com.google.gson.Gson
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.cl.PluginAwareClassLoader
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.loader.JuggHotUpdateBootstrap
import com.sickworm.intellij.jugg.project.runtime.StandaloneHotUpdateManifest
import java.io.File
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.ServiceLoader
import java.util.UUID
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.tools.JavaCompiler
import javax.tools.ToolProvider

/** Installs the embedded standalone Bundle without adding its JARs to the IDEA classpath. */
object StandaloneBundleInstallService {
    private const val BUNDLE_MANIFEST = "standalone_bundle_manifest.json"
    private const val FALLBACK_BUNDLE_FILE_KEY = "standalone/bundle"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000

    fun install() {
        val embeddedBundle = resolveBundle()
        install(embeddedBundle.bundle, embeddedBundle.pluginLibDir)
    }

    /** Refreshes an installed standalone runtime when the embedded bundle is newer or declared tooling is missing. */
    @Synchronized
    fun installIfNeeded(): Boolean {
        val juggRootDir = JuggGlobalPathManager.rootDir
        val isCliInstalled = juggRootDir.resolve("bin").isDirectory
        if (!isCliInstalled) return false
        val embeddedBundle = resolveBundle()
        val bundledManifest = readBundleManifest(embeddedBundle.bundle)
        val activeManifest = readManifest(juggRootDir.resolve("hot_update/standalone_load_manifest.json"))
        if (!shouldInstallRuntime(isCliInstalled, activeManifest, bundledManifest, juggRootDir)) {
            return false
        }
        install(embeddedBundle.bundle, embeddedBundle.pluginLibDir)
        return true
    }

    internal fun shouldInstallRuntime(
        isCliInstalled: Boolean,
        activeManifest: StandaloneHotUpdateManifest?,
        bundledManifest: StandaloneHotUpdateManifest,
        juggRootDir: File,
    ): Boolean {
        if (!isCliInstalled) return false
        if (activeManifest == null) return true
        if (!hasInstalledTooling(juggRootDir, activeManifest.toolingReleaseBuildId)) return true
        if (activeManifest.toolingReleaseBuildId == bundledManifest.releaseBuildId) return false
        return activeManifest.isOlderThan(bundledManifest.targetVersion, bundledManifest.releaseBuildId)
    }

    private fun hasInstalledTooling(juggRootDir: File, toolingReleaseBuildId: String): Boolean {
        if (toolingReleaseBuildId.isBlank() || toolingReleaseBuildId == "." || toolingReleaseBuildId.contains('/') ||
            toolingReleaseBuildId.contains('\\') || toolingReleaseBuildId.contains("..") ||
            toolingReleaseBuildId.any(Char::isISOControl)
        ) {
            return false
        }
        val bootstrapDir = juggRootDir.resolve("standalone/bootstrap/$toolingReleaseBuildId")
        val hasBootstrap = bootstrapDir.isDirectory && bootstrapDir.listFiles().orEmpty().any(File::isFile)
        val launcherName = if (System.getProperty("os.name").lowercase().contains("win")) {
            "jugg-standalone.bat"
        } else {
            "jugg-standalone"
        }
        return hasBootstrap && juggRootDir.resolve("standalone/bin/$launcherName").isFile
    }

    private fun resolveBundle(): EmbeddedBundleLocation {
        val plugin = (JuggHotUpdateBootstrap::class.java.classLoader as? PluginAwareClassLoader)
            ?.pluginDescriptor as? IdeaPluginDescriptor
            ?: error("Jugg plugin is not installed")
        return resolveBundle(
            pluginPath = plugin.pluginPath.toFile(),
            pluginVersion = plugin.version,
            serverUrl = JuggSettings.serverUrl,
            cacheDir = JuggGlobalPathManager.rootDir.resolve("hot_update/standalone_fallback"),
        )
    }

    /**
     * Resolves the embedded standalone Bundle from [pluginPath], falling back to a cached or freshly
     * downloaded bundle from [serverUrl] when the plugin was upgraded from 3.x via hot update.
     */
    internal fun resolveBundle(
        pluginPath: File,
        pluginVersion: String?,
        serverUrl: String?,
        cacheDir: File,
        bundleDownloader: (url: String, targetFile: File) -> String? = ::downloadBundleFromServer,
    ): EmbeddedBundleLocation {
        val pluginLibDir = File(pluginPath, "lib")
        val standaloneDir = File(pluginPath, "standalone")
        val embeddedBundle = standaloneDir.listFiles().orEmpty().singleOrNull {
            it.isFile && it.name.startsWith("jugg-standalone-") && it.extension == "zip"
        }
        if (embeddedBundle != null) {
            return EmbeddedBundleLocation(embeddedBundle, pluginLibDir)
        }

        val normalizedVersion = pluginVersion?.trim()?.takeIf(::isValidVersionSegment)
            ?: error("Jugg standalone Bundle is missing")
        val cachedBundle = File(cacheDir, "jugg-standalone-$normalizedVersion.zip")
        if (cachedBundle.isFile) {
            if (isValidFallbackBundle(cachedBundle, normalizedVersion)) {
                return EmbeddedBundleLocation(cachedBundle, pluginLibDir)
            }
            cachedBundle.delete()
        }

        val baseUrl = serverUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
            ?: error("Jugg standalone Bundle is missing (no Jugg server configured for fallback download)")
        val downloadUrl = "$baseUrl/download_hot_update?version=${URLEncoder.encode(normalizedVersion, "UTF-8")}" +
            "&fileKey=$FALLBACK_BUNDLE_FILE_KEY"

        cacheDir.mkdirs()
        val tempFile = File(cacheDir, "${cachedBundle.name}.${UUID.randomUUID()}.tmp")
        try {
            val expectedMd5 = bundleDownloader(downloadUrl, tempFile)?.trim()?.takeIf { it.isNotEmpty() }
            check(tempFile.isFile && tempFile.length() > 0L) {
                "Jugg standalone Bundle is missing (downloaded fallback bundle is empty)"
            }
            if (expectedMd5 != null) {
                val actualMd5 = tempFile.md5Hex()
                check(actualMd5.equals(expectedMd5, ignoreCase = true)) {
                    "Jugg standalone Bundle fallback MD5 check failed: expect=$expectedMd5, actual=$actualMd5"
                }
            }
            val manifest = readBundleManifest(tempFile)
            check(manifest.targetVersion.isBlank() || manifest.targetVersion == normalizedVersion) {
                "Jugg standalone Bundle fallback version mismatch: expect=$normalizedVersion, actual=${manifest.targetVersion}"
            }
            moveAtomically(tempFile, cachedBundle)
            cacheDir.listFiles().orEmpty()
                .filter { it.isFile && it.name.startsWith("jugg-standalone-") && it.extension == "zip" && it.name != cachedBundle.name }
                .forEach(File::delete)
            return EmbeddedBundleLocation(cachedBundle, pluginLibDir)
        } finally {
            tempFile.delete()
        }
    }

    private fun isValidVersionSegment(version: String): Boolean {
        return version.isNotBlank() &&
            version != "." &&
            !version.contains('/') &&
            !version.contains('\\') &&
            !version.contains("..") &&
            version.none(Char::isISOControl)
    }

    private fun isValidFallbackBundle(bundle: File, expectedVersion: String): Boolean {
        val manifest = runCatching { readBundleManifest(bundle) }.getOrNull() ?: return false
        return manifest.targetVersion.isBlank() || manifest.targetVersion == expectedVersion
    }

    private fun downloadBundleFromServer(url: String, targetFile: File): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
        }
        try {
            val responseCode = connection.responseCode
            check(responseCode in 200..299) {
                "Jugg standalone Bundle is missing (fallback download failed with HTTP $responseCode)"
            }
            targetFile.parentFile?.mkdirs()
            connection.inputStream.use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            return connection.getHeaderField("X-Jugg-MD5")
        } finally {
            connection.disconnect()
        }
    }

    private fun moveAtomically(source: File, target: File) {
        target.parentFile?.mkdirs()
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun File.md5Hex(): String {
        val digest = MessageDigest.getInstance("MD5")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readBundleManifest(bundle: File): StandaloneHotUpdateManifest {
        return ZipFile(bundle).use { zip ->
            val entry = zip.getEntry(BUNDLE_MANIFEST) ?: error("Jugg standalone Bundle manifest is missing")
            zip.getInputStream(entry).reader().use {
                Gson().fromJson(it, StandaloneHotUpdateManifest::class.java)
            }
        }.also { check(it.releaseBuildId.isNotBlank()) { "Jugg standalone Bundle build ID is missing" } }
    }

    private fun readManifest(file: File): StandaloneHotUpdateManifest? {
        if (!file.isFile) return null
        return runCatching { Gson().fromJson(file.readText(), StandaloneHotUpdateManifest::class.java) }.getOrNull()
    }

    internal fun install(bundle: File, pluginLibDir: File) {
        val stageDir = Files.createTempDirectory("jugg-standalone-install").toFile()
        try {
            extract(bundle, stageDir)
            StandaloneEmbeddedBundle.restoreSharedJars(stageDir, pluginLibDir)
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            val command = if (isWindows) {
                listOf("cmd", "/c", stageDir.resolve("install.cmd").absolutePath, "--managed-by=idea")
            } else {
                listOf("sh", stageDir.resolve("install.sh").absolutePath, "--managed-by=idea")
            }
            val process = ProcessBuilder(command).apply {
                // Propagate the IDE's bundled JDK only when it is a complete JDK 11+ so GUI-launched Android Studio
                // works without JAVA_HOME while a JRE-only JBR does not override a valid inherited environment JDK.
                resolveIdeJavaHome(isWindows)?.let { environment()["JAVA_HOME"] = it }
                environment()["JAVA_TOOL_OPTIONS"] = listOfNotNull(environment()["JAVA_TOOL_OPTIONS"],
                    "-Djugg.root.dir=\"${JuggGlobalPathManager.rootDir.absolutePath}\"").joinToString(" ")
            }.redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            check(exitCode == 0) { installerFailureMessage(exitCode, output) }
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private fun resolveIdeJavaHome(isWindows: Boolean): String? {
        if (Runtime.version().feature() < 11 || !hasSystemJavaCompiler()) {
            return null
        }
        val javaHome = System.getProperty("java.home")?.takeIf { it.isNotBlank() } ?: return null
        val javaExecutable = File(javaHome, if (isWindows) "bin/java.exe" else "bin/java")
        val javacExecutable = File(javaHome, if (isWindows) "bin/javac.exe" else "bin/javac")
        if (!isExecutable(javaExecutable, isWindows) || !isExecutable(javacExecutable, isWindows)) {
            return null
        }
        return javaHome
    }

    private fun hasSystemJavaCompiler(): Boolean {
        if (ToolProvider.getSystemJavaCompiler() != null) {
            return true
        }
        // Android Studio sets java.system.class.loader=PathClassLoader (parented to PlatformClassLoader),
        // so ToolProvider.getSystemJavaCompiler() misses AppClassLoader's jdk.compiler even on a complete JBRSDK.
        return ServiceLoader.load(ModuleLayer.boot(), JavaCompiler::class.java)
            .stream()
            .anyMatch { it.type().module.name == "jdk.compiler" }
    }

    private fun isExecutable(file: File, isWindows: Boolean): Boolean {
        return file.isFile && (isWindows || file.canExecute())
    }

    private fun extract(bundle: File, targetDir: File) {
        val rootPath = targetDir.canonicalFile.toPath()
        ZipInputStream(bundle.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = targetDir.resolve(entry.name).canonicalFile
                check(target.toPath().startsWith(rootPath)) { "Invalid standalone Bundle entry: ${entry.name}" }
                if (entry.isDirectory) target.mkdirs() else {
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use(zip::copyTo)
                }
                zip.closeEntry()
            }
        }
    }

    internal fun installerFailureMessage(exitCode: Int, output: String): String {
        val details = output.trim()
        return if (details.isEmpty()) {
            "Standalone Bundle installer exited with $exitCode"
        } else {
            "Standalone Bundle installer exited with $exitCode:\n$details"
        }
    }

    internal data class EmbeddedBundleLocation(val bundle: File, val pluginLibDir: File)
}
