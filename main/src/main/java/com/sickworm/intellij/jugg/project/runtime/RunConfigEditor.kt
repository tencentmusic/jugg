package com.sickworm.intellij.jugg.project.runtime

import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.gradle.compile.RemoteCommandExecutor
import com.sickworm.intellij.jugg.ide.bean.JuggSettingDefinition
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.ide.bean.getDefaultRemoteSyncExcludePatterns
import com.sickworm.intellij.jugg.ide.bean.parseRemoteSyncExcludePatterns
import com.sickworm.intellij.jugg.server.protocols.RunConfigurationTemplate
import java.io.File

/** Value type metadata for editable run-configuration fields. */
enum class RunConfigFieldType(val typeName: String) {
    STRING("string"),
    BOOLEAN("boolean"),
    INT("integer"),
}

/** Logical grouping for editable run-configuration fields. */
enum class RunConfigFieldGroup(val groupName: String) {
    BUILD("build"),
    SCRIPT("script"),
    REMOTE("remote"),
}

/** Single source of truth for run-configuration field metadata, parsing, and redaction. */
data class RunConfigFieldDefinition(
    val key: String,
    val type: RunConfigFieldType,
    val group: RunConfigFieldGroup,
    val defaultValue: Any,
    val sensitive: Boolean = false,
    val description: String,
)

/** One project run configuration together with its selection flag. */
data class RunConfigEntry(
    val configuration: CliRunConfiguration,
    val isCurrent: Boolean,
)

/** Outcome of deleting a project run configuration. */
data class RunConfigDeleteResult(
    val deletedId: String,
    val deletedName: String,
    val newCurrentId: String,
    val newCurrentName: String,
)

/** Host-neutral contract for project-scoped run configuration CRUD and selection. */
interface IRunConfigManager {
    fun list(): List<RunConfigEntry>
    fun get(target: String?): RunConfigEntry
    fun select(target: String): RunConfigEntry
    fun create(
        name: String,
        fromTarget: String?,
        select: Boolean,
        applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
    ): RunConfigEntry

    fun update(
        target: String?,
        applyEdit: (CliRunConfiguration) -> CliRunConfiguration,
    ): Pair<RunConfigEntry, Boolean>

    fun delete(target: String): RunConfigDeleteResult
}

/** Safe validation error whose message never contains credentials or secret values. */
class RunConfigValidationException(
    val fieldPath: String? = null,
    message: String,
) : IllegalArgumentException(message)

/** Raised when a write/select/delete request arrives while compilation is active. */
class RunConfigBusyException(message: String) : IllegalStateException(message)

/**
 * Shared run-configuration field catalog, patch editor, validator, and redacted serializer.
 */
object RunConfigEditor {
    const val REDACTED: String = JuggSettingDefinition.REDACTED

    val fields: List<RunConfigFieldDefinition> = listOf(
        RunConfigFieldDefinition(
            key = "compileCommand",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.BUILD,
            defaultValue = "",
            description = "Gradle command used for full builds (for example, ./gradlew :app:assembleDebug).",
        ),
        RunConfigFieldDefinition(
            key = "outputApkName",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.BUILD,
            defaultValue = "",
            description = "Output APK path or glob pattern relative to the project root.",
        ),
        RunConfigFieldDefinition(
            key = "enableAndroidTest",
            type = RunConfigFieldType.BOOLEAN,
            group = RunConfigFieldGroup.BUILD,
            defaultValue = false,
            description = "Build app and androidTest APKs together for instrumentation runs.",
        ),
        RunConfigFieldDefinition(
            key = "enableCustomApkInstallScript",
            type = RunConfigFieldType.BOOLEAN,
            group = RunConfigFieldGroup.SCRIPT,
            defaultValue = false,
            description = "Use customApkInstallScript instead of default adb APK installation.",
        ),
        RunConfigFieldDefinition(
            key = "customApkInstallScript",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.SCRIPT,
            defaultValue = "",
            description = "Project-local shell command or script used to install and reinstall the app APK.",
        ),
        RunConfigFieldDefinition(
            key = "enableCustomApkSignScript",
            type = RunConfigFieldType.BOOLEAN,
            group = RunConfigFieldGroup.SCRIPT,
            defaultValue = false,
            description = "Use customApkSignScript instead of default keystore APK signing.",
        ),
        RunConfigFieldDefinition(
            key = "customApkSignScript",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.SCRIPT,
            defaultValue = "",
            description = "Project-local shell command or script used to sign rewritten APKs in place.",
        ),
        RunConfigFieldDefinition(
            key = "isRemoteCompile",
            type = RunConfigFieldType.BOOLEAN,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = false,
            description = "Enable remote Gradle compilation over SSH.",
        ),
        RunConfigFieldDefinition(
            key = "syncMode",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = SyncMode.RSYNC_SIMPLE.modeName,
            description = "Remote file sync mode: rsync_simple, rsync, or iFt.",
        ),
        RunConfigFieldDefinition(
            key = "isSyncAllProjects",
            type = RunConfigFieldType.BOOLEAN,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = false,
            description = "Sync all projects under localToRemoteSyncPath (used by rsync and iFt modes).",
        ),
        RunConfigFieldDefinition(
            key = "remoteSshUser",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "SSH username on the remote build host.",
        ),
        RunConfigFieldDefinition(
            key = "remoteSshPassword",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            sensitive = true,
            description = "SSH password or private key path; leave empty to use ~/.ssh keys (redacted in output).",
        ),
        RunConfigFieldDefinition(
            key = "remoteSshIp",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "SSH hostname or IP address of the remote build host.",
        ),
        RunConfigFieldDefinition(
            key = "remoteSshPort",
            type = RunConfigFieldType.INT,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = 0,
            description = "SSH port on the remote build host (1..65535 when remote compile is enabled).",
        ),
        RunConfigFieldDefinition(
            key = "localToRemoteIftConfigName",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "IFT config name for uploading sources to remote host (iFt mode only).",
        ),
        RunConfigFieldDefinition(
            key = "localToRemoteSyncPath",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "Local sync root directory containing the project (rsync and iFt modes).",
        ),
        RunConfigFieldDefinition(
            key = "remoteSyncPath",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "Remote root directory for synced sources; empty defaults to \$HOME/remote.",
        ),
        RunConfigFieldDefinition(
            key = "remoteToLocalIftConfigName",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "IFT config name for downloading build outputs from remote host (iFt mode only).",
        ),
        RunConfigFieldDefinition(
            key = "remoteToLocalSyncPath",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "Local directory for receiving synced build outputs (rsync and iFt modes).",
        ),
        RunConfigFieldDefinition(
            key = "httpProxyIp",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "Optional HTTP proxy host for remote Gradle builds.",
        ),
        RunConfigFieldDefinition(
            key = "httpProxyPort",
            type = RunConfigFieldType.INT,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = 0,
            description = "Optional HTTP proxy port for remote Gradle builds (0..65535).",
        ),
        RunConfigFieldDefinition(
            key = "environmentVariables",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            sensitive = true,
            description = "Remote SSH environment variables formatted as VAR=value; VAR2=value2 (redacted in output).",
        ),
        RunConfigFieldDefinition(
            key = "remoteSyncExcludePatterns",
            type = RunConfigFieldType.STRING,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = "",
            description = "Semicolon-separated rsync exclude glob patterns relative to transfer root.",
        ),
        RunConfigFieldDefinition(
            key = "isRemoteSyncExcludePatternsCustomized",
            type = RunConfigFieldType.BOOLEAN,
            group = RunConfigFieldGroup.REMOTE,
            defaultValue = false,
            description = "Whether remoteSyncExcludePatterns overrides Jugg default exclude patterns.",
        ),
    )

    private val fieldByKey: Map<String, RunConfigFieldDefinition> = fields.associateBy { it.key }
    private val validSyncModes: Set<String> = SyncMode.values().map { it.modeName }.toSet()

    fun findField(key: String): RunConfigFieldDefinition {
        return fieldByKey[key]
            ?: throw RunConfigValidationException(key, "Unknown run configuration field: $key")
    }

    fun fieldCatalog(): List<Map<String, Any>> {
        return fields.map { def ->
            linkedMapOf(
                "key" to def.key,
                "type" to def.type.typeName,
                "group" to def.group.groupName,
                "defaultValue" to def.defaultValue,
                "sensitive" to def.sensitive,
                "description" to def.description,
            )
        }
    }

    /** Resolves a target selector (UUID or exact name), or returns the current entry when target is null. */
    fun resolveTarget(entries: List<RunConfigEntry>, target: String?): RunConfigEntry {
        if (entries.isEmpty()) {
            throw RunConfigValidationException("target", "No Jugg run configuration found for this project.")
        }
        val selector = target?.trim()
        if (selector.isNullOrEmpty()) {
            return entries.firstOrNull { it.isCurrent } ?: entries.first()
        }
        entries.firstOrNull { it.configuration.id == selector }?.let { return it }
        val byName = entries.filter { it.configuration.name == selector }
        return when (byName.size) {
            1 -> byName.single()
            0 -> throw RunConfigValidationException("target", "Run configuration not found: $selector")
            else -> {
                val ids = byName.joinToString(", ") { it.configuration.id }
                throw RunConfigValidationException(
                    "target",
                    "Multiple run configurations share name '$selector' ($ids). Specify the exact UUID.",
                )
            }
        }
    }

    /** Applies reset/template/unset/patch mutations in deterministic order and validates the final state. */
    fun applyMutation(
        base: CliRunConfiguration,
        projectDir: String,
        rawConfig: Map<String, Any?> = emptyMap(),
        unsetKeys: List<String> = emptyList(),
        resetRemote: Boolean = false,
        fromDefaultRemote: Boolean = false,
        defaultTemplate: RunConfigurationTemplate = RunConfigurationTemplate.default,
    ): CliRunConfiguration {
        if (resetRemote && fromDefaultRemote) {
            throw RunConfigValidationException(
                message = "resetRemote and fromDefaultRemote cannot both be true.",
            )
        }

        val parsedUnset = unsetKeys.map { key ->
            findField(key).key
        }.distinct()
        val parsedPatch = LinkedHashMap<String, Any>(rawConfig.size)
        for ((key, rawValue) in rawConfig) {
            val definition = findField(key)
            parsedPatch[definition.key] = parseFieldValue(definition, rawValue)
        }

        var updated = base
        if (resetRemote) {
            updated = updated.withRemoteTemplate(RunConfigurationTemplate.default)
        } else if (fromDefaultRemote) {
            updated = updated.withRemoteTemplate(defaultTemplate)
        }

        for (key in parsedUnset) {
            updated = resetField(updated, key)
        }

        for ((key, value) in parsedPatch) {
            updated = setField(updated, key, value)
        }

        // Automatically keep exclude customization flag coherent when only one side is specified.
        val hasExcludePatterns = parsedPatch.containsKey("remoteSyncExcludePatterns")
        val hasExcludeCustomized = parsedPatch.containsKey("isRemoteSyncExcludePatternsCustomized")
        if (hasExcludePatterns && !hasExcludeCustomized) {
            updated = updated.copy(isRemoteSyncExcludePatternsCustomized = true)
        } else if (!hasExcludePatterns && hasExcludeCustomized && !updated.isRemoteSyncExcludePatternsCustomized) {
            updated = updated.copy(remoteSyncExcludePatterns = "")
        }

        // When enabling remote compile for the first time without an explicit syncMode, default to rsync_simple
        // instead of inheriting the historical "iFt" default (including from a disabled local template).
        val explicitSyncMode = parsedPatch.containsKey("syncMode") ||
            (fromDefaultRemote && defaultTemplate.isRemoteCompile && !defaultTemplate.syncMode.isNullOrBlank())
        if (!base.isRemoteCompile && updated.isRemoteCompile && !explicitSyncMode) {
            val hasAnyIftOrSplitPath = updated.localToRemoteIftConfigName.isNotEmpty() ||
                updated.remoteToLocalIftConfigName.isNotEmpty() ||
                updated.localToRemoteSyncPath.isNotEmpty() ||
                updated.remoteToLocalSyncPath.isNotEmpty()
            if (updated.syncMode.isBlank() || (updated.syncMode == SyncMode.IFT.modeName && !hasAnyIftOrSplitPath)) {
                updated = updated.copy(syncMode = SyncMode.RSYNC_SIMPLE.modeName)
            }
        }
        if (updated.syncMode.isBlank()) {
            updated = updated.copy(syncMode = SyncMode.IFT.modeName)
        }

        validate(updated, projectDir)
        return updated
    }

    /** Returns whether any editable configuration field changed between [before] and [after]. */
    fun hasEditableChanges(before: CliRunConfiguration, after: CliRunConfiguration): Boolean {
        return before.copy(generatedAt = 0L) != after.copy(generatedAt = 0L)
    }

    /** Validates field-level constraints and, when remote compile is enabled, full remote completeness. */
    fun validate(configuration: CliRunConfiguration, projectDir: String) {
        if (configuration.compileCommand.isBlank()) {
            throw RunConfigValidationException("compileCommand", "compileCommand cannot be empty.")
        }
        if (configuration.outputApkName.isBlank()) {
            throw RunConfigValidationException("outputApkName", "outputApkName cannot be empty.")
        }
        if (configuration.enableCustomApkInstallScript && configuration.customApkInstallScript.isBlank()) {
            throw RunConfigValidationException(
                "customApkInstallScript",
                "customApkInstallScript is required when enableCustomApkInstallScript is true.",
            )
        }
        if (configuration.enableCustomApkSignScript && configuration.customApkSignScript.isBlank()) {
            throw RunConfigValidationException(
                "customApkSignScript",
                "customApkSignScript is required when enableCustomApkSignScript is true.",
            )
        }
        if (configuration.remoteSshPort !in 0..65535) {
            throw RunConfigValidationException("remoteSshPort", "Invalid value at remoteSshPort (expected port 0..65535).")
        }
        if (configuration.httpProxyPort !in 0..65535) {
            throw RunConfigValidationException("httpProxyPort", "Invalid value at httpProxyPort (expected port 0..65535).")
        }
        if (configuration.syncMode !in validSyncModes) {
            throw RunConfigValidationException(
                "syncMode",
                "Invalid value at syncMode (expected one of ${validSyncModes.joinToString(", ")}).",
            )
        }
        if (configuration.remoteSshPassword == REDACTED) {
            throw RunConfigValidationException(
                "remoteSshPassword",
                "Invalid value at remoteSshPassword (expected an unmasked value).",
            )
        }
        if (configuration.environmentVariables == REDACTED) {
            throw RunConfigValidationException(
                "environmentVariables",
                "Invalid value at environmentVariables (expected an unmasked value).",
            )
        }
        if (configuration.isRemoteSyncExcludePatternsCustomized || configuration.remoteSyncExcludePatterns.isNotEmpty()) {
            try {
                parseRemoteSyncExcludePatterns(configuration.remoteSyncExcludePatterns)
            } catch (e: JuggException) {
                throw RunConfigValidationException(
                    "remoteSyncExcludePatterns",
                    e.message?.trim() ?: "Invalid value at remoteSyncExcludePatterns.",
                )
            }
        }
        if (configuration.isRemoteCompile) {
            val options = try {
                configuration.toCompileOptions(JuggPathManager(File(projectDir)))
            } catch (e: JuggException) {
                throw RunConfigValidationException(
                    message = sanitizeErrorMessage(e.message ?: "Invalid run configuration.", configuration),
                )
            }
            try {
                options.checkConfig()
            } catch (e: JuggException) {
                throw RunConfigValidationException(
                    message = sanitizeErrorMessage(e.message ?: "Invalid remote compile configuration.", configuration),
                )
            }
        }
    }

    /** Produces a compact redacted summary map for `list`. */
    fun toSummaryMap(entry: RunConfigEntry): Map<String, Any> {
        val config = entry.configuration
        val remoteTarget = if (config.remoteSshIp.isNotEmpty()) {
            val userPrefix = config.remoteSshUser.takeIf { it.isNotEmpty() }?.let { "$it@" }.orEmpty()
            val portSuffix = config.remoteSshPort.takeIf { it > 0 }?.let { ":$it" }.orEmpty()
            "$userPrefix${config.remoteSshIp}$portSuffix"
        } else {
            ""
        }
        return linkedMapOf(
            "id" to config.id,
            "name" to config.name,
            "isCurrent" to entry.isCurrent,
            "moduleName" to config.moduleName,
            "variant" to config.variant,
            "buildTarget" to config.buildTarget.name,
            "compileCommand" to config.compileCommand,
            "isRemoteCompile" to config.isRemoteCompile,
            "syncMode" to effectiveSyncModeName(config.syncMode),
            "remoteTarget" to remoteTarget,
        )
    }

    /** Produces a complete redacted detail map for `get`, `select`, `create`, and `set`. */
    fun toDetailMap(entry: RunConfigEntry): Map<String, Any> {
        val config = entry.configuration
        val effectiveExcludes = if (config.isRemoteSyncExcludePatternsCustomized) {
            runCatching { parseRemoteSyncExcludePatterns(config.remoteSyncExcludePatterns) }
                .getOrElse { emptyList() }
        } else {
            getDefaultRemoteSyncExcludePatterns()
        }
        return linkedMapOf(
            "id" to config.id,
            "name" to config.name,
            "isCurrent" to entry.isCurrent,
            "moduleName" to config.moduleName,
            "variant" to config.variant,
            "buildTarget" to config.buildTarget.name,
            "generatedBy" to config.generatedBy,
            "compileCommand" to config.compileCommand,
            "outputApkName" to config.outputApkName,
            "enableAndroidTest" to (config.buildTarget == BuildTarget.ANDROID_TEST),
            "enableCustomApkInstallScript" to config.enableCustomApkInstallScript,
            "customApkInstallScript" to config.customApkInstallScript,
            "enableCustomApkSignScript" to config.enableCustomApkSignScript,
            "customApkSignScript" to config.customApkSignScript,
            "isRemoteCompile" to config.isRemoteCompile,
            "syncMode" to effectiveSyncModeName(config.syncMode),
            "isSyncAllProjects" to config.isSyncAllProjects,
            "remoteSshUser" to config.remoteSshUser,
            "remoteSshPassword" to redactSecretValue(config.remoteSshPassword),
            "hasRemoteSshPassword" to config.remoteSshPassword.isNotEmpty(),
            "remoteSshIp" to config.remoteSshIp,
            "remoteSshPort" to config.remoteSshPort,
            "localToRemoteIftConfigName" to config.localToRemoteIftConfigName,
            "localToRemoteSyncPath" to config.localToRemoteSyncPath,
            "remoteSyncPath" to config.remoteSyncPath,
            "remoteToLocalIftConfigName" to config.remoteToLocalIftConfigName,
            "remoteToLocalSyncPath" to config.remoteToLocalSyncPath,
            "httpProxyIp" to config.httpProxyIp,
            "httpProxyPort" to config.httpProxyPort,
            "environmentVariables" to redactSecretValue(config.environmentVariables),
            "hasEnvironmentVariables" to config.environmentVariables.isNotEmpty(),
            "remoteSyncExcludePatterns" to config.remoteSyncExcludePatterns,
            "isRemoteSyncExcludePatternsCustomized" to config.isRemoteSyncExcludePatternsCustomized,
            "effectiveRemoteSyncExcludePatterns" to effectiveExcludes,
        )
    }

    private fun parseFieldValue(definition: RunConfigFieldDefinition, rawValue: Any?): Any {
        if (rawValue == null) {
            throw RunConfigValidationException(
                definition.key,
                "Invalid value at ${definition.key} (expected ${definition.type.typeName}; use unset to reset).",
            )
        }
        val parsed: Any = when (definition.type) {
            RunConfigFieldType.STRING -> {
                rawValue as? String ?: throw RunConfigValidationException(
                    definition.key,
                    "Invalid value at ${definition.key} (expected string).",
                )
            }

            RunConfigFieldType.BOOLEAN -> when (rawValue) {
                is Boolean -> rawValue
                is String -> when (rawValue) {
                    "true" -> true
                    "false" -> false
                    else -> throw RunConfigValidationException(
                        definition.key,
                        "Invalid value at ${definition.key} (expected boolean true or false).",
                    )
                }

                else -> throw RunConfigValidationException(
                    definition.key,
                    "Invalid value at ${definition.key} (expected boolean).",
                )
            }

            RunConfigFieldType.INT -> when (rawValue) {
                is Int -> rawValue
                is Long -> {
                    if (rawValue < Int.MIN_VALUE || rawValue > Int.MAX_VALUE) {
                        throw RunConfigValidationException(
                            definition.key,
                            "Invalid value at ${definition.key} (expected 32-bit integer).",
                        )
                    }
                    rawValue.toInt()
                }

                is Number -> {
                    val doubleVal = rawValue.toDouble()
                    if (!doubleVal.isFinite() || doubleVal % 1.0 != 0.0 ||
                        doubleVal < Int.MIN_VALUE || doubleVal > Int.MAX_VALUE
                    ) {
                        throw RunConfigValidationException(
                            definition.key,
                            "Invalid value at ${definition.key} (expected integer).",
                        )
                    }
                    doubleVal.toInt()
                }

                is String -> rawValue.toIntOrNull() ?: throw RunConfigValidationException(
                    definition.key,
                    "Invalid value at ${definition.key} (expected integer).",
                )

                else -> throw RunConfigValidationException(
                    definition.key,
                    "Invalid value at ${definition.key} (expected integer).",
                )
            }
        }
        if (definition.sensitive && parsed is String && parsed == REDACTED) {
            throw RunConfigValidationException(
                definition.key,
                "Invalid value at ${definition.key} (expected an unmasked value).",
            )
        }
        return parsed
    }

    private fun resetField(config: CliRunConfiguration, key: String): CliRunConfiguration {
        val definition = findField(key)
        val reset = setField(config, key, definition.defaultValue)
        return if (key == "remoteSyncExcludePatterns") {
            reset.copy(isRemoteSyncExcludePatternsCustomized = false)
        } else {
            reset
        }
    }

    private fun setField(config: CliRunConfiguration, key: String, value: Any): CliRunConfiguration {
        return when (key) {
            "compileCommand" -> config.copy(compileCommand = value as String)
            "outputApkName" -> config.copy(outputApkName = value as String)
            "enableAndroidTest" -> config.copy(
                buildTarget = if (value as Boolean) BuildTarget.ANDROID_TEST else BuildTarget.APP,
            )

            "enableCustomApkInstallScript" -> config.copy(enableCustomApkInstallScript = value as Boolean)
            "customApkInstallScript" -> config.copy(customApkInstallScript = value as String)
            "enableCustomApkSignScript" -> config.copy(enableCustomApkSignScript = value as Boolean)
            "customApkSignScript" -> config.copy(customApkSignScript = value as String)
            "isRemoteCompile" -> config.copy(isRemoteCompile = value as Boolean)
            "syncMode" -> config.copy(syncMode = value as String)
            "isSyncAllProjects" -> config.copy(isSyncAllProjects = value as Boolean)
            "remoteSshUser" -> config.copy(remoteSshUser = value as String)
            "remoteSshPassword" -> config.copy(remoteSshPassword = value as String)
            "remoteSshIp" -> config.copy(remoteSshIp = value as String)
            "remoteSshPort" -> config.copy(remoteSshPort = value as Int)
            "localToRemoteIftConfigName" -> config.copy(localToRemoteIftConfigName = value as String)
            "localToRemoteSyncPath" -> config.copy(localToRemoteSyncPath = value as String)
            "remoteSyncPath" -> config.copy(remoteSyncPath = value as String)
            "remoteToLocalIftConfigName" -> config.copy(remoteToLocalIftConfigName = value as String)
            "remoteToLocalSyncPath" -> config.copy(remoteToLocalSyncPath = value as String)
            "httpProxyIp" -> config.copy(httpProxyIp = value as String)
            "httpProxyPort" -> config.copy(httpProxyPort = value as Int)
            "environmentVariables" -> config.copy(environmentVariables = value as String)
            "remoteSyncExcludePatterns" -> config.copy(remoteSyncExcludePatterns = value as String)
            "isRemoteSyncExcludePatternsCustomized" -> config.copy(isRemoteSyncExcludePatternsCustomized = value as Boolean)
            else -> throw RunConfigValidationException(key, "Unknown run configuration field: $key")
        }
    }

    private fun redactSecretValue(value: String): String {
        return if (value.isEmpty()) "" else REDACTED
    }

    /** Matches JuggRunConfigurationOptions/CliRunConfiguration.toCompileOptions fallback for empty syncMode. */
    private fun effectiveSyncModeName(rawSyncMode: String): String {
        return SyncMode.values().find { it.modeName == rawSyncMode }?.modeName ?: SyncMode.IFT.modeName
    }

    private fun sanitizeErrorMessage(raw: String, config: CliRunConfiguration): String {
        var sanitized = raw.trim()
        sanitized = RemoteCommandExecutor.redactSecret(sanitized, config.remoteSshPassword)
        sanitized = RemoteCommandExecutor.redactSecret(sanitized, config.environmentVariables)
        return sanitized
    }
}
