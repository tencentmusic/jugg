package com.sickworm.intellij.jugg.project.runtime

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Declaration of path usage for Jugg.
 */
class JuggPathManager(
    val projectDir: File,
    val juggRootDir: File = File("$projectDir/build/jugg"),
    globalJuggRootDir: File = JuggGlobalPathManager.rootDir,
) {
    val stableGradleDir: File = File(projectDir, ".gradle/jugg")
    val constRefDir: File = File(globalJuggRootDir, "const_ref")
    val constRefSharedDbFile: File = File(constRefDir, "const_ref_shared.db")
    val repoFingerprintDbFile: File = File(constRefDir, "repo_fingerprint.db")
    val libraryTestBuildRecordDir: File = File(globalJuggRootDir, "library_test_build_records")
    val cacheSnapshotsDir: File = File(globalJuggRootDir, "cache-snapshots")

    val compileRootDir = File(juggRootDir, "build")
    val stagingDir = File(compileRootDir, "staging")
    val databaseDir = File(juggRootDir, "database")
    val cacheImportTempDir = File(juggRootDir, ".cache_import_tmp")
    val cacheImportTransactionFile = File(juggRootDir, ".cache_import_tx.json")
    val logDir = File(globalJuggRootDir, "log/${projectDir.name}_${projectPathHash(projectDir)}")
    val investigationDir = File(globalJuggRootDir, "investigations/${projectDir.name}_${projectPathHash(projectDir)}")
    val legacyLogDir = File(juggRootDir, "log")
    val standaloneCliLogDir = File(logDir, "standlone_cli")
    val mcpFetchDir = File(juggRootDir, "mcp_fetch")
    val settingsAppliedFile = File(juggRootDir, "settings_applied.json")
    val runtimeLockFile = File(juggRootDir, "runtime.lock")
    val runtimeLockOwnerFile = File(juggRootDir, "runtime.lock.owner.json")
    val runtimeOwnerFile = File(juggRootDir, "runtime.owner.json")

    val deploymentCacheDbFile = File(databaseDir, "deploy_cache.db")
    val deploymentCacheTempFile = File(databaseDir, "deploy_cache.db.tmp")

    val tmpDir = File(juggRootDir, "tmp")
    val extractedClassesDir = File(tmpDir, "extracted_classes")
    val diagnosticsDir = File(tmpDir, "diagnostics")
    val remoteDiffDir = File(tmpDir, "diff")
    val remoteDiffLibraryDir = File(remoteDiffDir, "libraries")
    /** result file to show, because it's diff with last build */
    val remoteDiffResultFile = File(remoteDiffDir, "diff_result.json")
    /** result file to compile, because it's diff with last full build */
    val remoteDiffResultWithFullFile = File(remoteDiffDir, "full_diff_result.json")
    val tmpGradleProjectInfo = File(tmpDir, "project_infos")

    val configDir = File(juggRootDir, "config")
    val runConfigurationsDir = File(configDir, "run_configurations")
    val currentRunConfigurationFile = File(configDir, "current_run_configuration.json")

    val projectInfosDir = File(databaseDir, "project_infos.db")
    val ideProjectInfoFile = File(projectInfosDir, "project_infos.json")
    val gradleProjectInfoFile = File(projectInfosDir, "gradle_project_infos.json")
    val gradleIncludeBuildsFile = File(projectInfosDir, "gradle_include_builds.txt")
    val markProjectInfoNeedUpdateFlagFile = File(projectInfosDir, "is_dirty")
    val historyProjectDirFile = File(projectInfosDir, "history_project_dir.txt")

    val compileContextDbDir = File(databaseDir, "compile_context.db")
    val deployHistoryDbDir = File(databaseDir, "deploy_history.db")

    val localClasspathStoragePathManager = LocalClasspathStoragePathManager(File(juggRootDir, "classpath"))

    val initGradleFilePath = File(stableGradleDir, "readProjectInfo.gradle.kts")
    val runtimeJarFilePath = File(stableGradleDir, "jugg-runtime.jar")
    val runConfigurationInitFile = File(stableGradleDir, RUN_CONFIGURATION_INIT_FILE_NAME)

    val customCompilerDir = File(configDir, "custom_compilers")

    companion object {
        const val RUN_CONFIGURATION_INIT_FILE_NAME = "run_configuration_init.json"

        const val RSYNC_PUSH_CONFIG_DIR_ARGUMENTS = "--include='/.gradle/' --include='/.gradle/jugg/' " +
                "--exclude='/.gradle/jugg/$RUN_CONFIGURATION_INIT_FILE_NAME' " +
                "--include='/.gradle/jugg/**' --exclude='/.gradle/**' " +
                "--include='/build/' --include='/build/jugg/' " +
                "--include='/build/jugg/config/' --include='/build/jugg/config/**' " +
                "--include='/build/jugg/database/' --include='/build/jugg/database/project_infos.db/' --include='/build/jugg/database/project_infos.db/project_infos.json' " +
                "--exclude='/build/**'"
        const val RSYNC_FETCH_DIFF_DIR_ARGUMENTS = "--include='build/jugg/tmp/diff/**'"

        private fun projectPathHash(projectDir: File): String {
            val path = try {
                projectDir.canonicalPath
            } catch (_: IOException) {
                projectDir.absoluteFile.normalize().path
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(path.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(8)
        }
    }
}

/**
 * LocalClasspathStoragePathManager defines stable directories used to store classpath/APK artifacts for local compile workflows.
 */
class LocalClasspathStoragePathManager(
    val rootDir: File,
) {
    val classpathDir: File = File(rootDir, "root")
    val apkDir: File = File(rootDir, "apk")
    val librariesBackupDir: File = File(rootDir, "libraries")
    val embeddedApkDir: File = File(rootDir, "embedded_apk")

    /** Movable full build toolchain baseline; must stay out of [classpathDir] to avoid the compile classpath. */
    val nativeStripDir: File = File(rootDir, "native_strip")

    override fun toString(): String {
        return "LocalClasspathStoragePathManager(rootDir=$rootDir)"
    }
}
