package com.sickworm.intellij.jugg.ide.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.ide.bean.JuggSettingDefinition
import com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor
import com.sickworm.intellij.jugg.ide.bean.SettingValueType
import com.sickworm.intellij.jugg.server.protocols.ProjectCustomConfig
import kotlin.reflect.KMutableProperty0

/** Applies each project default-settings version once without changing global setting storage. */
class ProjectDefaultSettingsApplier(private val project: Project, private val logger: Logger) {
    fun apply(config: ProjectCustomConfig): Boolean {
        val version = config.defaultSettingsVersion ?: return false
        val settings = config.defaultSettings ?: return false
        val properties = PropertiesComponent.getInstance(project)
        if (properties.getValue(VERSION_KEY)?.toIntOrNull() == version) return false
        applySettings(settings)
        properties.setValue(VERSION_KEY, version.toString())
        logger.debug("Applied project default settings version $version")
        return true
    }

    private fun applySettings(settings: Map<String, Any?>) {
        // Reuse explicit JuggSettingDefinition metadata and KMutableProperty0.set() to avoid kotlin-reflect
        // (memberProperties / returnType / setter.call), which fails across Kotlin 1.9/2.x host runtimes.
        val definitions = JuggSettingDefinition.all
            .filter { it.writable && it.property is KMutableProperty0<*> }
            .associateBy { it.key }
        settings.forEach { (key, value) ->
            val definition = definitions[key]
            if (definition == null) {
                logger.debug("Failed to apply project default setting $key: writable property not found")
                return@forEach
            }
            val converted = convertValue(definition.valueType, value)
            if (converted === INVALID_VALUE) {
                logger.debug("Failed to apply project default setting $key: incompatible value type")
                return@forEach
            }
            try {
                if (key in setOf("isEnableBackupClasspath", "deviceCompatRecordJson", "isEnableNativeSandboxDeploy")) {
                    JuggSettingsEditor().set(key, converted.toString(), confirm = true)
                } else {
                    @Suppress("UNCHECKED_CAST")
                    (definition.property as KMutableProperty0<Any?>).set(converted)
                }
                logger.debug("Applied project default setting $key")
            } catch (e: Exception) {
                logger.debug("Failed to apply project default setting $key", e)
                throw e
            }
        }
    }

    private fun convertValue(valueType: SettingValueType, value: Any?): Any? {
        if (value == null) return INVALID_VALUE
        val number = when (value) {
            is Double, is Float, is Long, is Int, is Short, is Byte -> value as Number
            else -> null
        }
        val double = number?.toDouble()
        return when (valueType) {
            SettingValueType.BOOLEAN -> value as? Boolean ?: INVALID_VALUE
            SettingValueType.STRING, SettingValueType.NULLABLE_STRING -> value as? String ?: INVALID_VALUE
            SettingValueType.INT -> if (double != null && double.isFinite() && double % 1.0 == 0.0 &&
                double >= Int.MIN_VALUE && double <= Int.MAX_VALUE) double.toInt() else INVALID_VALUE
            SettingValueType.LONG -> if (number is Long) number else if (double != null && double.isFinite() &&
                double % 1.0 == 0.0 && double >= -9_007_199_254_740_992.0 &&
                double <= 9_007_199_254_740_992.0
            ) double.toLong() else INVALID_VALUE
            SettingValueType.RUN_CONFIGURATION_TEMPLATE -> INVALID_VALUE
        }
    }

    companion object {
        private const val VERSION_KEY = "jugg.defaultSettingsVersion"
        private val INVALID_VALUE = Any()
    }
}
