package com.sickworm.intellij.jugg.project.info

import com.sickworm.intellij.jugg.compiler.isMac
import com.sickworm.intellij.jugg.compiler.isWindows
import java.io.File

/**
 * Pure path relocation and optional credential sanitization for [JuggProjectInfo].
 * Shared by CI incremental builds and cross-worktree / snapshot cache relocation.
 */
object ProjectInfoRelocator {

    private val SENSITIVE_KEY_REGEX = Regex(
        "(?i)(password|passwd|secret|token|cookie|apikey|api_key|private_key|access_key|auth_key|credential)"
    )

    private const val DEFAULT_DEBUG_STORE_PASSWORD = "android"
    private const val DEFAULT_DEBUG_KEY_ALIAS = "androiddebugkey"
    private const val DEFAULT_DEBUG_KEY_PASSWORD = "android"

    data class RelocatedProjectInfo(
        val projectInfo: JuggProjectInfo,
        val signingCredentialsStripped: Boolean,
    )

    /** Returns true when [this] equals [parent] or lies strictly beneath [parent] without sibling-prefix collisions. */
    fun File.isSameOrChild(parent: File): Boolean {
        val childPath = normalizeSlashPath(this)
        val parentPath = normalizeSlashPath(parent)
        val ignoreCase = isWindows || isMac
        if (childPath.equals(parentPath, ignoreCase = ignoreCase)) {
            return true
        }
        val prefix = if (parentPath.endsWith("/")) parentPath else "$parentPath/"
        return childPath.startsWith(prefix, ignoreCase = ignoreCase)
    }

    /** Relocates [this] from [sourceBaseDir] to [targetBaseDir] when [isSameOrChild] matches. */
    fun File.relocateBaseDir(sourceBaseDir: File, targetBaseDir: File): File {
        val childPath = normalizeSlashPath(this)
        val sourcePath = normalizeSlashPath(sourceBaseDir)
        val ignoreCase = isWindows || isMac
        if (childPath.equals(sourcePath, ignoreCase = ignoreCase)) {
            return targetBaseDir
        }
        val prefix = if (sourcePath.endsWith("/")) sourcePath else "$sourcePath/"
        if (!childPath.startsWith(prefix, ignoreCase = ignoreCase)) {
            return this
        }
        val relative = childPath.substring(prefix.length)
        return if (relative.isEmpty()) targetBaseDir else File(targetBaseDir, relative)
    }

    /** Preserves CI's source/build relocation rules while relocating in-project local deps and KMP fragment roots. */
    fun relocateForCi(
        projectInfo: JuggProjectInfo,
        historyProjectDir: File,
        targetProjectDir: File,
        historyJuggRootDir: File,
        targetJuggRootDir: File,
    ): JuggProjectInfo {
        return relocate(
            projectInfo = projectInfo,
            sourceProjectDir = historyProjectDir,
            targetProjectDir = targetProjectDir,
            sourceJuggRootDir = historyJuggRootDir,
            targetJuggRootDir = targetJuggRootDir,
            relocateProjectDeps = true,
            sanitizeCredentials = false,
        ).projectInfo
    }

    /**
     * Relocates all modeled paths in [projectInfo] from source roots to target roots.
     *
     * When [relocateProjectDeps] is true, dependency and tool paths inside [sourceProjectDir]
     * (outside [sourceJuggRootDir]) are also relocated to [targetProjectDir].
     * When [sanitizeCredentials] is true, non-default signing passwords and sensitive option values are removed.
     */
    fun relocate(
        projectInfo: JuggProjectInfo,
        sourceProjectDir: File,
        targetProjectDir: File,
        sourceJuggRootDir: File,
        targetJuggRootDir: File,
        relocateProjectDeps: Boolean = true,
        sanitizeCredentials: Boolean = false,
        additionalSourceProjectDirs: List<File> = emptyList(),
        additionalSourceJuggRootDirs: List<File> = emptyList(),
        buildPathOverride: ((ModuleInfo) -> ModuleBuildPathInfo)? = null,
    ): RelocatedProjectInfo {
        val allSourceProjectDirs = (listOf(sourceProjectDir) + additionalSourceProjectDirs).distinctBy { normalizeSlashPath(it) }
        val allSourceJuggRootDirs = (listOf(sourceJuggRootDir) + additionalSourceJuggRootDirs).distinctBy { normalizeSlashPath(it) }

        fun File.convertSource(): File {
            for (srcRoot in allSourceProjectDirs) {
                if (isSameOrChild(srcRoot)) {
                    return relocateBaseDir(srcRoot, targetProjectDir)
                }
            }
            return this
        }

        fun File.convertBuild(): File {
            for (juggRoot in allSourceJuggRootDirs) {
                if (isSameOrChild(juggRoot)) {
                    return relocateBaseDir(juggRoot, targetJuggRootDir)
                }
            }
            if (relocateProjectDeps) {
                for (srcRoot in allSourceProjectDirs) {
                    if (isSameOrChild(srcRoot)) {
                        return relocateBaseDir(srcRoot, targetProjectDir)
                    }
                }
            }
            return this
        }

        fun List<File>.convertSource(): List<File> = map { it.convertSource() }
        fun List<File>.convertBuild(): List<File> = map { it.convertBuild() }
        fun List<LibraryDependency>.convertBuild(): List<LibraryDependency> = map { it.copy(file = it.file.convertBuild()) }

        var strippedSigning = false

        val relocatedModules = projectInfo.modules.mapValues { (_, baseModule) ->
            val relocatedBuildPath = buildPathOverride?.invoke(baseModule) ?: baseModule.buildPathInfo.copy(
                projectRootDir = baseModule.buildPathInfo.projectRootDir.convertBuild(),
                moduleRootDir = baseModule.buildPathInfo.moduleRootDir.convertBuild(),
            )
            val relocatedSigningConfigs = baseModule.signingConfigs?.map { config ->
                val relocatedKeystore = config.keystore?.convertSource()
                if (sanitizeCredentials && hasCustomSigningCredentials(config)) {
                    strippedSigning = true
                    config.copy(
                        keystore = relocatedKeystore,
                        storePassword = null,
                        keyPassword = null,
                        isSigningReady = false,
                    )
                } else {
                    config.copy(keystore = relocatedKeystore)
                }
            }
            val relocatedPlaceholders = if (sanitizeCredentials) {
                sanitizeMap(baseModule.manifestPlaceHolders)
            } else {
                baseModule.manifestPlaceHolders
            }
            val relocatedJavaAptOptions = if (sanitizeCredentials) {
                sanitizeMap(baseModule.javaAnnotationProcessorOptions)
            } else {
                baseModule.javaAnnotationProcessorOptions
            }
            val relocatedKaptArgs = if (sanitizeCredentials) {
                sanitizeMap(baseModule.kaptArguments)
            } else {
                baseModule.kaptArguments
            }

            baseModule.copy(
                moduleRootDir = baseModule.moduleRootDir.convertSource(),
                projectRootDir = baseModule.projectRootDir.convertSource(),
                sourceDirs = baseModule.sourceDirs.convertSource(),
                kotlinCommonSourceDirs = baseModule.kotlinCommonSourceDirs.convertSource(),
                kotlinFragmentSourceDirs = baseModule.kotlinFragmentSourceDirs.mapValues { (_, dirs) ->
                    dirs.convertSource()
                },
                resourceDirs = baseModule.resourceDirs.convertSource(),
                assetsDirs = baseModule.assetsDirs.convertSource(),
                manifestFile = baseModule.manifestFile?.convertSource(),
                manifestPlaceHolders = relocatedPlaceholders,
                buildPathInfo = relocatedBuildPath,
                signingConfigs = relocatedSigningConfigs,
                libraryDependencies = baseModule.libraryDependencies.convertBuild(),
                runtimeLibraryDependencies = baseModule.runtimeLibraryDependencies.convertBuild(),
                annotationProcessorDependencies = baseModule.annotationProcessorDependencies.convertBuild(),
                kaptDependencies = baseModule.kaptDependencies.convertBuild(),
                javaAnnotationProcessorOptions = relocatedJavaAptOptions,
                kaptArguments = relocatedKaptArgs,
                kotlinPlugins = baseModule.kotlinPlugins?.convertBuild(),
                kotlinExtensions = baseModule.kotlinExtensions?.convertBuild(),
                coreLibraryDesugaring = baseModule.coreLibraryDesugaring?.convertBuild(),
                kspInfo = baseModule.kspInfo?.let { ksp ->
                    ksp.copy(
                        processorDependencies = ksp.processorDependencies.convertBuild(),
                        runtimeDependencies = ksp.runtimeDependencies.convertBuild(),
                        arguments = if (sanitizeCredentials) sanitizeNonNullMap(ksp.arguments) else ksp.arguments,
                    )
                },
                composeResourceInfo = baseModule.composeResourceInfo?.let { composeInfo ->
                    composeInfo.copy(
                        generatorClasspath = composeInfo.generatorClasspath.convertBuild(),
                        resourceDirectories = composeInfo.resourceDirectories.map { dir ->
                            dir.copy(directory = dir.directory.convertSource())
                        },
                    )
                },
                externalBuildInfos = baseModule.externalBuildInfos.map { buildInfo ->
                    buildInfo.copy(
                        inputDirs = buildInfo.inputDirs.map { inputDir ->
                            inputDir.copy(directory = inputDir.directory.convertSource())
                        },
                        assetsOutputDir = buildInfo.assetsOutputDir?.convertSource(),
                        nativeOutput = buildInfo.nativeOutput?.convertSource(),
                        configFiles = buildInfo.configFiles.convertSource(),
                        excludedDirs = buildInfo.excludedDirs.convertSource(),
                        prerequisites = buildInfo.prerequisites.map { prerequisite ->
                            prerequisite.copy(
                                generatedSourceDirs = prerequisite.generatedSourceDirs.map { dir ->
                                    dir.copy(directory = dir.directory.convertSource())
                                },
                            )
                        },
                    )
                },
            )
        }

        val relocatedR8 = projectInfo.agpR8Classpath?.convertBuild()
        return RelocatedProjectInfo(
            projectInfo = projectInfo.copy(
                modules = relocatedModules,
                agpR8Classpath = relocatedR8,
            ),
            signingCredentialsStripped = strippedSigning,
        )
    }

    private fun hasCustomSigningCredentials(config: SigningConfig): Boolean {
        val hasPassword = !config.storePassword.isNullOrEmpty() || !config.keyPassword.isNullOrEmpty()
        if (!hasPassword) {
            return false
        }
        val isStandardDebug = config.configName == "debug" &&
            config.keyAlias == DEFAULT_DEBUG_KEY_ALIAS &&
            config.storePassword == DEFAULT_DEBUG_STORE_PASSWORD &&
            (config.keyPassword == null || config.keyPassword == DEFAULT_DEBUG_KEY_PASSWORD)
        return !isStandardDebug
    }

    private fun sanitizeMap(values: Map<String, String>?): Map<String, String>? {
        if (values == null) return null
        return sanitizeNonNullMap(values)
    }

    private fun sanitizeNonNullMap(values: Map<String, String>): Map<String, String> {
        if (values.isEmpty()) return values
        val sanitized = linkedMapOf<String, String>()
        values.forEach { (key, value) ->
            if (!SENSITIVE_KEY_REGEX.containsMatchIn(key)) {
                sanitized[key] = value
            }
        }
        return sanitized
    }

    internal fun normalizeSlashPath(file: File): String {
        val normalized = file.absoluteFile.normalize().path.replace('\\', '/')
        return if (normalized.length > 1 && normalized.endsWith("/") && !(normalized.length == 3 && normalized[1] == ':')) {
            normalized.trimEnd('/')
        } else {
            normalized
        }
    }
}
