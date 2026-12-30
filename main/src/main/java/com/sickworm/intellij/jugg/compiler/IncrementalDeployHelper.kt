package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.ApkFileModifier
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.apk.CustomApkSignScriptRunner
import com.sickworm.intellij.jugg.deploy.run.DeployItem
import com.sickworm.intellij.jugg.deploy.toDeployItem
import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.project.info.SigningConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Extract from JuggDeployHelper and BuildIncrementalApkCommand.
 * Update contents to apk and resign.
 */
class IncrementalDeployHelper(private val context: ICompileContext, private val logger: Logger) {

    /**
     * @param customApkSignScript project command replacing the default keystore signing step, empty to keep the default
     * @return <isSuccess, failedReason>
     */
    fun updateApk(
        apkInfos: List<ApkInfo>,
        allDeployItems: List<DeployItem>,
        customApkSignScript: String = "",
        compileUiHandler: CompileUiHandler = CompileUiHandler.DEFAULT,
        skipSign: Boolean = false,
    ): Pair<Boolean, String> {
        val baseApk = apkInfos.firstOrNull { it.baseApk != null }?.baseApk?.apkFile
        if (baseApk == null) {
            throw JuggException.baseApkNotFound(context.packageName, context.apkInfos)
        }

        val signScriptRunner = customApkSignScript.takeIf { !skipSign && it.isNotBlank() }?.let {
            CustomApkSignScriptRunner(it, context.projectDir, context.cmdCompileEnv, compileUiHandler, logger)
        }
        val apkSigningConfigs = if (skipSign) {
            emptyMap()
        } else {
            apkInfos.associateWith { apkInfo ->
                val signingConfig = context.getSigningConfig(apkInfo)
                if (signScriptRunner == null) {
                    validateSigningConfig(signingConfig)?.let {
                        logger.warn(it)
                        return false to it
                    }
                }
                signingConfig
            }
        }

        apkInfos.forEach { apkInfo ->
            val signingConfig = apkSigningConfigs[apkInfo]
            apkInfo.files.forEach { apkUnit ->
                val apkFile = apkUnit.apkFile
                val isBaseApk = apkFile == baseApk
                val modifier = ApkFileModifier(
                    apkFile, signingConfig, context.androidHome, logger, context.cmdCompileEnv, signScriptRunner,
                )
                val deployItems = mutableListOf<DeployItem>()
                allDeployItems.forEach {
                    if (it.belongsTo(apkFile.path) || (isBaseApk && it.apkPath == DeployItem.FLAG_BASE_APK)) {
                        deployItems.add(it)
                    }
                }
                logger.debug("Update apk: $apkFile\nDeploy items:\n${deployItems.joinToString("\n") { "    " + it.name }}\n")
                try {
                    deployItems.forEach {
                        val path = if (it.type == CompileOutput.Type.Dex) {
                            // put in INCREMENTAL_DATA_PATH
                            INCREMENTAL_DATA_PATH + it.name + ".dex"
                        } else {
                            // override
                            it.name
                        }
                        val sourceFile = it.sourceFileOrNull()
                        if (sourceFile != null) {
                            modifier.addFile(path, sourceFile, it.size, it.checksum)
                        } else {
                            modifier.addFile(path, it.content)
                        }
                    }
                    modifier.insertAndResign(skipSign)
                } catch (e: Exception) {
                    logger.warn("Update apk failed: ${apkFile.absolutePath}", e)
                    return false to "Update apk failed: ${apkFile.absolutePath}, reason: ${e.message ?: e}"
                }
                logger.info("Update apk success, output: ${apkFile.absolutePath}")
            }
        }
        return true to ""
    }

    private fun validateSigningConfig(signingConfig: SigningConfig?): String? {
        if (signingConfig == null) {
            return "Unable to update APK, signing config not found."
        }
        val configuredKeystore = signingConfig.keystore
        val invalidReason = when {
            configuredKeystore == null -> "keystore path is missing"
            !configuredKeystore.exists() -> "keystore does not exist or is not accessible"
            signingConfig.storePassword == null -> "keystore password is missing"
            else -> null
        }
        if (invalidReason == null) {
            return null
        }
        val keystore = configuredKeystore?.absoluteFile
        val parent = keystore?.parentFile
        return "Unable to update APK, signing config '${signingConfig.configName}' is invalid: $invalidReason. " +
                "Keystore: ${keystore?.path}, readable: ${keystore?.canRead()}, " +
                "parent directory visible: ${parent?.isDirectory}, traversable: ${parent?.canExecute()}, " +
                "user.name: ${System.getProperty("user.name")}, user.home: ${System.getProperty("user.home")}."
    }

    fun exportIncrementalApk(
        outputDir: File,
        deployItems: List<DeployItem>,
        customApkSignScript: String = "",
    ): ExportIncrementalApkResult {
        try {
            return doExportIncrementalApk(outputDir, deployItems, customApkSignScript)
        } catch (e: Exception) {
            logger.warn("Export incremental apk failed", e)
            return ExportIncrementalApkResult(
                isSuccess = false,
                apkFiles = emptyList(),
                failedReason = "Unexpected error: ${e.message ?: e}",
            )
        }
    }

    private fun doExportIncrementalApk(
        outputDir: File,
        deployItems: List<DeployItem>,
        customApkSignScript: String,
    ): ExportIncrementalApkResult {
        val tempPrefix = ".tmp_"
        fun mapToTempApkFile(apkFile: File): File {
            val apkName = tempPrefix + "jugg_inc_" + apkFile.name
            return File(outputDir, apkName)
        }
        fun mapApkInfos(apkInfos: List<ApkInfo>, apkFileMapper: (File) -> File): List<ApkInfo> {
            return apkInfos.map { apkInfo ->
                ApkInfo(apkInfo.files.map {
                    ApkFileUnit(it.applicationId, it.moduleName, it.debuggable, apkFileMapper(it.apkFile))
                }, apkInfo.applicationId, apkInfo.instrumentationTargetPackage, apkInfo.instrumentationRunner)
            }
        }

        val tempApkFiles = mutableListOf<File>()
        try {
            val apkInfos = mapApkInfos(context.apkInfos) { originApkFile ->
                val tempApkFile = mapToTempApkFile(originApkFile)
                tempApkFiles.add(tempApkFile)
                originApkFile.copyTo(tempApkFile, overwrite = true)
                tempApkFile
            }
            val tempDeployItems = deployItems.map {
                val tempApkPath = if (File(it.apkPath).exists()) {
                    mapToTempApkFile(File(it.apkPath)).path
                } else {
                    it.apkPath
                }
                val tempTargetApkPaths = it.targetApkPaths.map { targetPath ->
                    if (File(targetPath).exists()) {
                        mapToTempApkFile(File(targetPath)).path
                    } else {
                        targetPath
                    }
                }
                return@map it.copyWithApkPaths(tempApkPath, tempTargetApkPaths)
            }

            val (isSuccess, failedReason) = updateApk(
                apkInfos = apkInfos,
                allDeployItems = tempDeployItems,
                customApkSignScript = customApkSignScript,
            )
            if (!isSuccess) {
                return ExportIncrementalApkResult(
                    isSuccess = false,
                    apkFiles = emptyList(),
                    failedReason = failedReason,
                )
            }

            val finalApkInfos = mapApkInfos(apkInfos) { tempApkFile ->
                val apkName = tempApkFile.name.substringAfter(tempPrefix)
                val finalApkFile = File(outputDir, apkName)
                Files.move(tempApkFile.toPath(), finalApkFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                finalApkFile
            }
            val apkFiles = finalApkInfos.flatMap { apkInfo -> apkInfo.files.map { it.apkFile } }
            return ExportIncrementalApkResult(true, apkFiles, "")
        } finally {
            tempApkFiles.forEach { tempFile ->
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            }
        }
    }

    companion object {
        const val INCREMENTAL_DATA_PATH = "assets/jugg_/"
    }
}
