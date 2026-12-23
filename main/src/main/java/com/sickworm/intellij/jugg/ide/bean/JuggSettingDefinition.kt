package com.sickworm.intellij.jugg.ide.bean

import com.google.gson.*
import com.sickworm.intellij.jugg.project.runtime.parseSettingsJson
import com.sickworm.intellij.jugg.server.protocols.RunConfigurationTemplate
import kotlin.reflect.KMutableProperty0
import kotlin.reflect.KProperty0

/**
 * Explicit runtime value types for settings and template fields.
 * Avoids KProperty.returnType and kotlin-reflect on delegated properties compiled with Kotlin 1.9,
 * which fails with NoSuchFieldException under Kotlin 2.x kotlin-reflect in newer Android Studio hosts.
 */
enum class SettingValueType(val expectedType: String, val nullable: Boolean = false) {
    BOOLEAN("kotlin.Boolean"),
    INT("kotlin.Int"),
    LONG("kotlin.Long"),
    STRING("kotlin.String"),
    NULLABLE_STRING("kotlin.String?", nullable = true),
    RUN_CONFIGURATION_TEMPLATE(RunConfigurationTemplate::class.java.name),
}

/** Shared metadata and typed values for settings exposed by IDE, MCP, and CLI. */
class JuggSettingDefinition(
    val property: KProperty0<*>,
    val valueType: SettingValueType,
    val label: String,
    val description: String,
    val writable: Boolean = property is KMutableProperty0<*>,
) {
    val key get() = property.name
    val expectedType get() = valueType.expectedType
    internal val storageKey get() = if (key == "defaultCompileSettings") "defaultCompileSettingsJson" else key
    private val gson = Gson()

    fun defaultValue(): JsonElement = when {
        key == "defaultCompileSettings" -> gson.toJsonTree(RunConfigurationTemplate.default)
        writable -> requireNotNull(JuggSettings.defaultValue(key))
        else -> gson.toJsonTree(property.get())
    }

    fun value(snapshot: JsonObject): JsonElement {
        if (!writable) return gson.toJsonTree(property.get())
        val stored = snapshot[storageKey] ?: return defaultValue()
        if (key == "defaultCompileSettings") {
            require(stored.isJsonPrimitive && stored.asJsonPrimitive.isString) { "Invalid stored setting: $key" }
            return if (stored.asString.isEmpty()) defaultValue() else parse(stored.asString)
        }
        return validate(stored.deepCopy())
    }

    fun parse(raw: String): JsonElement = try {
        val value = when (valueType) {
            SettingValueType.BOOLEAN -> { require(raw == "true" || raw == "false"); JsonPrimitive(raw.toBooleanStrict()) }
            SettingValueType.INT -> JsonPrimitive(raw.toInt())
            SettingValueType.LONG -> JsonPrimitive(raw.toLong())
            SettingValueType.STRING -> JsonPrimitive(raw)
            SettingValueType.NULLABLE_STRING -> if (raw.isBlank() || raw == "null") JsonNull.INSTANCE else JsonPrimitive(raw)
            SettingValueType.RUN_CONFIGURATION_TEMPLATE -> parseSettingsJson(raw)
        }
        validate(value)
    } catch (e: InvalidSettingValue) {
        throw e
    } catch (_: Exception) {
        throw InvalidSettingValue(key, expectedType, key)
    }

    private fun validate(value: JsonElement): JsonElement {
        val primitive = value.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
        when (valueType) {
            SettingValueType.BOOLEAN -> require(primitive?.isBoolean == true)
            SettingValueType.INT -> require(primitive?.isNumber == true && primitive.asString.toIntOrNull() != null)
            SettingValueType.LONG -> require(primitive?.isNumber == true && primitive.asString.toLongOrNull() != null)
            SettingValueType.STRING -> require(primitive?.isString == true)
            SettingValueType.NULLABLE_STRING -> require(primitive?.isString == true || value.isJsonNull)
            SettingValueType.RUN_CONFIGURATION_TEMPLATE -> validateTemplate(value)
        }
        when (key) {
            "maxCompileSourceModules", "maxCompileSourceFilePoints",
            "maxCacheSnapshotsPerProject", "maxCacheSnapshotSizeGiB" -> require(value.asInt > 0)
            "cacheBackupOnCompileCommandChange" -> require(
                value.asString in setOf(
                    JuggSettings.CACHE_BACKUP_ASK,
                    JuggSettings.CACHE_BACKUP_AUTO,
                    JuggSettings.CACHE_BACKUP_NEVER,
                )
            )
            "serverExpireTimeMill" -> require(value.asLong >= -1)
            "serverUrl" -> if (!value.isJsonNull) {
                val uri = java.net.URI(value.asString.trim())
                require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank())
                return JsonPrimitive(value.asString.trim())
            }
            "deviceCompatRecordJson", "sliceDeployRecordJson" -> validateRecords(value.asString)
        }
        return value
    }

    private fun validateRecords(raw: String) {
        if (raw.isEmpty()) return
        val records = parseSettingsJson(raw).asJsonArray
        val fields = if (key == "deviceCompatRecordJson") setOf("displayName", "applications")
            else setOf("displayName", "firstSliceSize", "sliceSize")
        records.forEachIndexed { index, record ->
            val path = "$key[$index]"
            if (!record.isJsonObject) throw InvalidSettingValue(key, "record object", path)
            record.asJsonObject.entrySet().forEach { (name, field) ->
                if (name !in fields) throw InvalidSettingValue(key, "known record field", "$path.$name")
                validateRecordField(name, field, "$path.$name")
            }
        }
    }

    private fun validateRecordField(name: String, field: JsonElement, path: String) {
        if (field.isJsonNull) return
        val valid = when (name) {
            "applications" -> field.isJsonArray && field.asJsonArray.all { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            "displayName" -> field.isJsonPrimitive && field.asJsonPrimitive.isString
            else -> field.isJsonPrimitive && field.asJsonPrimitive.isNumber && (field.asString.toIntOrNull() ?: 0) > 0
        }
        if (!valid) throw InvalidSettingValue(key, if (name in setOf("firstSliceSize", "sliceSize")) "positive Int" else name, path)
    }

    private fun validateTemplate(value: JsonElement) {
        require(value.isJsonObject)
        val defaults = gson.toJsonTree(RunConfigurationTemplate.default).asJsonObject
        value.asJsonObject.entrySet().forEach { (name, field) ->
            val path = "$key.$name"
            val fieldType = TEMPLATE_FIELD_TYPES[name] ?: throw InvalidSettingValue(key, expectedType, path)
            val valid = if (field.isJsonNull) fieldType.nullable else when (fieldType) {
                SettingValueType.BOOLEAN -> field.isJsonPrimitive && field.asJsonPrimitive.isBoolean
                SettingValueType.INT -> field.isJsonPrimitive && field.asJsonPrimitive.isNumber && field.asString.toIntOrNull() != null
                SettingValueType.STRING, SettingValueType.NULLABLE_STRING -> field.isJsonPrimitive && field.asJsonPrimitive.isString
                else -> false
            }
            if (!valid) throw InvalidSettingValue(key, fieldType.expectedType, path)
            if (name in SECRET_FIELDS && !field.isJsonNull && field.asString == REDACTED) {
                throw InvalidSettingValue(key, "an unmasked value", path)
            }
        }
        // Partial templates inherit the same defaults as a new IDE run configuration.
        defaults.entrySet().forEach { (name, field) -> if (!value.asJsonObject.has(name)) value.asJsonObject.add(name, field) }
        TEMPLATE_FIELD_TYPES.filterValues { !it.nullable }.keys.forEach { require(value.asJsonObject.has(it)) }
        for (name in listOf("remoteSshPort", "httpProxyPort")) {
            if (value.asJsonObject[name].asInt !in 0..65535) throw InvalidSettingValue(key, "port 0..65535", "$key.$name")
        }
        val mode = value.asJsonObject["syncMode"]
        if (mode != null && !mode.isJsonNull && SyncMode.values().none { it.modeName == mode.asString }) {
            throw InvalidSettingValue(key, "sync mode", "$key.syncMode")
        }
    }

    fun display(value: JsonElement): JsonElement {
        if (key != "defaultCompileSettings") return value.deepCopy()
        return value.deepCopy().also { copy ->
            SECRET_FIELDS.forEach { name ->
                val secret = copy.asJsonObject[name]
                if (secret != null && !secret.isJsonNull && secret.asString.isNotEmpty()) copy.asJsonObject.addProperty(name, REDACTED)
            }
        }
    }

    companion object {
        const val REDACTED = "<redacted>"
        private val SECRET_FIELDS = setOf("remoteSshPassword", "environmentVariables")
        internal val TEMPLATE_FIELD_TYPES: Map<String, SettingValueType> = mapOf(
            "templateName" to SettingValueType.STRING,
            "compileCommand" to SettingValueType.NULLABLE_STRING,
            "outputApkName" to SettingValueType.NULLABLE_STRING,
            "isRemoteCompile" to SettingValueType.BOOLEAN,
            "remoteSshUser" to SettingValueType.NULLABLE_STRING,
            "remoteSshPassword" to SettingValueType.NULLABLE_STRING,
            "remoteSshIp" to SettingValueType.NULLABLE_STRING,
            "remoteSshPort" to SettingValueType.INT,
            "localToRemoteIftConfigName" to SettingValueType.NULLABLE_STRING,
            "localToRemoteSyncPath" to SettingValueType.NULLABLE_STRING,
            "remoteSyncPath" to SettingValueType.NULLABLE_STRING,
            "remoteToLocalIftConfigName" to SettingValueType.NULLABLE_STRING,
            "remoteToLocalSyncPath" to SettingValueType.NULLABLE_STRING,
            "httpProxyIp" to SettingValueType.NULLABLE_STRING,
            "httpProxyPort" to SettingValueType.INT,
            "isSyncAllProjects" to SettingValueType.BOOLEAN,
            "syncMode" to SettingValueType.NULLABLE_STRING,
            "environmentVariables" to SettingValueType.NULLABLE_STRING,
            "remoteSyncExcludePatterns" to SettingValueType.NULLABLE_STRING,
            "isRemoteSyncExcludePatternsCustomized" to SettingValueType.BOOLEAN,
        )
        val all: List<JuggSettingDefinition> by lazy { listOf(
            JuggSettingDefinition(JuggSettings::compileOnSave, SettingValueType.BOOLEAN, "Compile on save", "Compile detected file changes in IDEA; standalone does not consume this setting."),
            JuggSettingDefinition(JuggSettings::deployOnSave, SettingValueType.BOOLEAN, "Deploy on save", "Persisted save preference; currently no runtime consumes this setting."),
            JuggSettingDefinition(JuggSettings::isConfirmFallbackWhenNoFileChanges, SettingValueType.BOOLEAN, "Confirm fallback when no files changed", "Ask before running a full Gradle build."),
            JuggSettingDefinition(JuggSettings::isConfirmFallbackWhenTooManyChanges, SettingValueType.BOOLEAN, "Confirm fallback when too many changes", "Ask before running a full Gradle build."),
            JuggSettingDefinition(JuggSettings::isAlwaysRestartAppAfterDeployment, SettingValueType.BOOLEAN, "Always restart app after deployment", "Disables hot reload to ensure global state is reinitialized."),
            JuggSettingDefinition(JuggSettings::isAutoFallbackToGradleWhenDeployError, SettingValueType.BOOLEAN, "Auto fallback after deploy failure", "Recover with a full Gradle build."),
            JuggSettingDefinition(JuggSettings::isEmbeddedToApk, SettingValueType.BOOLEAN, "Embed changes into APK", "Supports Android RemoteViews with a slower deploy."),
            JuggSettingDefinition(JuggSettings::isCheckChecksumWhenFileChanges, SettingValueType.BOOLEAN, "Check file checksums", "Check checksums before treating a file as changed."),
            JuggSettingDefinition(JuggSettings::isEnableNativeSandboxDeploy, SettingValueType.BOOLEAN, "Native library hot update", "Deploy changed native libraries without reinstalling the APK."),
            JuggSettingDefinition(JuggSettings::isGradleCompileNoDaemon, SettingValueType.BOOLEAN, "Disable Gradle daemon", "Run full Gradle builds without retaining a daemon."),
            JuggSettingDefinition(JuggSettings::isEnableDirectOverlayDeploy, SettingValueType.BOOLEAN, "Quick deploy", "Skip app startup when direct overlay is available."),
            JuggSettingDefinition(JuggSettings::isUseProjectKotlinCompiler, SettingValueType.BOOLEAN, "Use project Kotlin compiler", "Matches the compiler configured by the project."),
            JuggSettingDefinition(JuggSettings::isEnableBackupClasspath, SettingValueType.BOOLEAN, "Backup classpath", "May improve recovery at the cost of extra storage."),
            JuggSettingDefinition(JuggSettings::isIgnoreWontCompileModules, SettingValueType.BOOLEAN, "Ignore modules excluded from compilation", "Ignore changes in modules that will not be compiled."),
            JuggSettingDefinition(JuggSettings::maxCompileSourceModules, SettingValueType.INT, "Maximum source modules", "Maximum number of source modules before requesting full-build fallback."),
            JuggSettingDefinition(JuggSettings::maxCompileSourceFilePoints, SettingValueType.INT, "Maximum source file points", "Maximum source file points before requesting full-build fallback; Kotlin counts 3, Java counts 2."),
            JuggSettingDefinition(JuggSettings::maxCacheSnapshotsPerProject, SettingValueType.INT, "Maximum cache snapshots per project", "Maximum number of saved compilation cache snapshots per project, including named snapshots."),
            JuggSettingDefinition(JuggSettings::maxCacheSnapshotSizeGiB, SettingValueType.INT, "Maximum cache snapshot size (GiB)", "Maximum logical size in GiB across all saved compilation cache snapshots."),
            JuggSettingDefinition(JuggSettings::cacheBackupOnCompileCommandChange, SettingValueType.STRING, "Back up cache when switching branch or compile command", "Controls whether the IDE backs up the active baseline before a Git branch or compile command switch overwrites it (ask, auto, or never)."),
            JuggSettingDefinition(JuggSettings::isEnableWarmUp, SettingValueType.BOOLEAN, "Compiler warmup", "Warm up compilers after full compilation."),
            JuggSettingDefinition(JuggSettings::isEnableConstRefTasks, SettingValueType.BOOLEAN, "Constant reference analysis", "Analyze references to constants for incremental compilation."),
            JuggSettingDefinition(JuggSettings::serverUrl, SettingValueType.NULLABLE_STRING, "Custom server", "Server URL for remote compilation, issue reporting, updates, and compiler downloads; empty restores automatic selection."),
            JuggSettingDefinition(JuggSettings::serverExpireTimeMill, SettingValueType.LONG, "Server expiration", "Server expiration timestamp in milliseconds: -1 for trusted custom server, 0 for automatic reselection."),
            JuggSettingDefinition(JuggSettings::deviceCompatRecordJson, SettingValueType.STRING, "Device compatibility records", "JSON array of device compatibility deployment records."),
            JuggSettingDefinition(JuggSettings::sliceDeployRecordJson, SettingValueType.STRING, "Slice deployment records", "JSON array of device deployment slice sizes."),
            JuggSettingDefinition(JuggSettings::defaultCompileSettings, SettingValueType.RUN_CONFIGURATION_TEMPLATE, "Default compile settings", "JSON template used when creating run configurations; credentials are redacted in output."),
            JuggSettingDefinition(JuggSettings::isEnableInjectGradleCompile, SettingValueType.BOOLEAN, "isEnableInjectGradleCompile", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::isEnableReadProjectInfoFromGradle, SettingValueType.BOOLEAN, "isEnableReadProjectInfoFromGradle", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::finalIsEnableReadProjectInfoFromGradle, SettingValueType.BOOLEAN, "finalIsEnableReadProjectInfoFromGradle", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::isEnableCompatibleDeploymentMode, SettingValueType.BOOLEAN, "isEnableCompatibleDeploymentMode", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::finalIsEnableCompatibleDeploymentMode, SettingValueType.BOOLEAN, "finalIsEnableCompatibleDeploymentMode", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::minErrorToRecreateCompiler, SettingValueType.INT, "minErrorToRecreateCompiler", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::sourceFileSizeToTriggerDetectRollback, SettingValueType.INT, "sourceFileSizeToTriggerDetectRollback", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::isQuickFallbackToHotFix, SettingValueType.BOOLEAN, "isQuickFallbackToHotFix", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::overlayDeploySplitSize, SettingValueType.INT, "overlayDeploySplitSize", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::overlayDeploySplitSizeFirstSlice, SettingValueType.INT, "overlayDeploySplitSizeFirstSlice", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::isForceEnableBackupClasspath, SettingValueType.BOOLEAN, "isForceEnableBackupClasspath", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::finalIsEnableBackupClasspath, SettingValueType.BOOLEAN, "finalIsEnableBackupClasspath", "Read-only runtime capability or effective setting.", writable = false),
            JuggSettingDefinition(JuggSettings::isCanUseBackupClasspath, SettingValueType.BOOLEAN, "isCanUseBackupClasspath", "Read-only runtime capability or effective setting.", writable = false),
        ) }
        fun find(key: String): JuggSettingDefinition = all.firstOrNull { it.key == key }
            ?: throw IllegalArgumentException("Unknown setting: $key")
    }
}

/** Safe validation details never include the supplied value or credentials. */
class InvalidSettingValue(val key: String, val expectedType: String, val fieldPath: String) :
    IllegalArgumentException("Invalid value at $fieldPath (expected $expectedType).")
