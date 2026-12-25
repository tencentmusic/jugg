package com.sickworm.intellij.jugg.ai.mcp.probe

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileStatusHolder
import com.sickworm.intellij.jugg.compiler.CompileTask
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.getDexMinApi
import com.sickworm.intellij.jugg.compiler.source.DexFileMaker
import com.sickworm.intellij.jugg.compiler.source.JavaCompilerInvoker
import com.sickworm.intellij.jugg.compiler.source.kotlin.KotlinCompilerInvoker
import com.sickworm.intellij.jugg.jvmti_agent.BuildConfig
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ModulePathMergePolicy
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Compiles one ephemeral Kotlin/Java probe snippet into a single in-memory DEX byte array
 * without mutating module baselines, `.kotlin_module` indices, or incremental deploy history.
 */
class RuntimeProbeCompiler(
    loggerArg: Logger,
) {
    private val logger = loggerArg.getInstance("RuntimeProbeCompiler")
    private val kotlinCompiler = KotlinCompilerInvoker()
    private val javaCompiler = JavaCompilerInvoker()
    private val dexFileMaker = DexFileMaker(logger)

    enum class Language(val wireValue: String) {
        KOTLIN("kotlin"),
        JAVA("java"),
        ;

        companion object {
            fun parse(raw: String?): Language? {
                if (raw.isNullOrBlank()) return KOTLIN
                return values().firstOrNull { it.wireValue.equals(raw.trim(), ignoreCase = true) }
            }
        }
    }

    data class CompileProbeResult(
        val ok: Boolean,
        val className: String? = null,
        val dexBytes: ByteArray? = null,
        val compileMs: Long = 0L,
        val errorMessage: String? = null,
        val diagnostics: List<String> = emptyList(),
    )

    internal data class WrappedSource(
        val className: String,
        val simpleClassName: String,
        val sourceText: String,
        val headerLines: Int,
    )

    internal data class MergedProbeClasspath(
        val anchorModule: ModuleInfo,
        val classpath: List<String>,
        val friendPaths: List<String>,
    )

    fun compile(
        context: ICompileContext,
        code: String,
        language: Language = Language.KOTLIN,
        imports: List<String> = emptyList(),
    ): CompileProbeResult {
        val startNanos = System.nanoTime()
        val anchorModule = context.applicationModule
            ?: return CompileProbeResult(
                ok = false,
                compileMs = elapsedMs(startNanos),
                errorMessage = "Project compile context has no application module. " +
                    "Run a full build (`gradle-build`) or incremental sync before using `exec`.",
            )

        if (!context.androidJar.exists()) {
            return CompileProbeResult(
                ok = false,
                compileMs = elapsedMs(startNanos),
                errorMessage = "Android SDK jar not found: ${context.androidJar.absolutePath}",
            )
        }

        val probeId = UUID.randomUUID().toString().replace("-", "").take(12)
        val workDir = File(context.tempCompileDir, "probe/$probeId")
        val srcDir = File(workDir, "src")
        val classesDir = File(workDir, "classes")
        val dexDir = File(workDir, "dex")

        try {
            srcDir.mkdirs()
            classesDir.mkdirs()
            dexDir.mkdirs()

            val probeApiJar = ensureProbeApiJar(context.tempCompileDir)
                ?: return CompileProbeResult(
                    ok = false,
                    compileMs = elapsedMs(startNanos),
                    errorMessage = "Failed to extract Jugg probe API jar from runtime bundle.",
                )

            val wrapped = wrapSnippet(probeId, code, language, imports)
            val extension = if (language == Language.KOTLIN) "kt" else "java"
            val sourceFile = File(srcDir, "${wrapped.simpleClassName}.$extension")
            sourceFile.writeText(wrapped.sourceText, Charsets.UTF_8)

            val compileFile = CompileFile(
                type = if (language == Language.KOTLIN) CompileFile.Type.Kotlin else CompileFile.Type.Java,
                file = sourceFile,
                baseDir = srcDir,
                module = anchorModule,
            )
            val task = CompileTask(
                files = listOf(compileFile),
                outputDir = classesDir,
                compileStatusHolder = CompileStatusHolder.DEFAULT,
            )
            val merged = buildMergedClasspath(context, anchorModule, task, probeApiJar)

            val compileResult = when (language) {
                Language.KOTLIN -> compileKotlin(context, merged, task, classesDir)
                Language.JAVA -> compileJava(context, merged, task)
            }

            if (!compileResult.isAllSuccess) {
                val diagnostics = extractMappedDiagnostics(compileResult.details, wrapped.headerLines, sourceFile.name)
                val summary = diagnostics.firstOrNull() ?: "Probe compilation failed with unknown error."
                return CompileProbeResult(
                    ok = false,
                    compileMs = elapsedMs(startNanos),
                    errorMessage = summary,
                    diagnostics = diagnostics,
                )
            }

            val classFiles = classesDir.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .toList()
            if (classFiles.isEmpty()) {
                return CompileProbeResult(
                    ok = false,
                    compileMs = elapsedMs(startNanos),
                    errorMessage = "Probe compilation produced no .class files.",
                )
            }

            val minApi = maxOf(MIN_IN_MEMORY_DEX_API, context.getDexMinApi(anchorModule))
            val d8Classpath = filterD8Classpath(merged.classpath, context.androidJar)
            dexFileMaker.dex(
                outputDir = dexDir,
                classFilesOrDir = classFiles,
                classpath = d8Classpath,
                androidJar = context.androidJar,
                minApi = minApi,
                isFilePerClass = false,
                agpR8Classpath = context.agpR8Classpath,
            )
            val dexFile = File(dexDir, "classes.dex")
            if (!dexFile.exists() || dexFile.length() == 0L) {
                return CompileProbeResult(
                    ok = false,
                    compileMs = elapsedMs(startNanos),
                    errorMessage = "D8 did not produce classes.dex for probe.",
                )
            }

            val dexBytes = dexFile.readBytes()
            logger.debug("Compiled probe ${wrapped.className} (${language.wireValue}, " +
                    "${dexBytes.size} bytes) in ${elapsedMs(startNanos)}ms")
            return CompileProbeResult(
                ok = true,
                className = wrapped.className,
                dexBytes = dexBytes,
                compileMs = elapsedMs(startNanos),
            )
        } catch (e: Exception) {
            logger.warn("Probe compilation failed: ${e.message}", e)
            return CompileProbeResult(
                ok = false,
                compileMs = elapsedMs(startNanos),
                errorMessage = "Probe compilation failed: ${e.message ?: e.javaClass.simpleName}",
            )
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    private fun compileKotlin(
        context: ICompileContext,
        merged: MergedProbeClasspath,
        task: CompileTask,
        classesDir: File,
    ) = kotlinCompiler.compile(
        context = context,
        module = merged.anchorModule,
        task = task,
        logger = logger,
        options = KotlinCompilerInvoker.Options(
            isEnableKapt = false,
            isEnableKsp = false,
            isNeedCompileCompose = false,
            isNeedKotlinAndroidExtensions = false,
            javaSourceDirs = emptyList(),
            kotlinPlugins = merged.anchorModule.kotlinPlugins.orEmpty(),
            kotlinExtensions = merged.anchorModule.kotlinExtensions.orEmpty(),
            kotlinPluginOptions = merged.anchorModule.kotlinPluginOptions.orEmpty(),
            isolatedOutputDir = classesDir,
            overrideDependencies = merged.classpath,
            extraFriendPaths = merged.friendPaths,
        ),
    )

    private fun compileJava(
        context: ICompileContext,
        merged: MergedProbeClasspath,
        task: CompileTask,
    ) = javaCompiler.compile(
        context = context,
        module = merged.anchorModule,
        task = task,
        logger = logger,
        options = JavaCompilerInvoker.Options(
            isEnableApt = false,
            dependencies = merged.classpath,
            copyOutputsToModule = false,
        ),
    )

    internal fun buildMergedClasspath(
        context: ICompileContext,
        anchorModule: ModuleInfo,
        task: CompileTask,
        probeApiJar: File,
    ): MergedProbeClasspath {
        val seenPaths = LinkedHashSet<String>()
        val classpath = mutableListOf<String>()

        fun addPath(path: String) {
            val normalized = normalizePath(path)
            if (seenPaths.add(normalized)) {
                classpath.add(path)
            }
        }

        val testRJarPaths = collectTestModuleRJarPaths(context, anchorModule)

        // Application module dependencies come first, keeping framework jars and single-source R.jar precedence.
        context.getModuleDependencies(anchorModule, task)
            .filterNot { normalizePath(it) in testRJarPaths }
            .forEach(::addPath)

        // Merge remaining non-test modules (dynamic-feature first, then library/business modules) without adding extra R.jar.
        val nonTestModules = collectNonTestBusinessModules(context, anchorModule)
        nonTestModules.forEach { module ->
            module.buildPathInfo.allClassPath
                .filter { it.exists() && !isRJarFile(it) }
                .forEach { addPath(it.absolutePath) }
            module.libraryDependencies
                .filter { it.isValid && !it.isRes && !it.isAndroidManifest && !it.isKlib && !isRJarFile(it.file) }
                .forEach { addPath(it.file.absolutePath) }
        }

        addPath(probeApiJar.absolutePath)

        // Include all existing Kotlin output directories of participating non-test modules so cross-module internal declarations compile.
        val friendPaths = LinkedHashSet<String>()
        (listOf(anchorModule) + nonTestModules).forEach { module ->
            module.buildPathInfo.kotlinFriendClassPaths.forEach { kotlinClasses ->
                friendPaths.add(kotlinClasses.absolutePath)
            }
        }

        return MergedProbeClasspath(
            anchorModule = anchorModule,
            classpath = classpath,
            friendPaths = friendPaths.toList(),
        )
    }

    private fun collectTestModuleRJarPaths(
        context: ICompileContext,
        anchorModule: ModuleInfo,
    ): Set<String> {
        val mainRPaths = HashSet<String>().apply {
            (listOf(anchorModule) + collectNonTestBusinessModules(context, anchorModule)).forEach { mainModule ->
                val buildInfo = mainModule.buildPathInfo
                add(normalizePath(buildInfo.rFilePath.absolutePath))
                buildInfo.rFilePathCandidates.forEach { add(normalizePath(it.absolutePath)) }
                buildInfo.moduleCompileRFileCandidates.forEach { add(normalizePath(it.absolutePath)) }
            }
        }
        val excluded = HashSet<String>()
        context.modules.values
            .filter { ModulePathMergePolicy.classify(it) != ModulePathMergePolicy.ModuleSourceKind.Main }
            .forEach { testModule ->
                val buildInfo = testModule.buildPathInfo
                excluded.add(normalizePath(buildInfo.rFilePath.absolutePath))
                buildInfo.rFilePathCandidates.forEach { excluded.add(normalizePath(it.absolutePath)) }
                buildInfo.moduleCompileRFileCandidates.forEach { excluded.add(normalizePath(it.absolutePath)) }
            }
        excluded.removeAll(mainRPaths)
        return excluded
    }

    private fun collectNonTestBusinessModules(
        context: ICompileContext,
        anchorModule: ModuleInfo,
    ): List<ModuleInfo> {
        val excludedNames = setOf(anchorModule.name, context.tempModule.name)
        val dynamicFeatures = context.dynamicFeatureModules.filter {
            ModulePathMergePolicy.classify(it) == ModulePathMergePolicy.ModuleSourceKind.Main && it.name !in excludedNames
        }
        val dynamicNames = dynamicFeatures.mapTo(HashSet()) { it.name }
        val others = context.modules.values.filter {
            ModulePathMergePolicy.classify(it) == ModulePathMergePolicy.ModuleSourceKind.Main &&
                it.name !in excludedNames &&
                it.name !in dynamicNames
        }
        return dynamicFeatures + others
    }

    internal fun wrapSnippet(
        probeId: String,
        code: String,
        language: Language,
        imports: List<String>,
    ): WrappedSource {
        val simpleClassName = "JuggProbe_$probeId"
        val fullClassName = "$PROBE_PACKAGE.$simpleClassName"
        val cleanedImports = imports.mapNotNull(::sanitizeImport)

        val header = buildString {
            append("package ").append(PROBE_PACKAGE)
            if (language == Language.JAVA) append(';')
            append('\n')
            append('\n')
            val semi = if (language == Language.JAVA) ";" else ""
            append("import com.sickworm.intellij.jugg.viewhierarchy.probe.JuggProbeEntry").append(semi).append('\n')
            append("import com.sickworm.intellij.jugg.viewhierarchy.probe.ProbeContext").append(semi).append('\n')
            cleanedImports.forEach { imp ->
                append("import ").append(imp).append(semi).append('\n')
            }
            append('\n')
            if (language == Language.KOTLIN) {
                append("class ").append(simpleClassName).append(" : JuggProbeEntry {\n")
                append("    override fun run(ctx: ProbeContext): Any? {\n")
                append("        return kotlin.run {\n")
            } else {
                append("public final class ").append(simpleClassName).append(" implements JuggProbeEntry {\n")
                append("    @Override\n")
                append("    public Object run(ProbeContext ctx) throws Throwable {\n")
            }
        }
        val footer = if (language == Language.KOTLIN) {
            "\n        }\n    }\n}\n"
        } else {
            "\n    }\n}\n"
        }
        val headerLines = header.count { it == '\n' }
        return WrappedSource(
            className = fullClassName,
            simpleClassName = simpleClassName,
            sourceText = header + code + footer,
            headerLines = headerLines,
        )
    }

    internal fun extractMappedDiagnostics(
        details: List<com.sickworm.intellij.jugg.compiler.Result<CompileFile, com.sickworm.intellij.jugg.compiler.CompileError>>,
        headerLines: Int,
        sourceFileName: String,
    ): List<String> {
        val out = mutableListOf<String>()
        details.filter { it.isFailed }.forEach { failed ->
            failed.getFailure().errors.forEach { (rawLine, rawMessage) ->
                val remappedLine = if (rawLine > headerLines) rawLine - headerLines else rawLine
                val cleanedMsg = remapInlineLineReferences(rawMessage, sourceFileName, headerLines)
                if (remappedLine > 0 && !cleanedMsg.contains("line $remappedLine")) {
                    out.add("line $remappedLine: $cleanedMsg")
                } else {
                    out.add(cleanedMsg)
                }
            }
        }
        return out.distinct()
    }

    private fun remapInlineLineReferences(message: String, sourceFileName: String, headerLines: Int): String {
        val regex = Regex("""${Regex.escape(sourceFileName)}:(\d+)(:\d+)?""")
        return regex.replace(message) { match ->
            val rawLine = match.groupValues[1].toLongOrNull() ?: return@replace match.value
            val mapped = (rawLine - headerLines).coerceAtLeast(1L)
            val col = match.groupValues[2]
            "snippet:$mapped$col"
        }
    }

    private fun sanitizeImport(raw: String): String? {
        val trimmed = raw.trim()
            .removePrefix("import ")
            .trim()
            .removeSuffix(";")
            .trim()
        if (trimmed.isEmpty()) return null
        require(IMPORT_PATTERN.matches(trimmed)) { "Invalid import declaration: $raw" }
        return trimmed
    }

    private fun ensureProbeApiJar(tempCompileDir: File): File? {
        val cacheDir = File(tempCompileDir, "probe_api_cache").apply { mkdirs() }
        val apiJar = File(cacheDir, "jugg-probe-api-${BuildConfig.AGENT_VERSION}.jar")
        if (apiJar.isFile && apiJar.length() > 0L) {
            return apiJar
        }
        val resourceStream = RuntimeProbeCompiler::class.java.getResourceAsStream(BuildConfig.RUNTIME_JAR_PATH)
            ?: return null
        val tempJar = File(cacheDir, "jugg-probe-api-${BuildConfig.AGENT_VERSION}.${UUID.randomUUID()}.tmp")
        return try {
            var count = 0
            ZipInputStream(resourceStream).use { zis ->
                ZipOutputStream(FileOutputStream(tempJar)).use { zos ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (!entry.isDirectory && isProbeApiEntry(entry.name)) {
                            zos.putNextEntry(ZipEntry(entry.name))
                            zis.copyTo(zos)
                            zos.closeEntry()
                            count++
                        }
                        zis.closeEntry()
                    }
                }
            }
            if (count == 0) {
                tempJar.delete()
                logger.warn("No probe API classes found inside ${BuildConfig.RUNTIME_JAR_PATH}")
                return null
            }
            if (!tempJar.renameTo(apiJar)) {
                tempJar.copyTo(apiJar, overwrite = true)
                tempJar.delete()
            }
            apiJar
        } catch (e: Exception) {
            tempJar.delete()
            logger.warn("Failed to build probe API jar cache", e)
            null
        }
    }

    private fun isProbeApiEntry(entryName: String): Boolean {
        return entryName.startsWith("com/sickworm/intellij/jugg/viewhierarchy/probe/")
            || entryName == "com/sickworm/intellij/jugg/viewhierarchy/DragonflyHierarchySource.class"
    }

    internal fun filterD8Classpath(classpath: List<String>, androidJar: File): List<String> {
        val normalizedAndroidJar = normalizePath(androidJar.absolutePath)
        return classpath.filter { entry ->
            val file = File(entry)
            if (!file.exists()) {
                return@filter false
            }
            if (normalizePath(entry) == normalizedAndroidJar) {
                return@filter false
            }
            file.isDirectory || file.extension.equals("jar", ignoreCase = true) ||
                file.extension.equals("zip", ignoreCase = true)
        }
    }

    private fun isRJarFile(file: File): Boolean {
        val name = file.name
        return name.equals("R.jar", ignoreCase = true)
            || file.path.contains("compile_r_class_jar")
            || file.path.contains("compile_and_runtime_not_namespaced_r_class_jar")
    }

    private fun normalizePath(path: String): String {
        return runCatching { File(path).canonicalPath }.getOrDefault(File(path).absolutePath)
    }

    private fun elapsedMs(startNanos: Long): Long = maxOf(0L, (System.nanoTime() - startNanos) / 1_000_000L)

    companion object {
        const val PROBE_PACKAGE = "com.sickworm.intellij.jugg.probe.generated"
        private const val MIN_IN_MEMORY_DEX_API = 26
        private val IMPORT_PATTERN = Regex("""^[A-Za-z_][A-Za-z0-9_.*]*$""")
    }
}
