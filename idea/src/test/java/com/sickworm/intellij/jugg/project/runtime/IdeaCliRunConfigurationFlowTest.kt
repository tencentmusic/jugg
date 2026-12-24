package com.sickworm.intellij.jugg.project.runtime

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.RunConfiguration
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.deploy.run.SuggestRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggRunConfigurationOptions
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.ide.logic.toCompileOptions
import com.sickworm.intellij.jugg.ide.logic.toRunConfigurationTemplate
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.Variant
import com.sickworm.intellij.jugg.server.protocols.RunConfigurationTemplate
import com.sickworm.intellij.jugg.server.toRunConfigurationTemplate
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File

/** Verifies IDEA run configurations synchronize with the shared CLI configuration collection. */
class IdeaCliRunConfigurationFlowTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @get:Rule
    val settingsFileRule = com.sickworm.intellij.jugg.mock.SettingsFileRule()

    @Test
    fun `new project suggestion inherits saved remote settings in idea and shared profile`() {
        val fixture = fixture("remote_suggestion", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val template = remoteTemplate()
        JuggSettings.defaultCompileSettings = template
        JuggSettings.reload()
        val options = ideaOptions("", "")
        val created = juggSettings("jugg:app", options)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>()))
            .thenReturn(created)

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"))))

        assertEquals(template.copy(compileCommand = options.compileCommand, outputApkName = options.outputApkName),
            options.toRunConfigurationTemplate())
        assertEquals("./gradlew :app:assembleDebug", options.compileCommand)
        assertEquals("app/build/outputs/apk/debug/*.apk", options.outputApkName)
        assertEquals(template, fixture.store.loadCurrent()!!.toCompileOptions(fixture.pathManager).toRunConfigurationTemplate())
    }

    @Test
    fun `project info fallback inherits remote settings while keeping its own build target`() {
        val fixture = fixture("remote_fallback", includePaid = false)
        JuggSettings.defaultCompileSettings = remoteTemplate()
        val options = ideaOptions("", "")
        val created = juggSettings("app debug", options)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>()))
            .thenReturn(created)

        assertTrue(fixture.manager.ensureFallbackConfiguration())

        val stored = fixture.store.loadCurrent()!!
        assertTrue(options.isRemoteCompile)
        assertEquals("builder", options.remoteSshUser)
        assertEquals("./gradlew :app:assembleDebug", options.compileCommand)
        assertEquals(options.compileCommand, stored.compileCommand)
        assertTrue(stored.isRemoteCompile)
        assertEquals(options.remoteSshPassword, stored.remoteSshPassword)
        assertEquals(options.remoteSyncPath, stored.remoteSyncPath)
    }

    @Test
    fun `saved remote defaults do not replace an existing local configuration`() {
        val fixture = fixture("existing_local", includePaid = false)
        JuggSettings.defaultCompileSettings = remoteTemplate()
        val options = ideaOptions("./gradlew :app:assembleDebug", "custom.apk").apply {
            environmentVariables = "CHANNEL=local"
        }
        val existing = juggSettings("local", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(existing))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(existing)

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"))))
        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "debug")))

        assertFalse(options.isRemoteCompile)
        assertEquals("CHANNEL=local", options.environmentVariables)
        assertEquals("custom.apk", options.outputApkName)
        assertFalse(fixture.store.loadCurrent()!!.isRemoteCompile)
        assertEquals("CHANNEL=local", fixture.store.loadCurrent()!!.environmentVariables)
    }

    @Test
    fun `idea import keeps stable id across rename and selected jugg configuration updates pointer`() {
        val fixture = fixture("idea_import")
        val options = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val settings = juggSettings("old name", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java)).thenReturn(listOf(settings))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(settings)

        assertTrue(fixture.manager.ensureConfiguration())
        val first = fixture.store.loadCurrent()!!
        whenever(settings.name).thenReturn("new name")
        assertTrue(fixture.manager.ensureConfiguration())
        val renamed = fixture.store.loadCurrent()!!

        assertTrue(options.cliRunConfigurationId!!.isNotBlank())
        assertEquals(first.id, renamed.id)
        assertEquals("new name", renamed.name)
        assertEquals("idea", renamed.generatedBy)
    }

    @Test
    fun `startup refreshes an existing selected profile from idea state`() {
        val fixture = fixture("startup_refresh")
        val options = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val settings = juggSettings("jugg:app_local", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(settings))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(settings)
        assertTrue(fixture.manager.ensureConfiguration())

        options.isRemoteCompile = true
        whenever(settings.name).thenReturn("jugg:app")

        assertTrue(fixture.manager.ensureConfiguration())
        val current = fixture.store.loadCurrent()!!
        assertEquals("jugg:app", current.name)
        assertTrue(current.isRemoteCompile)
    }

    @Test
    fun `default configuration preserves exact Gradle path when project directory differs`() {
        val projectDir = temporaryFolder.newFolder("mapped_gradle_path")
        val moduleDir = File(projectDir, "androidApp")
        val module = ModuleInfo.virtualModule.copy(
            name = "zxphone5.0",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = moduleDir,
            buildVariant = "debug",
            variants = listOf(Variant("debug", null)),
            buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, "debug", buildDirRelativePath = ""),
        )
        val fixture = fixture(
            "mapped_gradle_path_store",
            suppliedProjectInfo = JuggProjectInfo(mapOf(module.name to module), agpR8Classpath = null),
        )
        val options = ideaOptions("", "")
        val settings = juggSettings("zxphone5.0 debug", options)
        whenever(
            fixture.runManager.createConfiguration(
                org.mockito.kotlin.any<String>(),
                org.mockito.kotlin.any<ConfigurationFactory>(),
            ),
        )
            .thenReturn(settings)

        assertTrue(
            fixture.manager.ensureConfiguration(
                listOf(
                    SuggestRunConfiguration(
                        moduleName = "zxphone5.0",
                        compileCommand = "./gradlew :zxphone5.0:assembleDebug",
                        outputApkPath = "androidApp/build/outputs/apk/debug/*.apk",
                        variantName = "debug",
                    ),
                ),
            ),
        )

        assertEquals("./gradlew :zxphone5.0:assembleDebug", options.compileCommand)
        assertEquals("androidApp/build/outputs/apk/debug/*.apk", options.outputApkName)
    }

    @Test
    fun `successful gradle build updates actual task and apk output of current configuration`() {
        val fixture = fixture("gradle_success")
        val options = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val settings = juggSettings("app debug", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java)).thenReturn(listOf(settings))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(settings)
        assertTrue(fixture.manager.ensureConfiguration())
        val originalId = fixture.store.loadCurrent()!!.id

        fixture.manager.updateAfterSuccessfulGradleBuild(compileOptions(fixture.pathManager, ":paid:assemblePaidRelease", "paid/build/outputs/apk/paid/release/*.apk"))
        val updated = fixture.store.loadCurrent()!!

        assertEquals(originalId, updated.id)
        assertEquals("./gradlew :paid:assemblePaidRelease", updated.compileCommand)
        assertEquals("paid/build/outputs/apk/paid/release/*.apk", updated.outputApkName)
        assertEquals("paid", updated.moduleName)
        assertEquals("paidRelease", updated.variant)
        assertNotEquals(0L, updated.generatedAt)
    }

    @Test
    fun `stale selection event does not replace latest current pointer`() {
        val fixture = fixture("stale_selection")
        val firstOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val secondOptions = ideaOptions("./gradlew :paid:assemblePaidRelease", "paid/build/outputs/apk/paid/release/*.apk")
        val first = juggSettings("app debug", firstOptions)
        val second = juggSettings("paid release", secondOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java)).thenReturn(listOf(first, second))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(second)
        assertTrue(fixture.manager.ensureConfiguration())
        val expectedId = fixture.store.loadCurrent()!!.id

        fixture.manager.onRunConfigurationSelected(first)

        assertEquals(expectedId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation creates and selects matching jugg configuration`() {
        val fixture = fixture("active_variant", appVariant = "release", includePaid = false)
        val debug = juggSettings("app debug", ideaOptions("./gradlew :app:assembleDebug", "custom-debug.apk"))
        val releaseOptions = ideaOptions("", "")
        val release = juggSettings("app release", releaseOptions)
        val factory = debug.configuration.factory!!
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java)).thenReturn(listOf(debug))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)
        whenever(fixture.runManager.createConfiguration("jugg:app", factory)).thenReturn(release)

        val configurations = fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "release")))

        assertTrue(configurations.any { it.moduleName == "app" && it.variant == "release" })
        assertEquals("./gradlew :app:assembleRelease", releaseOptions.compileCommand)
        verify(fixture.runManager).addConfiguration(release)
        verify(fixture.runManager).selectedConfiguration = release
        assertEquals(releaseOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant suggestion switches root app when duplicate module merge keeps stale variant`() {
        val fixture = fixture("duplicate_app_module", appVariant = "devDebug", includePaid = false)
        val debug = juggSettings("jugg:app", ideaOptions("./gradlew :app:assembleDevDebug", "app/build/outputs/apk/dev/debug/*.apk"))
        val releaseOptions = ideaOptions("", "")
        val release = juggSettings("app devRelease", releaseOptions)
        val factory = debug.configuration.factory!!
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)
        whenever(fixture.runManager.createConfiguration("jugg:app:devRelease", factory)).thenReturn(release)
        val includedStaging = juggSettings("SMCommon.app prodStaging", ideaOptions("", ""))
        whenever(fixture.runManager.createConfiguration("jugg:SMCommon.app", factory))
            .thenReturn(includedStaging)

        fixture.manager.reconcileActiveBuildVariants(
            listOf(
                suggestion("app", "devRelease"),
                suggestion("SMCommon.app", "prodStaging"),
            ),
        )

        assertEquals("./gradlew :app:assembleDevRelease", releaseOptions.compileCommand)
        verify(fixture.runManager).selectedConfiguration = release
        assertEquals(releaseOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation normalizes uppercase flavor names from Android model`() {
        val fixture = fixture("uppercase_flavor", appVariant = "bux1V71Debug", includePaid = false)
        val current = juggSettings(
            "app bux1V71Debug",
            ideaOptions("./gradlew :app:assembleBux1V71Debug", "app/build/outputs/apk/bux1V71/debug/*.apk"),
        )
        val activeOptions = ideaOptions("", "")
        val active = juggSettings("app cuxCommonDebug", activeOptions)
        val factory = current.configuration.factory!!
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(current))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(current)
        whenever(fixture.runManager.createConfiguration("jugg:app", factory)).thenReturn(active)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "CuxCommonDebug")))

        assertEquals("./gradlew :app:assembleCuxCommonDebug", activeOptions.compileCommand)
        verify(fixture.runManager).selectedConfiguration = active
    }

    @Test
    fun `active variant suggestion uses full path for included build app`() {
        val fixture = fixture("included_app_module", appVariant = "devDebug", includePaid = false)
        val debug = juggSettings(
            "jugg:SMCommon.app",
            ideaOptions("./gradlew :SMCommon:app:assembleDevDebug", "SMCommon/app/build/outputs/apk/dev/debug/*.apk"),
        )
        val stagingOptions = ideaOptions("", "")
        val staging = juggSettings("SMCommon.app prodStaging", stagingOptions)
        val factory = debug.configuration.factory!!
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)
        whenever(fixture.runManager.createConfiguration("jugg:SMCommon.app:prodStaging", factory)).thenReturn(staging)
        val rootRelease = juggSettings("app devRelease", ideaOptions("", ""))
        whenever(fixture.runManager.createConfiguration("jugg:app", factory)).thenReturn(rootRelease)

        fixture.manager.reconcileActiveBuildVariants(
            listOf(
                suggestion("app", "devRelease"),
                suggestion("SMCommon.app", "prodStaging"),
            ),
        )

        assertEquals("./gradlew :SMCommon:app:assembleProdStaging", stagingOptions.compileCommand)
        verify(fixture.runManager).selectedConfiguration = staging
    }

    @Test
    fun `active variant reconciliation keeps selection when suggestions conflict for the same path`() {
        val fixture = fixture("ambiguous_suggestion", appVariant = "debug", includePaid = false)
        val debugOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val debug = juggSettings("app debug", debugOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)
        val suggested = juggSettings("suggested", ideaOptions("", ""))
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>()))
            .thenReturn(suggested)

        fixture.manager.reconcileActiveBuildVariants(
            listOf(
                suggestion("app", "release"),
                suggestion("app", "qaDebug"),
            ),
        )

        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(debugOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation reuses one exact legacy target`() {
        val fixture = fixture("legacy_target", appVariant = "devDebug", includePaid = false)
        val debug = juggSettings(
            "jugg:app",
            ideaOptions("./gradlew :app:assembleDevDebug", "app/build/outputs/apk/dev/debug/*.apk"),
        )
        val releaseSuggestion = suggestion("app", "devRelease")
        val release = juggSettings(
            "jugg:app:devRelease",
            ideaOptions(releaseSuggestion.compileCommand, releaseSuggestion.outputApkPath),
        )
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug, release))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)

        fixture.manager.reconcileActiveBuildVariants(listOf(releaseSuggestion))

        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            org.mockito.kotlin.any<String>(),
            org.mockito.kotlin.any<ConfigurationFactory>(),
        )
        verify(fixture.runManager).selectedConfiguration = release
    }

    @Test
    fun `active variant reconciliation keeps selection when stable id belongs to a custom target`() {
        val fixture = fixture("stable_id_collision", appVariant = "release", includePaid = false)
        val debugOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val debug = juggSettings("app debug", debugOptions)
        val releaseSuggestion = suggestion("app", "release")
        val expected = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = ":app",
            moduleName = "app",
            variant = "release",
            outputApkName = releaseSuggestion.outputApkPath,
        )
        val customOptions = ideaOptions("./gradlew :app:deployRelease", "artifacts/custom-release.apk").apply {
            cliRunConfigurationId = expected.id
        }
        val custom = juggSettings("custom release", customOptions)
        val legacy = juggSettings(
            "legacy release",
            ideaOptions(releaseSuggestion.compileCommand, releaseSuggestion.outputApkPath),
        )
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug, custom, legacy))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)

        fixture.manager.reconcileActiveBuildVariants(listOf(releaseSuggestion))

        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(debugOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation keeps selected custom command when it still encodes the active variant`() {
        val fixture = fixture("keep_custom_deploy", appVariant = "debug", includePaid = false)
        val assemble = juggSettings("jugg:app", ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk"))
        val deployOptions = ideaOptions("gradlew.bat :app:deployDebug --stacktrace", "app/build/deploy/*_arm64.apk")
        val deploy = juggSettings("jugg:musicApp", deployOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(assemble, deploy))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(deploy)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "debug")))

        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            org.mockito.kotlin.any<String>(),
            org.mockito.kotlin.any<ConfigurationFactory>(),
        )
        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(deployOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
        assertEquals("gradlew.bat :app:deployDebug --stacktrace", deployOptions.compileCommand)
    }

    @Test
    fun `active variant reconciliation keeps selected custom command when its suffix resembles another variant`() {
        val fixture = fixture("keep_custom_suffix", appVariant = "release", includePaid = false)
        val customOptions = ideaOptions("./gradlew :app:uploadDebug", "artifacts/custom.apk")
        val custom = juggSettings("custom debug", customOptions)
        val release = juggSettings("app release", ideaOptions("./gradlew :app:assembleRelease", "app/build/outputs/apk/release/*.apk"))
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(custom, release))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(custom)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "release")))

        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(customOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation keeps selected assemble command with custom arguments`() {
        val fixture = fixture("keep_custom_arguments", appVariant = "release", includePaid = false)
        val customOptions = ideaOptions("./gradlew :app:assembleDebug --offline", "app/build/outputs/apk/debug/*.apk")
        val custom = juggSettings("custom debug", customOptions)
        val release = juggSettings("app release", ideaOptions("./gradlew :app:assembleRelease", "app/build/outputs/apk/release/*.apk"))
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(custom, release))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(custom)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "release")))

        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(customOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation does not select a custom configuration as the active target`() {
        val fixture = fixture("keep_when_target_is_custom", appVariant = "release", includePaid = false)
        val debugOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val debug = juggSettings("app debug", debugOptions)
        val customRelease = juggSettings("custom release", ideaOptions("./gradlew :app:deployRelease", "artifacts/custom-release.apk"))
        val createdOptions = ideaOptions("", "")
        val created = juggSettings("app release", createdOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug, customRelease))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)

        val configurations = fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "release")))

        assertEquals("./gradlew :app:assembleRelease", createdOptions.compileCommand)
        assertTrue(configurations.any {
            it.moduleName == "app" && it.variant == "release" && it.compileCommand == "./gradlew :app:assembleRelease"
        })
        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(debugOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation preserves an existing matching profile`() {
        val fixture = fixture("existing_active_variant", appVariant = "release", includePaid = false)
        val options = ideaOptions("./gradlew :app:assembleRelease", "custom-release.apk")
        options.environmentVariables = "CHANNEL=internal"
        val release = juggSettings("custom release", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java)).thenReturn(listOf(release))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(release)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "release")))

        assertEquals("custom-release.apk", options.outputApkName)
        assertEquals("CHANNEL=internal", options.environmentVariables)
        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(org.mockito.kotlin.any<String>(), org.mockito.kotlin.any<ConfigurationFactory>())
    }

    @Test
    fun `active variant reconciliation does not replace a non jugg selection`() {
        val fixture = fixture("non_jugg_selection", appVariant = "release", includePaid = false)
        val debug = juggSettings("app debug", ideaOptions("./gradlew :app:assembleDebug", "debug.apk"))
        val release = juggSettings("app release", ideaOptions("", ""))
        val other = mock<RunnerAndConfigurationSettings>()
        whenever(other.configuration).thenReturn(mock<RunConfiguration>())
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java)).thenReturn(listOf(debug))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(other)
        whenever(fixture.runManager.createConfiguration("jugg:app", debug.configuration.factory!!)).thenReturn(release)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "release")))

        verify(fixture.runManager).addConfiguration(release)
        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(null, fixture.store.loadCurrent())
    }

    @Test
    fun `startup creates a suggestion configuration when project info has no application module`() {
        val fixture = fixture("suggestion_without_application", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val createdOptions = ideaOptions("", "")
        val created = juggSettings("app debug", createdOptions)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"))))

        verify(fixture.runManager).createConfiguration(eq("jugg:app"), any<ConfigurationFactory>())
        verify(fixture.runManager).addConfiguration(created)
        verify(fixture.runManager).selectedConfiguration = created
        val stored = fixture.store.loadCurrent()!!
        assertEquals("jugg:app", stored.name)
        assertEquals("app", stored.moduleName)
        assertEquals("debug", stored.variant)
        assertEquals("./gradlew :app:assembleDebug", stored.compileCommand)
        assertEquals("app/build/outputs/apk/debug/*.apk", stored.outputApkName)
        assertEquals(stored.id, createdOptions.cliRunConfigurationId)
    }

    @Test
    fun `existing jugg configuration stays usable when project info has no application module`() {
        val fixture = fixture("existing_without_application", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val options = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val settings = juggSettings("jugg:app:debug", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(settings))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(settings)

        assertTrue(fixture.manager.ensureConfiguration())

        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            any<String>(),
            any<ConfigurationFactory>(),
        )
        val stored = fixture.store.loadCurrent()!!
        assertEquals(options.cliRunConfigurationId, stored.id)
        assertEquals("app", stored.moduleName)
        assertEquals("debug", stored.variant)
    }

    @Test
    fun `unresolvable configuration is skipped while other configurations are imported`() {
        val fixture = fixture("partial_import", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val goodOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val good = juggSettings("jugg:app:debug", goodOptions)
        val customOptions = ideaOptions("./gradlew customTask --stacktrace", "artifacts/custom.apk")
        val custom = juggSettings("custom task", customOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(good, custom))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(good)

        assertTrue(fixture.manager.ensureConfiguration())

        assertNotNull(fixture.store.load(goodOptions.cliRunConfigurationId!!))
        assertNull(fixture.store.load(customOptions.cliRunConfigurationId!!))
        assertEquals(goodOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `duplicate suggestions for the same gradle task create a single configuration`() {
        val fixture = fixture("duplicate_suggestions", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val created = juggSettings("app debug", ideaOptions("", ""))
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)
        val duplicate = suggestion("app", "debug").copy(outputApkPath = "app/build/intermediates/apk/debug/*.apk")

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"), duplicate)))

        verify(fixture.runManager, org.mockito.kotlin.times(1)).createConfiguration(
            any<String>(),
            any<ConfigurationFactory>(),
        )
    }

    @Test
    fun `existing assemble command with offline argument is not duplicated and keeps its fields`() {
        val fixture = fixture("offline_dedup", includePaid = false)
        val options = ideaOptions("./gradlew :app:assembleDebug --offline", "app/build/outputs/apk/debug/*.apk")
        options.environmentVariables = "CHANNEL=internal"
        val settings = juggSettings("jugg:app:debug", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(settings))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(settings)

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"))))

        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            any<String>(),
            any<ConfigurationFactory>(),
        )
        val stored = fixture.store.loadCurrent()!!
        assertEquals("./gradlew :app:assembleDebug --offline", stored.compileCommand)
        assertEquals("CHANNEL=internal", stored.environmentVariables)
    }

    @Test
    fun `suggestion whose stable id belongs to a custom target is not created or persisted`() {
        val fixture = fixture("create_stable_id_collision", appVariant = "release", includePaid = false)
        val debugOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val debug = juggSettings("app debug", debugOptions)
        val releaseSuggestion = suggestion("app", "release")
        val expectedId = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = ":app",
            moduleName = "app",
            variant = "release",
            outputApkName = releaseSuggestion.outputApkPath,
        ).id
        val customOptions = ideaOptions("./gradlew :app:deployRelease", "artifacts/custom-release.apk").apply {
            cliRunConfigurationId = expectedId
        }
        val custom = juggSettings("custom release", customOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug, custom))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)

        fixture.manager.reconcileActiveBuildVariants(listOf(releaseSuggestion))

        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            any<String>(),
            any<ConfigurationFactory>(),
        )
        assertEquals("./gradlew :app:deployRelease", fixture.store.load(expectedId)!!.compileCommand)
        verify(fixture.runManager, org.mockito.kotlin.never()).selectedConfiguration = org.mockito.kotlin.any()
        assertEquals(debugOptions.cliRunConfigurationId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `created configuration keeps the same unique name in IDEA and the shared store`() {
        val fixture = fixture("unique_name", appVariant = "release", includePaid = false)
        val debug = juggSettings("jugg:app", ideaOptions("./gradlew :app:assembleDebug", "debug.apk"))
        val occupied = juggSettings("jugg:app:release", ideaOptions("./gradlew :app:uploadRelease", "artifacts/upload.apk"))
        val createdOptions = ideaOptions("", "")
        val created = juggSettings("app release", createdOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug, occupied))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)
        val names = argumentCaptor<String>()
        whenever(fixture.runManager.createConfiguration(names.capture(), any<ConfigurationFactory>())).thenReturn(created)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "release")))

        val createdName = names.firstValue
        assertNotEquals("jugg:app:release", createdName)
        assertTrue(createdName !in listOf("jugg:app", "jugg:app:release"))
        assertEquals(
            createdName,
            fixture.store.loadAll().single { it.compileCommand == "./gradlew :app:assembleRelease" }.name,
        )
    }

    @Test
    fun `suggestion without a resolvable gradle identity is skipped`() {
        val fixture = fixture("unresolvable_suggestion", includePaid = false, moduleType = ModuleInfo.Type.Unknown)

        val created = fixture.manager.ensureConfiguration(
            listOf(
                suggestion("app", "debug").copy(compileCommand = "./gradlew :app:assembleDebug :app:lintDebug"),
                suggestion("app", "release").copy(compileCommand = "./gradlew :app:assembleDebug"),
                suggestion("app", "debug").copy(variantName = null),
                suggestion("app", "debug").copy(compileCommand = "./gradlew :app:deployDebug"),
            ),
        )

        assertFalse(created)
        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            any<String>(),
            any<ConfigurationFactory>(),
        )
        assertTrue(fixture.store.loadAll().isEmpty())
    }

    @Test
    fun `successful gradle build writes back the suggestion profile without an application module`() {
        val fixture = fixture("write_back_without_application", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val created = juggSettings("app debug", ideaOptions("", ""))
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)
        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"))))
        val createdId = fixture.store.loadCurrent()!!.id
        val options = compileOptions(
            fixture.pathManager,
            ":app:assembleDebug",
            "app/build/outputs/apk/custom/*.apk",
            environmentVariables = "CHANNEL=internal",
            remoteSyncExcludePatterns = listOf("local-temp/**"),
            isRemoteSyncExcludePatternsCustomized = true,
        )

        fixture.manager.updateAfterSuccessfulGradleBuild(options)

        val updated = fixture.store.loadCurrent()!!
        assertEquals(createdId, updated.id)
        assertEquals("./gradlew :app:assembleDebug", updated.compileCommand)
        assertEquals("app/build/outputs/apk/custom/*.apk", updated.outputApkName)
        assertEquals("CHANNEL=internal", updated.environmentVariables)
        assertEquals("local-temp/**", updated.remoteSyncExcludePatterns)
        assertTrue(updated.isRemoteSyncExcludePatternsCustomized)
        assertTrue(fixture.store.load(createdId)!!.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `idea options and shared profile agree on the customized remote exclude state`() {
        val fixture = fixture("customized_flag_import", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val options = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk").apply {
            remoteSyncExcludePatterns = "local-temp/**"
            isRemoteSyncExcludePatternsCustomized = true
        }
        val settings = juggSettings("jugg:app:debug", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(settings))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(settings)

        assertTrue(fixture.manager.ensureConfiguration())

        val stored = fixture.store.loadCurrent()!!
        assertEquals("local-temp/**", stored.remoteSyncExcludePatterns)
        assertTrue(stored.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `created configuration options match the shared profile remote exclude state`() {
        val fixture = fixture("customized_flag_create", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val createdOptions = ideaOptions("", "")
        val created = juggSettings("app debug", createdOptions)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"))))

        val stored = fixture.store.loadCurrent()!!
        assertEquals(stored.isRemoteSyncExcludePatternsCustomized, createdOptions.isRemoteSyncExcludePatternsCustomized)
        assertEquals(stored.remoteSyncExcludePatterns, createdOptions.remoteSyncExcludePatterns.orEmpty())
        assertEquals(stored.id, createdOptions.cliRunConfigurationId)
    }

    @Test
    fun `copied configuration with duplicate cli id gets a fresh id without overwriting original profile`() {
        val fixture = fixture("duplicate_cli_id_change")
        val originalOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val original = juggSettings("app debug", originalOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(original))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(original)
        assertTrue(fixture.manager.ensureConfiguration())
        val originalId = originalOptions.cliRunConfigurationId!!

        val copyOptions = ideaOptions("./gradlew :app:assembleRelease", "app/build/outputs/apk/release/*.apk").apply {
            cliRunConfigurationId = originalId
        }
        val copy = juggSettings("app debug (1)", copyOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(original, copy))

        fixture.manager.onRunConfigurationChanged(copy)

        val copyId = copyOptions.cliRunConfigurationId!!
        assertEquals(originalId, originalOptions.cliRunConfigurationId)
        assertNotEquals(originalId, copyId)
        val storedOriginal = fixture.store.load(originalId)!!
        assertEquals("app debug", storedOriginal.name)
        assertEquals("./gradlew :app:assembleDebug", storedOriginal.compileCommand)
        assertEquals("debug", storedOriginal.variant)
        val storedCopy = fixture.store.load(copyId)!!
        assertEquals("app debug (1)", storedCopy.name)
        assertEquals("./gradlew :app:assembleRelease", storedCopy.compileCommand)
        assertEquals("release", storedCopy.variant)
        assertEquals(originalId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `active variant reconciliation deduplicates cloned cli id and switches to original generated target`() {
        val fixture = fixture("duplicate_cli_id_active_variant", appVariant = "release", includePaid = false)
        val debugOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val debug = juggSettings("app debug", debugOptions)
        val releaseSuggestion = suggestion("app", "release")
        val expectedReleaseId = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = ":app",
            moduleName = "app",
            variant = "release",
            outputApkName = releaseSuggestion.outputApkPath,
        ).id
        val releaseOptions = ideaOptions(releaseSuggestion.compileCommand, releaseSuggestion.outputApkPath).apply {
            cliRunConfigurationId = expectedReleaseId
        }
        val release = juggSettings("app release", releaseOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug, release))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(debug)
        assertTrue(fixture.manager.ensureConfiguration())

        val duplicateReleaseOptions = ideaOptions(releaseSuggestion.compileCommand, releaseSuggestion.outputApkPath).apply {
            cliRunConfigurationId = expectedReleaseId
            isRemoteCompile = true
        }
        val duplicateRelease = juggSettings("app release (1)", duplicateReleaseOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(debug, duplicateRelease, release))

        val configurations = fixture.manager.reconcileActiveBuildVariants(listOf(releaseSuggestion))

        val duplicateId = duplicateReleaseOptions.cliRunConfigurationId!!
        assertEquals(expectedReleaseId, releaseOptions.cliRunConfigurationId)
        assertNotEquals(expectedReleaseId, duplicateId)
        assertEquals(3, configurations.map { it.id }.distinct().size)
        val storedOriginal = fixture.store.load(expectedReleaseId)!!
        assertEquals("app release", storedOriginal.name)
        assertFalse(storedOriginal.isRemoteCompile)
        val storedDuplicate = fixture.store.load(duplicateId)!!
        assertEquals("app release (1)", storedDuplicate.name)
        assertTrue(storedDuplicate.isRemoteCompile)
        verify(fixture.runManager).selectedConfiguration = release
        assertEquals(expectedReleaseId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `copied custom configuration with duplicate cli id does not inherit original stored identity`() {
        val fixture = fixture("duplicate_cli_id_custom", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val originalOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val original = juggSettings("app debug", originalOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(original))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(original)
        assertTrue(fixture.manager.ensureConfiguration())
        val originalId = originalOptions.cliRunConfigurationId!!

        val customCopyOptions = ideaOptions("./gradlew customTask", "artifacts/custom.apk").apply {
            cliRunConfigurationId = originalId
        }
        val customCopy = juggSettings("custom copy", customCopyOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(original, customCopy))

        fixture.manager.onRunConfigurationChanged(customCopy)

        val customCopyId = customCopyOptions.cliRunConfigurationId!!
        assertEquals(originalId, originalOptions.cliRunConfigurationId)
        assertNotEquals(originalId, customCopyId)
        assertEquals("./gradlew :app:assembleDebug", fixture.store.load(originalId)!!.compileCommand)
        assertNull(fixture.store.load(customCopyId))
    }

    @Test
    fun `copied jugg run configuration clears cli id on copy callback while clone preserves snapshot state`() {
        val project = com.intellij.mock.MockProject(null, {})
        val factory = com.sickworm.intellij.jugg.ide.JuggConfigurationType().configurationFactories[0]
        val template = factory.createTemplateConfiguration(project)
        val original = factory.createConfiguration("jugg:app", template) as JuggRunConfiguration
        val originalId = java.util.UUID.randomUUID().toString()
        original.state!!.cliRunConfigurationId = originalId
        original.state!!.compileCommand = "./gradlew :app:assembleDebug"

        val snapshot = original.clone() as JuggRunConfiguration
        assertEquals(originalId, snapshot.state!!.cliRunConfigurationId)

        val copied = original.clone() as JuggRunConfiguration
        copied.onConfigurationCopied()

        assertNull(copied.state!!.cliRunConfigurationId)
        assertEquals("./gradlew :app:assembleDebug", copied.state!!.compileCommand)
        assertEquals(originalId, original.state!!.cliRunConfigurationId)
    }

    @Test
    fun `startup import deduplicates shared cli id and updates selected pointer to duplicate fresh id`() {
        val fixture = fixture("duplicate_cli_id_startup_import")
        val originalOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val original = juggSettings("app debug", originalOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(original))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(original)
        assertTrue(fixture.manager.ensureConfiguration())
        val originalId = originalOptions.cliRunConfigurationId!!

        val copyOptions = ideaOptions("./gradlew :app:assembleRelease", "app/build/outputs/apk/release/*.apk").apply {
            cliRunConfigurationId = originalId
        }
        val copy = juggSettings("app release copy", copyOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(copy, original))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(copy)

        assertTrue(fixture.manager.ensureConfiguration())

        val copyId = copyOptions.cliRunConfigurationId!!
        assertEquals(originalId, originalOptions.cliRunConfigurationId)
        assertNotEquals(originalId, copyId)
        assertEquals("./gradlew :app:assembleDebug", fixture.store.load(originalId)!!.compileCommand)
        assertEquals("./gradlew :app:assembleRelease", fixture.store.load(copyId)!!.compileCommand)
        assertEquals(copyId, fixture.store.loadCurrent()!!.id)
    }

    @Test
    fun `idea import and edit sync custom apk scripts and multiline exclude patterns to shared profile`() {
        val fixture = fixture("custom_scripts_and_multiline_excludes", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val options = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk").apply {
            remoteSyncExcludePatterns = "# comment\nlocal-temp/**\n**/*.keystore, extra/"
            isRemoteSyncExcludePatternsCustomized = true
            enableCustomApkInstallScript = true
            customApkInstallScript = "./scripts/install_system_apk.sh"
            enableCustomApkSignScript = true
            customApkSignScript = "./scripts/sign_apk.sh"
        }
        val settings = juggSettings("jugg:app:debug", options)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(settings))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(settings)

        assertTrue(fixture.manager.ensureConfiguration())

        val storedCompileOptions = fixture.store.loadCurrent()!!.toCompileOptions(fixture.pathManager)
        val ideaCompileOptions = options.toCompileOptions(fixture.pathManager)
        assertEquals(ideaCompileOptions.remoteSyncExcludePatterns, storedCompileOptions.remoteSyncExcludePatterns)
        assertTrue(storedCompileOptions.enableCustomApkInstallScript)
        assertEquals("./scripts/install_system_apk.sh", storedCompileOptions.customApkInstallScript)
        assertTrue(storedCompileOptions.enableCustomApkSignScript)
        assertEquals("./scripts/sign_apk.sh", storedCompileOptions.customApkSignScript)

        options.enableCustomApkInstallScript = false
        options.customApkSignScript = "./scripts/sign_release.sh"
        fixture.manager.onRunConfigurationChanged(settings)

        val updatedCompileOptions = fixture.store.loadCurrent()!!.toCompileOptions(fixture.pathManager)
        assertFalse(updatedCompileOptions.enableCustomApkInstallScript)
        assertEquals("./scripts/install_system_apk.sh", updatedCompileOptions.customApkInstallScript)
        assertTrue(updatedCompileOptions.enableCustomApkSignScript)
        assertEquals("./scripts/sign_release.sh", updatedCompileOptions.customApkSignScript)
    }

    @Test
    fun `created configuration applies custom apk script defaults to idea options`() {
        val fixture = fixture("apply_custom_scripts_defaults", includePaid = false)
        val createdOptions = ideaOptions("", "").apply {
            enableCustomApkInstallScript = true
            customApkInstallScript = "./scripts/stale_install.sh"
            enableCustomApkSignScript = true
            customApkSignScript = "./scripts/stale_sign.sh"
        }
        val created = juggSettings("app debug", createdOptions)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)

        assertTrue(fixture.manager.ensureFallbackConfiguration())

        assertFalse(createdOptions.enableCustomApkInstallScript)
        assertEquals("", createdOptions.customApkInstallScript.orEmpty())
        assertFalse(createdOptions.enableCustomApkSignScript)
        assertEquals("", createdOptions.customApkSignScript.orEmpty())
    }

    @Test
    fun `startup creates suggestion configuration for underscore build variants`() {
        val fixture = fixture("underscore_suggestion", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val createdOptions = ideaOptions("", "")
        val created = juggSettings("jugg:feature_home", createdOptions)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("feature_home", "cn_storeDebug"))))

        verify(fixture.runManager).createConfiguration(eq("jugg:feature_home"), any<ConfigurationFactory>())
        verify(fixture.runManager).addConfiguration(created)
        verify(fixture.runManager).selectedConfiguration = created
        val stored = fixture.store.loadCurrent()!!
        assertEquals("jugg:feature_home", stored.name)
        assertEquals("feature_home", stored.moduleName)
        assertEquals("cn_storeDebug", stored.variant)
        assertEquals("./gradlew :feature_home:assembleCn_storeDebug", stored.compileCommand)
        assertEquals("feature_home/build/outputs/apk/cn_store/debug/*.apk", stored.outputApkName)
        assertEquals(stored.id, createdOptions.cliRunConfigurationId)
    }

    @Test
    fun `active variant reconciliation switches between underscore build variants`() {
        val fixture = fixture("underscore_active_variant", appVariant = "app_v2Release", includePaid = false)
        val currentOptions = ideaOptions(
            "./gradlew :app:assembleCn_storeDebug",
            "app/build/outputs/apk/cn_store/debug/*.apk",
        )
        val current = juggSettings("jugg:app", currentOptions)
        val targetOptions = ideaOptions("", "")
        val target = juggSettings("jugg:app:app_v2Release", targetOptions)
        val factory = current.configuration.factory!!
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(current))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(current)
        whenever(fixture.runManager.createConfiguration("jugg:app:app_v2Release", factory)).thenReturn(target)

        val configurations = fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "app_v2Release")))

        assertTrue(configurations.any { it.moduleName == "app" && it.variant == "app_v2Release" })
        assertEquals("./gradlew :app:assembleApp_v2Release", targetOptions.compileCommand)
        assertEquals("app/build/outputs/apk/app_v2/release/*.apk", targetOptions.outputApkName)
        verify(fixture.runManager).addConfiguration(target)
        verify(fixture.runManager).selectedConfiguration = target
        val stored = fixture.store.loadCurrent()!!
        assertEquals(targetOptions.cliRunConfigurationId, stored.id)
        assertEquals("app_v2Release", stored.variant)
    }

    @Test
    fun `underscore variant matching still rejects missing module paths and invalid shell characters`() {
        val fixture = fixture("underscore_invalid_commands", includePaid = false, moduleType = ModuleInfo.Type.Unknown)

        val created = fixture.manager.ensureConfiguration(
            listOf(
                suggestion("app", "cn_storeDebug").copy(compileCommand = "./gradlew assembleCn_storeDebug"),
                suggestion("app", "cn_storeDebug").copy(compileCommand = "./gradlew :app:assembleCn_storeDebug --offline"),
                suggestion("app", "cn_storeDebug").copy(compileCommand = "./gradlew :app:assembleCn_storeDebug;id"),
            ),
        )

        assertFalse(created)
        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            any<String>(),
            any<ConfigurationFactory>(),
        )
        assertTrue(fixture.store.loadAll().isEmpty())
    }

    @Test
    fun `startup creates suggestion configurations for hyphenated build variants`() {
        val fixture = fixture("hyphenated_suggestion", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val createdOptions = ideaOptions("", "")
        val created = juggSettings("jugg:launcher.dev", createdOptions)
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenReturn(created)

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("launcher.dev", "api-devDebug"))))

        verify(fixture.runManager).createConfiguration(eq("jugg:launcher.dev"), any<ConfigurationFactory>())
        verify(fixture.runManager).addConfiguration(created)
        verify(fixture.runManager).selectedConfiguration = created
        val stored = fixture.store.loadCurrent()!!
        assertEquals("jugg:launcher.dev", stored.name)
        assertEquals("launcher.dev", stored.moduleName)
        assertEquals("api-devDebug", stored.variant)
        assertEquals("./gradlew :launcher:dev:assembleApi-devDebug", stored.compileCommand)
        assertEquals("launcher/dev/build/outputs/apk/api-dev/debug/*.apk", stored.outputApkName)
        assertEquals(stored.id, createdOptions.cliRunConfigurationId)
    }

    @Test
    fun `active variant reconciliation switches between hyphenated build variants`() {
        val fixture = fixture("hyphenated_active_variant", appVariant = "api-prodRelease", includePaid = false)
        val currentOptions = ideaOptions(
            "./gradlew :app:assembleApi-devDebug",
            "app/build/outputs/apk/api-dev/debug/*.apk",
        )
        val current = juggSettings("jugg:app", currentOptions)
        val targetOptions = ideaOptions("", "")
        val target = juggSettings("jugg:app:api-prodRelease", targetOptions)
        val factory = current.configuration.factory!!
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(current))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(current)
        whenever(fixture.runManager.createConfiguration("jugg:app:api-prodRelease", factory)).thenReturn(target)

        val configurations = fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "api-prodRelease")))

        assertTrue(configurations.any { it.moduleName == "app" && it.variant == "api-prodRelease" })
        assertEquals("./gradlew :app:assembleApi-prodRelease", targetOptions.compileCommand)
        assertEquals("app/build/outputs/apk/api-prod/release/*.apk", targetOptions.outputApkName)
        verify(fixture.runManager).addConfiguration(target)
        verify(fixture.runManager).selectedConfiguration = target
        val stored = fixture.store.loadCurrent()!!
        assertEquals(targetOptions.cliRunConfigurationId, stored.id)
        assertEquals("api-prodRelease", stored.variant)
    }

    @Test
    fun `hyphenated variant matching still rejects leading hyphen missing module path and invalid flags`() {
        val fixture = fixture("hyphenated_invalid_commands", includePaid = false, moduleType = ModuleInfo.Type.Unknown)

        val created = fixture.manager.ensureConfiguration(
            listOf(
                suggestion("launcher.dev", "api-devDebug").copy(compileCommand = "./gradlew assembleApi-devDebug"),
                suggestion("launcher.dev", "-Debug").copy(compileCommand = "./gradlew :launcher:dev:assemble-Debug"),
                suggestion("launcher.dev", "api-devDebug").copy(compileCommand = "./gradlew :launcher:dev:assembleApi-devDebug --offline"),
                suggestion("launcher.dev", "api-devDebug").copy(compileCommand = "./gradlew :launcher:dev:assembleApi-devDebug;id"),
            ),
        )

        assertFalse(created)
        verify(fixture.runManager, org.mockito.kotlin.never()).createConfiguration(
            any<String>(),
            any<ConfigurationFactory>(),
        )
        assertTrue(fixture.store.loadAll().isEmpty())
    }

    @Test
    fun `idea run config manager supports list update create select and delete with store sync`() {
        val fixture = fixture("idea_run_config_crud", includePaid = false)
        val existingOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val existing = juggSettings("app debug", existingOptions)
        val configurations = mutableListOf(existing)
        var selected: RunnerAndConfigurationSettings? = existing
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenAnswer { configurations.toList() }
        whenever(fixture.runManager.selectedConfiguration).thenAnswer { selected }
        org.mockito.kotlin.doAnswer { invocation ->
            selected = invocation.getArgument(0)
            Unit
        }.whenever(fixture.runManager).selectedConfiguration = any()
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenAnswer { invocation ->
            juggSettings(invocation.getArgument(0), JuggRunConfigurationOptions())
        }
        whenever(fixture.runManager.addConfiguration(any())).thenAnswer { invocation ->
            configurations += invocation.getArgument<RunnerAndConfigurationSettings>(0)
            Unit
        }
        whenever(fixture.runManager.removeConfiguration(any())).thenAnswer { invocation ->
            val removed = invocation.getArgument<RunnerAndConfigurationSettings>(0)
            configurations.removeIf { it === removed }
            Unit
        }

        val compileContextManager = mock<CompileContextManager>()
        whenever(compileContextManager.getProjectInfo())
            .thenReturn(projectInfo(fixture.pathManager.projectDir, "debug", includePaid = false))
        val deployHistoryManager = mock<com.sickworm.intellij.jugg.deploy.IDeployHistoryManager>()
        val runConfigManager = IdeaRunConfigManager(
            fixture.runManager,
            compileContextManager,
            deployHistoryManager,
            fixture.store,
            mock(),
        )

        val (updated, changed) = runConfigManager.update(null) { base ->
            RunConfigEditor.applyMutation(
                base = base,
                projectDir = fixture.pathManager.projectDir.absolutePath,
                rawConfig = mapOf(
                    "isRemoteCompile" to true,
                    "remoteSshIp" to "10.0.0.10",
                    "remoteSshPort" to 22,
                    "remoteSshUser" to "dev",
                ),
            )
        }
        assertTrue(changed)
        assertTrue(existingOptions.isRemoteCompile)
        assertEquals("10.0.0.10", existingOptions.remoteSshIp)
        assertEquals(SyncMode.RSYNC_SIMPLE.modeName, existingOptions.syncMode)
        assertEquals("10.0.0.10", fixture.store.loadCurrent()?.remoteSshIp)

        val created = runConfigManager.create(
            name = "app release",
            fromTarget = "app debug",
            select = true,
        ) { base ->
            RunConfigEditor.applyMutation(
                base = base,
                projectDir = fixture.pathManager.projectDir.absolutePath,
                rawConfig = mapOf(
                    "compileCommand" to "./gradlew :app:assembleRelease",
                    "outputApkName" to "app/build/outputs/apk/release/*.apk",
                ),
            )
        }
        assertTrue(created.isCurrent)
        assertEquals("app release", selected?.name)
        assertEquals(created.configuration.id, fixture.store.loadCurrent()?.id)
        assertEquals(2, runConfigManager.list().size)

        val deleted = runConfigManager.delete("app release")
        assertEquals(created.configuration.id, deleted.deletedId)
        assertEquals(updated.configuration.id, deleted.newCurrentId)
        assertEquals("app debug", selected?.name)
        assertNull(fixture.store.load(created.configuration.id))
        assertEquals(updated.configuration.id, fixture.store.loadCurrent()?.id)
    }

    @Test
    fun `idea run config manager handles uninitialized project model and null syncMode update`() {
        val fixture = fixture("idea_null_sync_mode", includePaid = false)
        val existingOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk").apply {
            syncMode = null
        }
        val existing = juggSettings("app debug", existingOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(existing))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(existing)

        val compileContextManager = mock<CompileContextManager>()
        whenever(compileContextManager.getProjectInfo()).thenThrow(NullPointerException("not loaded"))
        val deployHistoryManager = mock<com.sickworm.intellij.jugg.deploy.IDeployHistoryManager>()
        val runConfigManager = IdeaRunConfigManager(
            fixture.runManager,
            compileContextManager,
            deployHistoryManager,
            fixture.store,
            mock(),
        )

        // Reflects runtime fallback SyncMode.IFT accurately before mutation
        assertEquals(SyncMode.IFT.modeName, runConfigManager.get(null).configuration.syncMode)

        // Setting syncMode=rsync_simple persists into IDEA options even when options.syncMode was null
        val (_, changed) = runConfigManager.update(null) { base ->
            RunConfigEditor.applyMutation(
                base = base,
                projectDir = fixture.pathManager.projectDir.absolutePath,
                rawConfig = mapOf("syncMode" to SyncMode.RSYNC_SIMPLE.modeName),
            )
        }
        assertTrue(changed)
        assertEquals(SyncMode.RSYNC_SIMPLE.modeName, existingOptions.syncMode)
    }

    @Test
    fun `idea import and sync prune orphan idea and project-info profiles while keeping cli profiles`() {
        val fixture = fixture("prune_orphans", includePaid = false)
        val staleIdea = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "jugg:app",
            generatedBy = "idea",
            generatedAt = 1L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.APP,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        val staleProjectInfo = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = "app",
            moduleName = "app",
            variant = "debug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
            generatedAt = 1L,
        )
        val cliProfile = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "cli custom",
            generatedBy = "cli",
            generatedAt = 2L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.APP,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        fixture.store.save(staleIdea)
        fixture.store.save(staleProjectInfo)
        fixture.store.save(cliProfile)
        fixture.store.select(staleProjectInfo.id)

        val activeOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val active = juggSettings("jugg:app", activeOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(active))
        // Non-Jugg config selected so pointer recovery after pruning is also exercised.
        whenever(fixture.runManager.selectedConfiguration).thenReturn(null)

        assertTrue(fixture.manager.ensureConfiguration())

        val activeId = activeOptions.cliRunConfigurationId!!
        assertNull(fixture.store.load(staleIdea.id))
        assertNull(fixture.store.load(staleProjectInfo.id))
        assertNotNull(fixture.store.load(cliProfile.id))
        assertNotNull(fixture.store.load(activeId))
        assertEquals(setOf(activeId, cliProfile.id), fixture.store.loadAll().map { it.id }.toSet())
        assertEquals(activeId, fixture.store.loadCurrent()?.id)

        // Sync reconciliation also prunes newly orphaned idea profiles while keeping cli profiles.
        val secondStaleIdea = staleIdea.copy(id = java.util.UUID.randomUUID().toString())
        fixture.store.save(secondStaleIdea)

        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "debug")))

        assertNull(fixture.store.load(secondStaleIdea.id))
        assertEquals(setOf(activeId, cliProfile.id), fixture.store.loadAll().map { it.id }.toSet())
    }

    @Test
    fun `removing an idea configuration deletes its store profile and repairs current pointer`() {
        val fixture = fixture("remove_sync", includePaid = false)
        val firstOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val secondOptions = ideaOptions("./gradlew :app:assembleRelease", "app/build/outputs/apk/release/*.apk")
        val first = juggSettings("jugg:app", firstOptions)
        val second = juggSettings("jugg:app:release", secondOptions)
        val currentList = mutableListOf(first, second)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenAnswer { currentList.toList() }
        whenever(fixture.runManager.selectedConfiguration).thenReturn(first)
        assertTrue(fixture.manager.ensureConfiguration())
        val firstId = firstOptions.cliRunConfigurationId!!
        val secondId = secondOptions.cliRunConfigurationId!!
        assertEquals(firstId, fixture.store.loadCurrent()?.id)

        currentList.remove(first)
        whenever(fixture.runManager.selectedConfiguration).thenReturn(second)
        fixture.manager.onRunConfigurationRemoved(first)

        assertNull(fixture.store.load(firstId))
        assertNotNull(fixture.store.load(secondId))
        assertEquals(secondId, fixture.store.loadCurrent()?.id)
    }

    @Test
    fun `removing a duplicate configuration does not delete a store id still referenced by another config`() {
        val fixture = fixture("remove_shared_id", includePaid = false)
        val originalOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk")
        val original = juggSettings("jugg:app", originalOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(original))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(original)
        assertTrue(fixture.manager.ensureConfiguration())
        val sharedId = originalOptions.cliRunConfigurationId!!

        val duplicateOptions = ideaOptions("./gradlew :app:assembleDebug", "app/build/outputs/apk/debug/*.apk").apply {
            cliRunConfigurationId = sharedId
        }
        val duplicate = juggSettings("jugg:app copy", duplicateOptions)
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(original))

        fixture.manager.onRunConfigurationRemoved(duplicate)

        assertNotNull(fixture.store.load(sharedId))
        assertEquals(sharedId, fixture.store.loadCurrent()?.id)
    }

    @Test
    fun `idea import preserves existing store profiles when no idea configuration can be persisted`() {
        val fixture = fixture("keep_fallback_when_unpersisted", includePaid = false, moduleType = ModuleInfo.Type.Unknown)
        val fallback = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = "app",
            moduleName = "app",
            variant = "debug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
            generatedAt = 1L,
        )
        fixture.store.save(fallback)
        fixture.store.select(fallback.id)

        val custom = juggSettings("custom", ideaOptions("./gradlew customTask", "custom.apk"))
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenReturn(listOf(custom))
        whenever(fixture.runManager.selectedConfiguration).thenReturn(custom)

        assertTrue(fixture.manager.ensureConfiguration())

        assertNotNull(fixture.store.load(fallback.id))
        assertEquals(fallback.id, fixture.store.loadCurrent()?.id)
    }

    private fun remoteTemplate(): RunConfigurationTemplate {
        return RunConfigurationTemplate.default.copy(
            isRemoteCompile = true,
            remoteSshUser = "builder",
            remoteSshPassword = "saved-password",
            remoteSshIp = "build.example.test",
            remoteSshPort = 2222,
            localToRemoteIftConfigName = "upload",
            localToRemoteSyncPath = "local-source",
            remoteSyncPath = "/srv/builds",
            remoteToLocalIftConfigName = "download",
            remoteToLocalSyncPath = "local-output",
            httpProxyIp = "proxy.example.test",
            httpProxyPort = 8080,
            isSyncAllProjects = true,
            syncMode = SyncMode.RSYNC_SIMPLE.modeName,
            environmentVariables = "JAVA_HOME=/opt/jdk",
            remoteSyncExcludePatterns = "local-temp/**",
            isRemoteSyncExcludePatternsCustomized = true,
        )
    }

    @Test
    fun `new linked worktree migrates repository run configurations without overwriting local mode with defaultCompileSettings`() {
        val mainRepo = initGitRepo("idea_wt_main")
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val localAndroidTest = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "jugg:app androidTest",
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleDebug -PtestFlag=1",
            outputApkName = "custom/app.apk",
            isRemoteCompile = false,
            environmentVariables = "MODE=local",
        )
        mainStore.save(localAndroidTest)
        mainStore.select(localAndroidTest.id)

        // Set global remote template to verify worktree migration takes precedence over defaultCompileSettings.
        JuggSettings.defaultCompileSettings = remoteTemplate()
        JuggSettings.reload()

        val wtDir = addWorktree(mainRepo, "idea_wt_feature", "feat/idea-migrate")
        val fixture = fixtureAt(wtDir, includePaid = false)
        val createdOptions = mutableListOf<JuggRunConfigurationOptions>()
        val createdSettings = mutableListOf<RunnerAndConfigurationSettings>()
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenAnswer { createdSettings.toList() }
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenAnswer { invocation ->
            val name = invocation.getArgument<String>(0)
            val opts = ideaOptions("", "")
            createdOptions += opts
            juggSettings(name, opts)
        }
        whenever(fixture.runManager.addConfiguration(any())).thenAnswer { invocation ->
            createdSettings += invocation.getArgument<RunnerAndConfigurationSettings>(0)
            Unit
        }

        assertTrue(fixture.manager.ensureConfiguration(listOf(suggestion("app", "debug"))))

        assertEquals(1, createdOptions.size)
        val migratedOptions = createdOptions.single()
        assertTrue(migratedOptions.enableAndroidTest)
        assertFalse(migratedOptions.isRemoteCompile)
        assertEquals("./gradlew :app:assembleDebug -PtestFlag=1", migratedOptions.compileCommand)
        assertEquals("custom/app.apk", migratedOptions.outputApkName)
        assertEquals("MODE=local", migratedOptions.environmentVariables)
        assertEquals(localAndroidTest.id, fixture.store.loadCurrent()?.id)
        assertEquals(BuildTarget.ANDROID_TEST, fixture.store.loadCurrent()?.buildTarget)
        assertFalse(fixture.store.loadCurrent()!!.isRemoteCompile)

        val notification = fixture.manager.consumeMigrationNotification()
        assertNotNull(notification)
        assertTrue(notification!!.migrated)
        assertNull(fixture.manager.consumeMigrationNotification())
    }

    @Test
    fun `idea adopts configurations previously migrated by standalone cli without pruning them and respects later deletion`() {
        val mainRepo = initGitRepo("cli_first_main")
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val migratedConfig = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "jugg:app test",
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        mainStore.save(migratedConfig)
        mainStore.select(migratedConfig.id)

        val wtDir = addWorktree(mainRepo, "cli_first_wt", "feat/cli-first")
        val wtPathManager = JuggPathManager(wtDir)
        val wtStore = CliRunConfigurationStore(wtPathManager)
        // Simulate Standalone CLI migrating before IDEA opens the worktree.
        assertTrue(WorktreeRunConfigurationMigrator(wtPathManager, wtStore, mock())
            .migrateIfEligible(ideaAdopted = false).migrated)

        val fixture = fixtureAt(wtDir, includePaid = false)
        val activeSettings = mutableListOf<RunnerAndConfigurationSettings>()
        var selected: RunnerAndConfigurationSettings? = null
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenAnswer { activeSettings.toList() }
        whenever(fixture.runManager.selectedConfiguration).thenAnswer { selected }
        org.mockito.kotlin.doAnswer { invocation ->
            selected = invocation.getArgument(0)
            Unit
        }.whenever(fixture.runManager).selectedConfiguration = any()
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenAnswer { invocation ->
            val name = invocation.getArgument<String>(0)
            juggSettings(name, ideaOptions("", ""))
        }
        whenever(fixture.runManager.addConfiguration(any())).thenAnswer { invocation ->
            activeSettings += invocation.getArgument<RunnerAndConfigurationSettings>(0)
            Unit
        }

        // First Sync in IDEA should adopt the CLI-migrated config rather than pruning it.
        val synced = fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "debug")))
        assertEquals(1, activeSettings.size)
        assertEquals(migratedConfig.id, (activeSettings.single().configuration as JuggRunConfiguration).state?.cliRunConfigurationId)
        assertTrue((activeSettings.single().configuration as JuggRunConfiguration).state!!.enableAndroidTest)
        assertEquals(migratedConfig.id, fixture.store.loadCurrent()?.id)
        assertTrue(synced.any { it.id == migratedConfig.id && it.buildTarget == BuildTarget.ANDROID_TEST })
        assertNull("CLI-adopted config should not emit a duplicate IDEA migration notification",
            fixture.manager.consumeMigrationNotification())

        // User intentionally deletes the configuration in IDEA; subsequent Sync must not resurrect it.
        val removed = activeSettings.removeAt(0)
        selected = null
        fixture.manager.onRunConfigurationRemoved(removed)
        assertTrue(fixture.store.loadAll().isEmpty())

        fixture.manager.ensureConfiguration(emptyList())
        assertTrue(activeSettings.isEmpty())
    }

    @Test
    fun `startup migration preserves selected non-default variant across first sync`() {
        val mainRepo = initGitRepo("preserve_first_sync_main")
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val migratedRelease = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "jugg:app release",
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "release",
            buildTarget = BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleRelease",
            outputApkName = "app/build/outputs/apk/release/*.apk",
        )
        mainStore.save(migratedRelease)
        mainStore.select(migratedRelease.id)

        val wtDir = addWorktree(mainRepo, "preserve_first_sync_wt", "feat/first-sync")
        val fixture = fixtureAt(wtDir, appVariant = "debug", includePaid = false)
        val activeSettings = mutableListOf<RunnerAndConfigurationSettings>()
        var selected: RunnerAndConfigurationSettings? = null
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenAnswer { activeSettings.toList() }
        whenever(fixture.runManager.selectedConfiguration).thenAnswer { selected }
        org.mockito.kotlin.doAnswer { invocation ->
            selected = invocation.getArgument(0)
            Unit
        }.whenever(fixture.runManager).selectedConfiguration = any()
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenAnswer { invocation ->
            juggSettings(invocation.getArgument(0), ideaOptions("", ""))
        }
        whenever(fixture.runManager.addConfiguration(any())).thenAnswer { invocation ->
            activeSettings += invocation.getArgument<RunnerAndConfigurationSettings>(0)
            Unit
        }

        // Startup runs ensureConfiguration before Sync finishes.
        assertTrue(fixture.manager.ensureConfiguration(emptyList()))
        assertEquals(migratedRelease.id, (selected!!.configuration as JuggRunConfiguration).state?.cliRunConfigurationId)

        // Simulate RunManagerListener firing asynchronously for the selection we just applied.
        fixture.manager.onRunConfigurationSelected(selected)

        // First Sync arrives with default variant "debug"; migrated "release" selection must be preserved.
        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "debug")))
        assertEquals(migratedRelease.id, (selected!!.configuration as JuggRunConfiguration).state?.cliRunConfigurationId)
        assertEquals(migratedRelease.id, fixture.store.loadCurrent()?.id)

        // Subsequent Sync with active variant "debug" resumes normal variant switching.
        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "debug")))
        assertEquals("./gradlew :app:assembleDebug", (selected!!.configuration as JuggRunConfiguration).state?.compileCommand)
    }

    @Test
    fun `failed materialization during idea migration keeps ideaAdopted false so retry adopts migrated config`() {
        val mainRepo = initGitRepo("retry_adopt_main")
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val migratedConfig = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "jugg:app androidTest",
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        mainStore.save(migratedConfig)
        mainStore.select(migratedConfig.id)

        val wtDir = addWorktree(mainRepo, "retry_adopt_wt", "feat/retry-adopt")
        val fixture = fixtureAt(wtDir, includePaid = false)
        val activeSettings = mutableListOf<RunnerAndConfigurationSettings>()
        var selected: RunnerAndConfigurationSettings? = null
        var shouldFailCreate = true
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenAnswer { activeSettings.toList() }
        whenever(fixture.runManager.selectedConfiguration).thenAnswer { selected }
        org.mockito.kotlin.doAnswer { invocation ->
            selected = invocation.getArgument(0)
            Unit
        }.whenever(fixture.runManager).selectedConfiguration = any()
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenAnswer { invocation ->
            if (shouldFailCreate) {
                throw IllegalStateException("RunManager not ready")
            }
            juggSettings(invocation.getArgument(0), ideaOptions("", ""))
        }
        whenever(fixture.runManager.addConfiguration(any())).thenAnswer { invocation ->
            activeSettings += invocation.getArgument<RunnerAndConfigurationSettings>(0)
            Unit
        }

        // First attempt fails during RunManager materialization after store migration succeeded.
        val firstFailure = runCatching { fixture.manager.ensureConfiguration(emptyList()) }
        assertTrue(firstFailure.isFailure)
        val initStateAfterFailure = WorktreeRunConfigurationMigrator(fixture.pathManager, fixture.store, mock()).readInitState()
        assertEquals(RunConfigurationInitStatus.MIGRATED, initStateAfterFailure?.status)
        assertFalse(initStateAfterFailure?.ideaAdopted ?: true)

        // Retry succeeds and adopts the already-migrated store configuration without pruning it.
        shouldFailCreate = false
        fixture.manager.reconcileActiveBuildVariants(listOf(suggestion("app", "debug")))
        assertEquals(1, activeSettings.size)
        assertEquals(migratedConfig.id, (activeSettings.single().configuration as JuggRunConfiguration).state?.cliRunConfigurationId)
        assertTrue((activeSettings.single().configuration as JuggRunConfiguration).state!!.enableAndroidTest)
        assertEquals(migratedConfig.id, fixture.store.loadCurrent()?.id)
        assertTrue(WorktreeRunConfigurationMigrator(fixture.pathManager, fixture.store, mock()).readInitState()?.ideaAdopted == true)
    }

    @Test
    fun `partial adoption keeps ideaAdopted false and finishes remaining configs on reconcile without pruning`() {
        val mainRepo = initGitRepo("partial_adopt_main")
        val mainStore = CliRunConfigurationStore(JuggPathManager(mainRepo))
        val cfg1 = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "jugg:app debug",
            generatedBy = "idea",
            generatedAt = 100L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.APP,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        val cfg2 = CliRunConfiguration(
            id = java.util.UUID.randomUUID().toString(),
            name = "jugg:app androidTest",
            generatedBy = "idea",
            generatedAt = 101L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.ANDROID_TEST,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app/build/outputs/apk/debug/*.apk",
        )
        mainStore.save(cfg1)
        mainStore.save(cfg2)
        mainStore.select(cfg2.id)

        val wtDir = addWorktree(mainRepo, "partial_adopt_wt", "feat/partial-adopt")
        val fixture = fixtureAt(wtDir, includePaid = false)
        val activeSettings = mutableListOf<RunnerAndConfigurationSettings>()
        var selected: RunnerAndConfigurationSettings? = null
        var failSecondCreate = true
        whenever(fixture.runManager.getConfigurationSettingsList(com.sickworm.intellij.jugg.ide.JuggConfigurationType::class.java))
            .thenAnswer { activeSettings.toList() }
        whenever(fixture.runManager.selectedConfiguration).thenAnswer { selected }
        org.mockito.kotlin.doAnswer { invocation ->
            selected = invocation.getArgument(0)
            Unit
        }.whenever(fixture.runManager).selectedConfiguration = any()
        whenever(fixture.runManager.createConfiguration(any<String>(), any<ConfigurationFactory>())).thenAnswer { invocation ->
            val name = invocation.getArgument<String>(0)
            if (failSecondCreate && name == cfg2.name) {
                // Simulate createConfiguration returning a non-Jugg configuration so materialization skips cfg2.
                val nonJugg = mock<RunnerAndConfigurationSettings>()
                whenever(nonJugg.name).thenReturn(name)
                return@thenAnswer nonJugg
            }
            juggSettings(name, ideaOptions("", ""))
        }
        whenever(fixture.runManager.addConfiguration(any())).thenAnswer { invocation ->
            activeSettings += invocation.getArgument<RunnerAndConfigurationSettings>(0)
            Unit
        }

        // First call migrates both to store, but only materializes cfg1 -> must NOT mark ideaAdopted or prune cfg2.
        fixture.manager.reconcileActiveBuildVariants(emptyList())
        assertEquals(1, activeSettings.size)
        assertEquals(2, fixture.store.loadAll().size)
        assertFalse(
            "Partial adoption must keep ideaAdopted false",
            WorktreeRunConfigurationMigrator(fixture.pathManager, fixture.store, mock()).readInitState()?.ideaAdopted ?: true,
        )

        // Second call finishes adopting cfg2 and only then marks ideaAdopted = true.
        failSecondCreate = false
        fixture.manager.reconcileActiveBuildVariants(emptyList())
        assertEquals(2, activeSettings.size)
        assertEquals(2, fixture.store.loadAll().size)
        assertTrue(
            "Full adoption should mark ideaAdopted true",
            WorktreeRunConfigurationMigrator(fixture.pathManager, fixture.store, mock()).readInitState()?.ideaAdopted == true,
        )
    }

    private fun initGitRepo(name: String): File {
        val dir = temporaryFolder.newFolder(name)
        runGit(dir, "init")
        runGit(dir, "config", "user.email", "test@example.com")
        runGit(dir, "config", "user.name", "Test")
        File(dir, "README.md").writeText("init\n")
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-m", "initial")
        return dir
    }

    private fun addWorktree(mainRepo: File, dirName: String, branchName: String): File {
        val wtDir = File(temporaryFolder.root, dirName)
        runGit(mainRepo, "worktree", "add", "-b", branchName, wtDir.absolutePath)
        return wtDir
    }

    private fun runGit(workingDir: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args)
            .directory(workingDir)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.waitFor())
    }

    private fun fixtureAt(
        projectDir: File,
        appVariant: String = "debug",
        includePaid: Boolean = true,
        suppliedProjectInfo: JuggProjectInfo? = null,
        moduleType: ModuleInfo.Type = ModuleInfo.Type.Application,
    ): Fixture {
        TestGlobal.init()
        val pathManager = JuggPathManager(projectDir)
        val runManager = mock<RunManager>()
        val compileContextManager = mock<CompileContextManager>()
        whenever(compileContextManager.getProjectInfo()).thenReturn(
            suppliedProjectInfo ?: projectInfo(projectDir, appVariant, includePaid, moduleType),
        )
        val store = CliRunConfigurationStore(pathManager)
        return Fixture(
            pathManager,
            runManager,
            store,
            IdeaCliRunConfigurationManager(runManager, compileContextManager, store, mock()),
        )
    }

    private fun fixture(
        name: String,
        appVariant: String = "debug",
        includePaid: Boolean = true,
        suppliedProjectInfo: JuggProjectInfo? = null,
        moduleType: ModuleInfo.Type = ModuleInfo.Type.Application,
    ): Fixture {
        return fixtureAt(temporaryFolder.newFolder(name), appVariant, includePaid, suppliedProjectInfo, moduleType)
    }

    private fun juggSettings(name: String, options: JuggRunConfigurationOptions): RunnerAndConfigurationSettings {
        val configuration = mock<JuggRunConfiguration>()
        whenever(configuration.state).thenReturn(options)
        whenever(configuration.factory).thenReturn(mock<ConfigurationFactory>())
        val settings = mock<RunnerAndConfigurationSettings>()
        whenever(settings.name).thenReturn(name)
        whenever(settings.configuration).thenReturn(configuration)
        return settings
    }

    private fun ideaOptions(command: String, output: String): JuggRunConfigurationOptions {
        return JuggRunConfigurationOptions().apply {
            compileCommand = command
            outputApkName = output
            remoteSshPassword = "secret-password"
        }
    }

    private fun suggestion(moduleName: String, variant: String): SuggestRunConfiguration {
        val modulePath = moduleName.replace('.', ':')
        val variantTask = variant.replaceFirstChar { it.uppercaseChar() }
        val outputMatch = Regex("^(.*?)(Debug|Release|Staging)$").matchEntire(variant)
        val variantOutput = outputMatch?.let {
            val flavor = it.groupValues[1]
            val buildType = it.groupValues[2].lowercase()
            if (flavor.isEmpty()) buildType else "$flavor/$buildType"
        } ?: variant
        return SuggestRunConfiguration(
            moduleName = moduleName,
            compileCommand = "./gradlew :$modulePath:assemble$variantTask",
            outputApkPath = "${moduleName.replace('.', '/')}/build/outputs/apk/$variantOutput/*.apk",
            variantName = variant,
        )
    }

    private fun compileOptions(
        pathManager: JuggPathManager,
        task: String,
        output: String,
        environmentVariables: String = "",
        remoteSyncExcludePatterns: List<String> = emptyList(),
        isRemoteSyncExcludePatternsCustomized: Boolean = false,
    ): JuggGradleCompileOptions {
        return JuggGradleCompileOptions(
            projectRootPath = pathManager.projectDir.absolutePath,
            localClasspathStoragePath = pathManager.localClasspathStoragePathManager,
            initGradleFilePath = pathManager.initGradleFilePath.absolutePath,
            compileCommand = "./gradlew $task",
            outputApkName = output,
            isRemoteCompile = false,
            isSyncAllProjects = false,
            remoteSshUser = "",
            remoteSshPassword = "",
            remoteSshIp = "",
            remoteSshPort = 0,
            localToRemoteIftConfigName = "",
            localToRemoteSyncPath = "",
            remoteSyncPath = "",
            remoteToLocalIftConfigName = "",
            remoteToLocalSyncPath = "",
            httpProxyIp = "",
            httpProxyPort = 0,
            syncMode = SyncMode.IFT,
            environmentVariables = environmentVariables,
            buildTarget = BuildTarget.APP,
            remoteSyncExcludePatterns = remoteSyncExcludePatterns,
            isRemoteSyncExcludePatternsCustomized = isRemoteSyncExcludePatternsCustomized,
        )
    }

    private fun projectInfo(
        projectDir: File,
        appVariant: String,
        includePaid: Boolean,
        moduleType: ModuleInfo.Type = ModuleInfo.Type.Application,
    ): JuggProjectInfo {
        val moduleVariants = listOf("app" to appVariant) + if (includePaid) listOf("paid" to "paidRelease") else emptyList()
        val modules = moduleVariants.associate { (name, variant) ->
            val moduleDir = File(projectDir, name)
            name to ModuleInfo.virtualModule.copy(
                name = name,
                moduleType = moduleType,
                projectRootDir = projectDir,
                moduleRootDir = moduleDir,
                buildVariant = variant,
                variants = listOf(variant, "debug", "release").distinct().map { Variant(it, null) },
                buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, variant, buildDirRelativePath = ""),
            )
        }
        return JuggProjectInfo(modules, agpR8Classpath = null)
    }

    private data class Fixture(
        val pathManager: JuggPathManager,
        val runManager: RunManager,
        val store: CliRunConfigurationStore,
        val manager: IdeaCliRunConfigurationManager,
    )
}
