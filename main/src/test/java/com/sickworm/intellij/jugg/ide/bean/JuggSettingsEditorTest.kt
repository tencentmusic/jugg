package com.sickworm.intellij.jugg.ide.bean

import com.sickworm.intellij.jugg.mock.SettingsFileRule
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.sickworm.intellij.jugg.server.protocols.RunConfigurationTemplate
import kotlin.reflect.KMutableProperty0
import kotlin.reflect.KParameter
import kotlin.reflect.KProperty0
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.test.assertFailsWith
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Protects typed editing, confirmation, and atomic shared-setting changes. */
class JuggSettingsEditorTest {
    @get:Rule
    val settingsFileRule = SettingsFileRule()

    @get:Rule val temporary = TemporaryFolder()

    @Test fun `typed edits preserve unrelated fields and reject overflow without writing`() {
        JuggGlobalPathManager.settingsFile.writeText("""{"unknown":{"keep":true}}""")
        val editor = JuggSettingsEditor()
        assertEquals(30, (editor.set("maxCompileSourceModules", "30")["value"] as JsonElement).asInt)
        val before = JuggGlobalPathManager.settingsFile.readText()
        assertFailsWith<IllegalArgumentException> { editor.set("maxCompileSourceModules", "2147483648") }
        assertEquals(before, JuggGlobalPathManager.settingsFile.readText())
        assertTrue(JsonParser.parseString(before).asJsonObject.getAsJsonObject("unknown").get("keep").asBoolean)
    }

    @Test fun `confirmation is required before backup setting or effect changes`() {
        val editor = JuggSettingsEditor()
        val failure = assertFailsWith<SettingConfirmationRequired> {
            editor.set("isEnableBackupClasspath", "true")
        }
        assertEquals("Confirm switch backup classpath", failure.confirmation.title)
        assertFalse(JuggGlobalPathManager.settingsFile.exists())
        editor.set("isEnableBackupClasspath", "true", confirm = true)
        assertTrue(JuggSettings.isEnableBackupClasspath)
        assertEquals(1L, JuggSettings.snapshot().get("backupClasspathRevision").asLong)
        assertEquals(false, editor.set("isEnableBackupClasspath", "true", confirm = true)["changed"])
        assertEquals(1L, JuggSettings.snapshot().get("backupClasspathRevision").asLong)
    }

    @Test fun `list has descriptions while get and set do not`() {
        val editor = JuggSettingsEditor()
        val items = editor.list()["items"] as List<*>
        assertTrue(items.isNotEmpty())
        items.forEach { assertEquals(setOf("key", "value", "description"), (it as Map<*, *>).keys) }
        assertFalse(editor.get("compileOnSave").containsKey("description"))
        assertFalse(editor.set("compileOnSave", "true").containsKey("description"))
    }

    @Test fun `custom server needs trust and commits URL and mode together`() {
        val editor = JuggSettingsEditor()
        val prompt = assertFailsWith<SettingConfirmationRequired> { editor.set("serverUrl", "https://example.com") }
        assertTrue(prompt.confirmation.message.contains("unredacted logs"))
        assertTrue(prompt.confirmation.message.contains("HTTP connections are not encrypted"))
        editor.set("serverUrl", "https://example.com", confirm = true)
        assertEquals("https://example.com", JuggSettings.serverUrl)
        assertEquals(-1L, JuggSettings.serverExpireTimeMill)
        editor.set("serverExpireTimeMill", "0")
        assertFailsWith<SettingConfirmationRequired> { editor.set("serverExpireTimeMill", "-1") }
    }

    @Test fun `malformed storage is preserved and external replacements refresh getters`() {
        val editor = JuggSettingsEditor()
        editor.set("compileOnSave", "false")
        assertFalse(JuggSettings.compileOnSave)
        JuggGlobalPathManager.settingsFile.writeText("""{"compileOnSave":true}""")
        assertTrue(JuggSettings.compileOnSave)
        JuggGlobalPathManager.settingsFile.writeText("{broken")
        assertFailsWith<Exception> { editor.set("compileOnSave", "false") }
        assertEquals("{broken", JuggGlobalPathManager.settingsFile.readText())
    }
    @Test fun `structured settings validate before mutation and redact secrets`() {
        val editor = JuggSettingsEditor()
        val result = editor.set("defaultCompileSettings", """{"remoteSshPassword":"secret-value","environmentVariables":"TOKEN=private"}""")
        assertFalse(result.toString().contains("secret-value"))
        assertFalse(result.toString().contains("TOKEN=private"))
        assertEquals("secret-value", JuggSettings.defaultCompileSettings.remoteSshPassword)
        val before = JuggGlobalPathManager.settingsFile.readText()
        for (raw in listOf("""{"isRemoteCompile":"true"}""", """{"remoteSshPort":2147483648}""",
                """{"templateName":null}""", """{"unknown":true}""", """{"remoteSshPassword":"<redacted>"}""")) {
            assertFailsWith<IllegalArgumentException> { editor.set("defaultCompileSettings", raw) }
            assertEquals(before, JuggGlobalPathManager.settingsFile.readText())
        }
        editor.set("deviceCompatRecordJson", """[{"displayName":"Pixel","applications":["example.app"]}]""")
        editor.set("sliceDeployRecordJson", """[{"displayName":"Pixel","firstSliceSize":1,"sliceSize":2}]""")
        assertFailsWith<IllegalArgumentException> { editor.set("sliceDeployRecordJson", """[{"sliceSize":0}]""") }
        assertFailsWith<IllegalArgumentException> { editor.set("deviceCompatRecordJson", """[{"applications":[false]}]""") }
    }

    @Test fun `read only and scalar validation leave storage unchanged`() {
        val editor = JuggSettingsEditor()
        for ((key, value) in listOf("isEmbeddedToApk" to "1", "compileOnSave" to "TRUE",
                "maxCompileSourceModules" to "0", "maxCompileSourceFilePoints" to "1.2",
                "maxCacheSnapshotsPerProject" to "0", "maxCacheSnapshotSizeGiB" to "-1",
                "cacheBackupOnCompileCommandChange" to "always",
                "serverExpireTimeMill" to "9223372036854775808", "serverExpireTimeMill" to "-2",
                "isForceEnableBackupClasspath" to "true", "compile-on-save" to "true")) {
            assertFailsWith<IllegalArgumentException> { editor.set(key, value) }
            assertFalse(JuggGlobalPathManager.settingsFile.exists())
        }
        assertEquals("ask", JuggSettings.cacheBackupOnCompileCommandChange)
        editor.set("cacheBackupOnCompileCommandChange", "auto")
        assertEquals("auto", JuggSettings.cacheBackupOnCompileCommandChange)
        editor.set("cacheBackupOnCompileCommandChange", "never")
        assertEquals("never", JuggSettings.cacheBackupOnCompileCommandChange)
        editor.reset("cacheBackupOnCompileCommandChange")
        assertEquals("ask", JuggSettings.cacheBackupOnCompileCommandChange)
        assertFailsWith<SettingConfirmationRequired> { editor.set("isEmbeddedToApk", "true", confirm = false) }
        editor.set("isEmbeddedToApk", "true", confirm = true)
        editor.reset("isEmbeddedToApk")
        assertFalse(JuggSettings.isEmbeddedToApk)
    }

    @Test fun `stale transaction cannot overwrite newer server trust decision`() {
        val repository = com.sickworm.intellij.jugg.project.runtime.JsonRuntimeSettingsRepository(
            JuggGlobalPathManager.settingsFile,
            com.sickworm.intellij.jugg.mock.TestGlobal.logger)
        val snapshot = repository.loadStrict()
        JuggSettingsEditor().set("serverUrl", "https://trusted.example", confirm = true)
        assertFailsWith<com.sickworm.intellij.jugg.project.runtime.SettingsChangedException> {
            repository.updateStrict(mapOf("serverUrl" to com.google.gson.JsonPrimitive("https://automatic.example")), snapshot)
        }
        assertEquals("https://trusted.example", JuggSettings.serverUrl)
        assertEquals(-1L, JuggSettings.serverExpireTimeMill)
    }

    @Test fun `IDE renders the same confirmation and cancellation never writes`() {
        val platform = org.mockito.Mockito.mock(com.sickworm.intellij.jugg.platform.IPlatformApi::class.java)
        val previous = runCatching { com.sickworm.intellij.jugg.platform.PlatformApi.impl }.getOrNull()
        com.sickworm.intellij.jugg.platform.PlatformApi.impl = platform
        try {
            val editor = JuggSettingsEditor()
            val failure = assertFailsWith<SettingConfirmationRequired> { editor.set("isEmbeddedToApk", "true") }
            assertFalse(editor.setFromUi("isEmbeddedToApk", "true"))
            org.mockito.Mockito.verify(platform).showDialog(failure.confirmation.title, failure.confirmation.html(), "OK", "Cancel", true)
            assertFalse(JuggGlobalPathManager.settingsFile.exists())
            org.mockito.Mockito.`when`(platform.showDialog(failure.confirmation.title, failure.confirmation.html(), "OK", "Cancel", true)).thenReturn(true)
            assertTrue(editor.setFromUi("isEmbeddedToApk", "true"))
            assertTrue(JuggSettings.isEmbeddedToApk)
        } finally {
            if (previous != null) com.sickworm.intellij.jugg.platform.PlatformApi.impl = previous
        }
    }

    @Test fun `automatic reset retains the previous URL without candidates and rejects malformed JSON`() {
        val chooser = com.sickworm.intellij.jugg.server.JuggServerChooser(com.sickworm.intellij.jugg.mock.TestGlobal.logger)
        val editor = JuggSettingsEditor(chooser)
        editor.set("serverUrl", "https://custom.example", confirm = true)
        chooser.updateServer(emptyList())
        val result = editor.reset("serverUrl")
        assertEquals("https://custom.example", (result["value"] as JsonElement).asString)
        assertEquals("https://custom.example", JuggSettings.serverUrl)
        assertEquals(0L, JuggSettings.serverExpireTimeMill)
        val before = JuggGlobalPathManager.settingsFile.readText()
        assertFailsWith<IllegalArgumentException> { editor.set("defaultCompileSettings", "{templateName:'loose'}") }
        assertEquals(before, JuggGlobalPathManager.settingsFile.readText())
    }

    @Test fun `reset immediately selects an available automatic server and returns its actual URL`() {
        val chooser = com.sickworm.intellij.jugg.server.JuggServerChooser(com.sickworm.intellij.jugg.mock.TestGlobal.logger)
        val editor = JuggSettingsEditor(chooser)
        editor.set("serverUrl", "https://custom.example", confirm = true)
        chooser.updateServer(listOf(com.sickworm.intellij.jugg.server.protocols.ServerRule("https://automatic.example", null)))
        val result = editor.reset("serverUrl")
        assertEquals("https://automatic.example", (result["value"] as JsonElement).asString)
        assertEquals("https://automatic.example", JuggSettings.serverUrl)
        assertTrue(JuggSettings.serverExpireTimeMill > System.currentTimeMillis())
        assertEquals("https://automatic.example", chooser.availableServerUrl)
        assertEquals("https://automatic.example/report_issue", chooser.issueReportDestination.uploadUrl)
        assertFalse(chooser.issueReportDestination.redactLogs)
    }

    @Test fun `default editor reset uses inherited default server rules`() {
        JuggSettings.inheritedServerRulesJson = """[{"url":"https://inherited.example"}]"""
        val editor = JuggSettingsEditor()
        editor.set("serverUrl", "https://custom.example", confirm = true)
        val result = editor.reset("serverUrl")
        assertEquals("https://inherited.example", (result["value"] as JsonElement).asString)
        assertEquals("https://inherited.example", JuggSettings.serverUrl)
        assertTrue(JuggSettings.serverExpireTimeMill > System.currentTimeMillis())
    }

    @Test fun `empty automatic reset persists an explicit null`() {
        val chooser = com.sickworm.intellij.jugg.server.JuggServerChooser(com.sickworm.intellij.jugg.mock.TestGlobal.logger)
        chooser.updateServer(emptyList())
        JuggSettingsEditor(chooser).reset("serverUrl")
        assertTrue(JuggSettings.snapshot().has("serverUrl"))
        assertTrue(JuggSettings.snapshot()["serverUrl"].isJsonNull)
    }

    @Test fun `nullable template fields remain usable by the runtime getter`() {
        JuggSettingsEditor().set("defaultCompileSettings", """{"templateName":"Nullable","remoteSshUser":null}""")
        assertEquals("Nullable", JuggSettings.defaultCompileSettings.templateName)
        assertNull(JuggSettings.defaultCompileSettings.remoteSshUser)
    }

    @Test fun `definition and editor avoid property returnType reflection on Kotlin 2x runtime`() {
        val boolDef = JuggSettingDefinition(
            noReflectMutableProperty("isGradleCompileNoDaemon", { JuggSettings.isGradleCompileNoDaemon }, { JuggSettings.isGradleCompileNoDaemon = it }),
            SettingValueType.BOOLEAN,
            "Disable Gradle daemon",
            "Run full Gradle builds without retaining a daemon.",
        )
        val intDef = JuggSettingDefinition(
            noReflectMutableProperty("maxCompileSourceModules", { JuggSettings.maxCompileSourceModules }, { JuggSettings.maxCompileSourceModules = it }),
            SettingValueType.INT,
            "Maximum source modules",
            "Maximum source modules.",
        )
        val longDef = JuggSettingDefinition(
            noReflectMutableProperty("serverExpireTimeMill", { JuggSettings.serverExpireTimeMill }, { JuggSettings.serverExpireTimeMill = it }),
            SettingValueType.LONG,
            "Server expiration",
            "Server expiration.",
        )
        val stringDef = JuggSettingDefinition(
            noReflectMutableProperty("deviceCompatRecordJson", { JuggSettings.deviceCompatRecordJson }, { JuggSettings.deviceCompatRecordJson = it }),
            SettingValueType.STRING,
            "Device compatibility records",
            "Device compatibility records.",
        )
        val nullableStringDef = JuggSettingDefinition(
            noReflectMutableProperty("serverUrl", { JuggSettings.serverUrl }, { JuggSettings.serverUrl = it }),
            SettingValueType.NULLABLE_STRING,
            "Custom server",
            "Custom server.",
        )
        val templateDef = JuggSettingDefinition(
            noReflectMutableProperty("defaultCompileSettings", { JuggSettings.defaultCompileSettings }, { JuggSettings.defaultCompileSettings = it }),
            SettingValueType.RUN_CONFIGURATION_TEMPLATE,
            "Default compile settings",
            "Default compile settings.",
        )
        val readOnlyDef = JuggSettingDefinition(
            noReflectReadOnlyProperty("isEnableInjectGradleCompile") { JuggSettings.isEnableInjectGradleCompile },
            SettingValueType.BOOLEAN,
            "isEnableInjectGradleCompile",
            "Read-only setting.",
            writable = false,
        )

        assertEquals("kotlin.Boolean", boolDef.expectedType)
        assertEquals("kotlin.Int", intDef.expectedType)
        assertEquals("kotlin.Long", longDef.expectedType)
        assertEquals("kotlin.String", stringDef.expectedType)
        assertEquals("kotlin.String?", nullableStringDef.expectedType)
        assertEquals(RunConfigurationTemplate::class.java.name, templateDef.expectedType)
        assertEquals("kotlin.Boolean", readOnlyDef.expectedType)

        assertEquals(true, boolDef.defaultValue().asBoolean)
        assertEquals(25, intDef.defaultValue().asInt)
        assertEquals(0L, longDef.defaultValue().asLong)
        assertEquals("", stringDef.defaultValue().asString)
        assertTrue(nullableStringDef.defaultValue().isJsonNull)
        assertEquals("Default", templateDef.defaultValue().asJsonObject["templateName"].asString)
        assertEquals(true, readOnlyDef.defaultValue().asBoolean)

        assertEquals(false, boolDef.parse("false").asBoolean)
        assertEquals(42, intDef.parse("42").asInt)
        assertEquals(12345L, longDef.parse("12345").asLong)
        assertEquals("""[{"displayName":"Pixel"}]""", stringDef.parse("""[{"displayName":"Pixel"}]""").asString)
        assertTrue(nullableStringDef.parse("").isJsonNull)
        assertEquals("https://example.com", nullableStringDef.parse("https://example.com").asString)
        assertEquals("Custom", templateDef.parse("""{"templateName":"Custom"}""").asJsonObject["templateName"].asString)

        val invalidBool = assertFailsWith<InvalidSettingValue> { boolDef.parse("not-a-bool") }
        assertEquals("kotlin.Boolean", invalidBool.expectedType)
        val invalidNullableUrl = assertFailsWith<InvalidSettingValue> { nullableStringDef.parse("ftp://invalid") }
        assertEquals("kotlin.String?", invalidNullableUrl.expectedType)

        val populatedSnapshot = JsonObject().apply {
            add("isGradleCompileNoDaemon", JsonPrimitive(false))
            add("maxCompileSourceModules", JsonPrimitive(12))
            add("serverExpireTimeMill", JsonPrimitive(99L))
            add("deviceCompatRecordJson", JsonPrimitive("""[{"displayName":"Pixel"}]"""))
            add("serverUrl", JsonPrimitive("https://example.com"))
            add("defaultCompileSettingsJson", JsonPrimitive("""{"templateName":"Persisted"}"""))
        }
        assertEquals(false, boolDef.value(populatedSnapshot).asBoolean)
        assertEquals(12, intDef.value(populatedSnapshot).asInt)
        assertEquals(99L, longDef.value(populatedSnapshot).asLong)
        assertEquals("""[{"displayName":"Pixel"}]""", stringDef.value(populatedSnapshot).asString)
        assertEquals("https://example.com", nullableStringDef.value(populatedSnapshot).asString)
        assertEquals("Persisted", templateDef.value(populatedSnapshot).asJsonObject["templateName"].asString)
        assertEquals(true, readOnlyDef.value(populatedSnapshot).asBoolean)

        val editor = JuggSettingsEditor()
        val setResult = editor.set("isGradleCompileNoDaemon", "false")
        assertEquals(true, setResult["changed"])
        assertEquals(false, (setResult["value"] as JsonElement).asBoolean)
        assertEquals(false, (editor.get("isGradleCompileNoDaemon")["value"] as JsonElement).asBoolean)
        assertFalse(JuggSettings.isGradleCompileNoDaemon)

        val editInvalid = assertFailsWith<InvalidSettingValue> { editor.set("isGradleCompileNoDaemon", "1") }
        assertEquals("kotlin.Boolean", editInvalid.expectedType)

        val resetResult = editor.reset("isGradleCompileNoDaemon")
        assertEquals(true, resetResult["changed"])
        assertEquals(true, (resetResult["value"] as JsonElement).asBoolean)
        assertTrue(JuggSettings.isGradleCompileNoDaemon)

        val templateResult = editor.set(
            "defaultCompileSettings",
            """{"templateName":"NoReflect","remoteSshPassword":"secret"}""",
        )
        assertEquals(true, templateResult["changed"])
        assertEquals(JuggSettingDefinition.REDACTED, (templateResult["value"] as JsonElement).asJsonObject["remoteSshPassword"].asString)
        assertEquals(
            JuggSettingDefinition.REDACTED,
            (editor.get("defaultCompileSettings")["value"] as JsonElement).asJsonObject["remoteSshPassword"].asString,
        )

        val listed = editor.list()["items"] as List<*>
        assertEquals(JuggSettingDefinition.all.size, listed.size)
    }

    @Test fun `compiled settings definitions and editor bytecode has no kotlin-reflect runtime calls`() {
        val packagePath = "com/sickworm/intellij/jugg/ide/bean"
        val targetPrefixes = setOf("JuggSettingDefinition", "JuggSettingsEditor", "SettingValueType")
        val codeLocation = java.io.File(JuggSettingDefinition::class.java.protectionDomain.codeSource.location.toURI())
        val classStreams = linkedMapOf<String, ByteArray>()
        if (codeLocation.isDirectory) {
            val packageDir = java.io.File(codeLocation, packagePath)
            packageDir.listFiles()
                .orEmpty()
                .filter { file ->
                    file.isFile && file.name.endsWith(".class") &&
                        targetPrefixes.any { prefix -> file.name == "$prefix.class" || file.name.startsWith("$prefix$") }
                }
                .sortedBy { it.name }
                .forEach { file -> classStreams[file.name] = file.readBytes() }
        } else {
            java.util.jar.JarFile(codeLocation).use { jar ->
                jar.entries().asSequence()
                    .filter { entry ->
                        !entry.isDirectory && entry.name.startsWith("$packagePath/") && entry.name.endsWith(".class") &&
                            targetPrefixes.any { prefix ->
                                val simpleName = entry.name.removePrefix("$packagePath/")
                                simpleName == "$prefix.class" || simpleName.startsWith("$prefix$")
                            }
                    }
                    .sortedBy { it.name }
                    .forEach { entry ->
                        classStreams[entry.name.removePrefix("$packagePath/")] = jar.getInputStream(entry).use { it.readBytes() }
                    }
            }
        }

        assertTrue("Expected JuggSettingDefinition.class to be scanned", classStreams.containsKey("JuggSettingDefinition.class"))
        assertTrue("Expected JuggSettingDefinition\$Companion.class to be scanned", classStreams.containsKey("JuggSettingDefinition\$Companion.class"))
        assertTrue("Expected JuggSettingsEditor.class to be scanned", classStreams.containsKey("JuggSettingsEditor.class"))

        val forbiddenCalls = mutableListOf<String>()
        val forbiddenReflectMethods = setOf("getReturnType", "getGetter", "getSetter", "getVisibility", "call", "callBy")
        classStreams.forEach { (className, bytes) ->
            com.sickworm.intellij.jugg.org.objectweb.asm.ClassReader(bytes).accept(
                object : com.sickworm.intellij.jugg.org.objectweb.asm.ClassVisitor(
                    com.sickworm.intellij.jugg.org.objectweb.asm.Opcodes.ASM9,
                ) {
                    override fun visitMethod(
                        access: Int,
                        name: String?,
                        descriptor: String?,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): com.sickworm.intellij.jugg.org.objectweb.asm.MethodVisitor {
                        return object : com.sickworm.intellij.jugg.org.objectweb.asm.MethodVisitor(
                            com.sickworm.intellij.jugg.org.objectweb.asm.Opcodes.ASM9,
                        ) {
                            override fun visitMethodInsn(
                                opcode: Int,
                                owner: String,
                                methodName: String,
                                methodDescriptor: String,
                                isInterface: Boolean,
                            ) {
                                if (owner.startsWith("kotlin/reflect/full/") ||
                                    owner.startsWith("kotlin/reflect/jvm/") ||
                                    (owner.startsWith("kotlin/reflect/") && methodName in forbiddenReflectMethods)
                                ) {
                                    forbiddenCalls += "$className->$owner.$methodName$methodDescriptor"
                                }
                            }
                        }
                    }
                },
                0,
            )
        }
        assertEquals(
            "JuggSettingDefinition and JuggSettingsEditor must not invoke kotlin-reflect at runtime",
            emptyList<String>(),
            forbiddenCalls,
        )
    }

    @Test fun `all setting definitions and template field types match actual Kotlin property types`() {
        val definitions = JuggSettingDefinition.all
        assertTrue(definitions.isNotEmpty())
        assertEquals(definitions.size, definitions.map { it.key }.toSet().size)
        definitions.forEach { definition ->
            val actualType = definition.property.returnType
            val expectedClassifier = when (definition.valueType) {
                SettingValueType.BOOLEAN -> Boolean::class
                SettingValueType.INT -> Int::class
                SettingValueType.LONG -> Long::class
                SettingValueType.STRING, SettingValueType.NULLABLE_STRING -> String::class
                SettingValueType.RUN_CONFIGURATION_TEMPLATE -> RunConfigurationTemplate::class
            }
            assertEquals(
                "Setting ${definition.key} declared valueType classifier must match actual property returnType",
                expectedClassifier,
                actualType.classifier,
            )
            assertEquals(
                "Setting ${definition.key} declared expectedType must match actual property returnType",
                actualType.toString().removeSuffix("!"),
                definition.expectedType,
            )
            assertEquals(
                "Setting ${definition.key} declared nullability must match actual property returnType",
                actualType.isMarkedNullable,
                definition.valueType.nullable,
            )
        }

        val actualTemplateProperties = RunConfigurationTemplate::class.memberProperties.associateBy { it.name }
        assertEquals(
            "TEMPLATE_FIELD_TYPES keys must match RunConfigurationTemplate properties",
            actualTemplateProperties.keys,
            JuggSettingDefinition.TEMPLATE_FIELD_TYPES.keys,
        )
        actualTemplateProperties.forEach { (name, property) ->
            val declared = requireNotNull(JuggSettingDefinition.TEMPLATE_FIELD_TYPES[name])
            assertEquals("Template field $name expectedType mismatch", property.returnType.toString(), declared.expectedType)
            assertEquals("Template field $name nullability mismatch", property.returnType.isMarkedNullable, declared.nullable)
        }
    }

    private fun <T> noReflectMutableProperty(
        propertyName: String,
        reader: () -> T,
        writer: (T) -> Unit,
    ): KMutableProperty0<T> = object : KMutableProperty0<T> {
        override val name: String = propertyName
        override fun get(): T = reader()
        override fun set(value: T) = writer(value)
        override fun invoke(): T = get()
        override val returnType: KType get() = throw NoSuchFieldException(name)
        override val getter: KProperty0.Getter<T> get() = throw AssertionError("Unexpected kotlin-reflect access: getter")
        override val setter: KMutableProperty0.Setter<T> get() = throw AssertionError("Unexpected kotlin-reflect access: setter")
        override fun getDelegate(): Any? = throw AssertionError("Unexpected kotlin-reflect access: getDelegate")
        override val isConst: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isConst")
        override val isLateinit: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isLateinit")
        override val annotations: List<Annotation> get() = throw AssertionError("Unexpected kotlin-reflect access: annotations")
        override val isAbstract: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isAbstract")
        override val isFinal: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isFinal")
        override val isOpen: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isOpen")
        override val isSuspend: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isSuspend")
        override val parameters: List<KParameter> get() = throw AssertionError("Unexpected kotlin-reflect access: parameters")
        override val typeParameters: List<KTypeParameter> get() = throw AssertionError("Unexpected kotlin-reflect access: typeParameters")
        override val visibility: KVisibility? get() = throw AssertionError("Unexpected kotlin-reflect access: visibility")
        override fun call(vararg args: Any?): T = throw AssertionError("Unexpected kotlin-reflect access: call")
        override fun callBy(args: Map<KParameter, Any?>): T = throw AssertionError("Unexpected kotlin-reflect access: callBy")
    }

    private fun <T> noReflectReadOnlyProperty(
        propertyName: String,
        reader: () -> T,
    ): KProperty0<T> = object : KProperty0<T> {
        override val name: String = propertyName
        override fun get(): T = reader()
        override fun invoke(): T = get()
        override val returnType: KType get() = throw NoSuchFieldException(name)
        override val getter: KProperty0.Getter<T> get() = throw AssertionError("Unexpected kotlin-reflect access: getter")
        override fun getDelegate(): Any? = throw AssertionError("Unexpected kotlin-reflect access: getDelegate")
        override val isConst: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isConst")
        override val isLateinit: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isLateinit")
        override val annotations: List<Annotation> get() = throw AssertionError("Unexpected kotlin-reflect access: annotations")
        override val isAbstract: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isAbstract")
        override val isFinal: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isFinal")
        override val isOpen: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isOpen")
        override val isSuspend: Boolean get() = throw AssertionError("Unexpected kotlin-reflect access: isSuspend")
        override val parameters: List<KParameter> get() = throw AssertionError("Unexpected kotlin-reflect access: parameters")
        override val typeParameters: List<KTypeParameter> get() = throw AssertionError("Unexpected kotlin-reflect access: typeParameters")
        override val visibility: KVisibility? get() = throw AssertionError("Unexpected kotlin-reflect access: visibility")
        override fun call(vararg args: Any?): T = throw AssertionError("Unexpected kotlin-reflect access: call")
        override fun callBy(args: Map<KParameter, Any?>): T = throw AssertionError("Unexpected kotlin-reflect access: callBy")
    }

}
