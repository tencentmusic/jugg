package com.sickworm.intellij.jugg.project.runtime

import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.ide.bean.getDefaultRemoteSyncExcludePatterns
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.Variant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Verifies deterministic CLI run-configuration inference and JSON persistence. */
class CliRunConfigurationTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `default inference prefers app module and current custom variant`() {
        val projectDir = temporaryFolder.newFolder("app_project")
        val projectInfo = projectInfo(applicationModule(projectDir, "feature", "debug"), applicationModule(projectDir, "app", "qaDebug"))

        val configuration = CliRunConfigurationGenerator.generate(projectInfo, generatedAt = 100L)

        assertEquals("app", configuration.moduleName)
        assertEquals("qaDebug", configuration.variant)
        assertEquals("./gradlew :app:assembleQaDebug", configuration.compileCommand)
        assertEquals("app/build/outputs/apk/qa/debug/*.apk", configuration.outputApkName)
        assertEquals("gradle-project-info", configuration.generatedBy)
        assertEquals(BuildTarget.APP, configuration.buildTarget)
    }

    @Test
    fun `default inference uses stable ordering when app module is absent`() {
        val projectDir = temporaryFolder.newFolder("multi_app_project")
        val projectInfo = projectInfo(applicationModule(projectDir, "zeta", "release"), applicationModule(projectDir, "mobile", "debug"))

        val first = CliRunConfigurationGenerator.generate(projectInfo, generatedAt = 100L)
        val second = CliRunConfigurationGenerator.generate(projectInfo, generatedAt = 200L)

        assertEquals("mobile", first.moduleName)
        assertEquals("debug", first.variant)
        assertEquals(first.id, second.id)
        assertNotEquals(first.generatedAt, second.generatedAt)
    }

    @Test
    fun `default inference uses configured build directory`() {
        val projectDir = temporaryFolder.newFolder("custom_build_dir_project")
        val app = applicationModule(projectDir, "app", "debug").copy(
            buildPathInfo = ModuleBuildPathInfo(projectDir, File(projectDir, "app"), "debug", buildDirRelativePath = "build/app"),
        )

        val configuration = CliRunConfigurationGenerator.generate(projectInfo(app), generatedAt = 100L)

        assertEquals("build/app/outputs/apk/debug/*.apk", configuration.outputApkName)
    }

    @Test
    fun `default inference strips relocated classpath root when inferring outputApkName`() {
        val projectDir = temporaryFolder.newFolder("relocated_classpath_project")
        val relocatedRoot = File(projectDir, "build/jugg/classpath/root")
        val app = applicationModule(projectDir, "app", "debug").copy(
            buildPathInfo = ModuleBuildPathInfo(
                projectRootDir = relocatedRoot,
                moduleRootDir = File(relocatedRoot, "app"),
                buildVariant = "debug",
                buildDirRelativePath = "build/app",
            ),
        )

        val configuration = CliRunConfigurationGenerator.generate(projectInfo(app), generatedAt = 100L)

        assertEquals("build/app/outputs/apk/debug/*.apk", configuration.outputApkName)
    }

    @Test
    fun `module inference creates stable profile for active variant`() {
        val projectDir = temporaryFolder.newFolder("module_variant_project")
        val paid = applicationModule(projectDir, "paid", "release")

        val first = CliRunConfigurationGenerator.generateForModule(paid, generatedAt = 100L)
        val second = CliRunConfigurationGenerator.generateForModule(paid, generatedAt = 200L)

        assertEquals("paid", first.moduleName)
        assertEquals("release", first.variant)
        assertEquals("./gradlew :paid:assembleRelease", first.compileCommand)
        assertEquals("paid/build/outputs/apk/release/*.apk", first.outputApkName)
        assertEquals(first.id, second.id)
    }

    @Test
    fun `root application module keeps root gradle task`() {
        val projectDir = temporaryFolder.newFolder("root_app_project")
        val rootApp = ModuleInfo.virtualModule.copy(
            name = "rootApp",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = projectDir,
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(projectDir, projectDir, "debug", buildDirRelativePath = ""),
        )

        val configuration = CliRunConfigurationGenerator.generateForModule(rootApp, generatedAt = 100L)

        assertEquals("./gradlew assembleDebug", configuration.compileCommand)
        assertEquals("build/outputs/apk/debug/*.apk", configuration.outputApkName)
    }

    @Test
    fun `verified module identity reuses module profile id`() {
        val projectDir = temporaryFolder.newFolder("module_identity_project")
        val includedApp = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = File(projectDir, "SMCommon/app"),
            buildVariant = "prodStaging",
            buildPathInfo = ModuleBuildPathInfo(
                projectDir,
                File(projectDir, "SMCommon/app"),
                "prodStaging",
                buildDirRelativePath = "",
            ),
        )

        val moduleConfiguration = CliRunConfigurationGenerator.generateForModule(includedApp, generatedAt = 100L)
        val identityConfiguration = CliRunConfigurationGenerator.generateForModuleIdentity(
            modulePath = ":SMCommon:app",
            moduleName = "SMCommon.app",
            variant = "prodStaging",
            outputApkName = "SMCommon/app/build/outputs/apk/prod/staging/*.apk",
            generatedAt = 200L,
        )

        assertEquals(moduleConfiguration.id, identityConfiguration.id)
        assertEquals("./gradlew :SMCommon:app:assembleProdStaging", identityConfiguration.compileCommand)
        assertEquals("SMCommon.app", identityConfiguration.moduleName)
    }

    @Test
    fun `build identity follows known variant suffix on the leaf module task`() {
        val projectDir = temporaryFolder.newFolder("variant_suffix_identity")
        val app = applicationModule(projectDir, "app", "debug").copy(
            variants = listOf(Variant("debug", null), Variant("release", null)),
        )
        val musicAppDir = File(projectDir, "app/musicApp")
        val musicApp = ModuleInfo.virtualModule.copy(
            name = "app.musicApp",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = musicAppDir,
            buildVariant = "debug",
            variants = listOf(Variant("debug", null), Variant("release", null)),
            buildPathInfo = ModuleBuildPathInfo(projectDir, musicAppDir, "debug", buildDirRelativePath = ""),
        )
        val projectInfo = projectInfo(app, musicApp)
        val customDebug = "gradlew.bat :app:musicApp:deployDebug --stacktrace"

        assertEquals("app.musicApp" to "debug", CliRunConfigurationGenerator.resolveBuildIdentity(projectInfo, customDebug))
        assertNull(CliRunConfigurationGenerator.encodedBuildVariant(customDebug, app))
        assertTrue(CliRunConfigurationGenerator.matchesBuildIdentity(customDebug, musicApp, "debug"))
        assertFalse(CliRunConfigurationGenerator.targetsDifferentBuildVariant(customDebug, musicApp, "debug"))
        assertTrue(
            CliRunConfigurationGenerator.targetsDifferentBuildVariant(
                "./gradlew :app:musicApp:assembleRelease",
                musicApp,
                "debug",
            ),
        )
        assertFalse(
            CliRunConfigurationGenerator.targetsDifferentBuildVariant(
                "./gradlew :app:musicApp:customTask",
                musicApp,
                "debug",
            ),
        )
    }

    @Test
    fun `build identity prefers the longest known variant suffix`() {
        val projectDir = temporaryFolder.newFolder("longest_variant_suffix")
        val app = applicationModule(projectDir, "app", "debug").copy(
            variants = listOf(Variant("debug", null), Variant("paidDebug", null)),
        )

        assertEquals(
            "paidDebug",
            CliRunConfigurationGenerator.encodedBuildVariant("./gradlew :app:assemblePaidDebug", app),
        )
        assertFalse(CliRunConfigurationGenerator.matchesBuildIdentity("./gradlew :app:assemblePaidDebug", app, "debug"))
        assertTrue(CliRunConfigurationGenerator.targetsDifferentBuildVariant("./gradlew :app:assemblePaidDebug", app, "debug"))
    }

    @Test
    fun `generated profile identity rejects custom commands`() {
        val projectDir = temporaryFolder.newFolder("generated_profile_identity")
        val app = applicationModule(projectDir, "app", "release").copy(
            variants = listOf(Variant("debug", null), Variant("release", null)),
        )

        assertEquals(
            "debug",
            CliRunConfigurationGenerator.findGeneratedConfiguration("./gradlew :app:assembleDebug", app)?.variant,
        )
        assertNull(CliRunConfigurationGenerator.findGeneratedConfiguration("./gradlew :app:uploadDebug", app))
        assertNull(CliRunConfigurationGenerator.findGeneratedConfiguration("./gradlew :app:assembleDebug --offline", app))
    }

    @Test
    fun `recent successful build has priority over project info fallback`() {
        val projectDir = temporaryFolder.newFolder("recent_build_project")
        val projectInfo = projectInfo(applicationModule(projectDir, "app", "debug"))
        val recent = configuration(id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84", moduleName = "paid", variant = "paidRelease")

        val actual = CliRunConfigurationGenerator.generate(projectInfo, recentSuccessfulBuild = recent, generatedAt = 300L)

        assertEquals(recent, actual)
    }

    @Test
    fun `configuration collection and current pointer round trip`() {
        val projectDir = temporaryFolder.newFolder("store_project")
        val pathManager = JuggPathManager(projectDir)
        val store = CliRunConfigurationStore(pathManager)
        val first = configuration(id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84", moduleName = "app", variant = "debug")
        val second = configuration(id = "2d257e92-3d76-4c41-a792-93ac08a6d73f", moduleName = "demo", variant = "release")

        store.save(first)
        store.save(second)
        store.select(second.id)

        assertEquals(listOf(first, second).sortedBy { it.id }, store.loadAll().sortedBy { it.id })
        assertEquals(second, store.loadCurrent())
        assertTrue(pathManager.runConfigurationsDir.resolve("${first.id}.json").isFile)
        assertTrue(pathManager.currentRunConfigurationFile.isFile)
    }

    @Test
    fun `customized remote sync exclude patterns survive compile option round trip`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("exclude_patterns_round_trip"))
        val projectDir = pathManager.projectDir
        val projectInfo = projectInfo(applicationModule(projectDir, "app", "debug"))
        val shared = configuration(id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84", moduleName = "app", variant = "debug")
            .copy(
                remoteSyncExcludePatterns = "local-temp/**;**/*.keystore",
                isRemoteSyncExcludePatternsCustomized = true,
            )

        val options = shared.toCompileOptions(pathManager)

        assertEquals(listOf("local-temp/**", "**/*.keystore"), options.remoteSyncExcludePatterns)
        assertTrue(options.isRemoteSyncExcludePatternsCustomized)
        val restored = CliRunConfigurationGenerator.fromCompileOptions(shared, options, projectInfo, generatedAt = 20L)
        assertEquals(shared.remoteSyncExcludePatterns, restored.remoteSyncExcludePatterns)
        assertTrue(restored.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `customized empty remote sync exclude patterns stay empty instead of falling back to defaults`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("exclude_patterns_empty"))
        val shared = configuration(id = "2d257e92-3d76-4c41-a792-93ac08a6d73f", moduleName = "app", variant = "debug")
            .copy(remoteSyncExcludePatterns = "", isRemoteSyncExcludePatternsCustomized = true)

        val options = shared.toCompileOptions(pathManager)

        assertTrue(options.isRemoteSyncExcludePatternsCustomized)
        assertTrue(options.effectiveRemoteSyncExcludePatterns.isEmpty())
        assertTrue(options.copy(isRemoteSyncExcludePatternsCustomized = false).effectiveRemoteSyncExcludePatterns.isNotEmpty())
    }

    @Test
    fun `schema version 1 json without customized flag keeps patterns and reads as default`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("legacy_exclude_json"))
        val store = CliRunConfigurationStore(pathManager)
        val id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84"
        val json = JsonParser.parseString(CliRunConfigurationSerializer().serialize(
            configuration(id = id, moduleName = "app", variant = "debug").copy(remoteSyncExcludePatterns = "legacy/**"),
        )).asJsonObject.apply { remove("isRemoteSyncExcludePatternsCustomized") }.toString()
        pathManager.runConfigurationsDir.mkdirs()
        File(pathManager.runConfigurationsDir, "$id.json").writeText(json)

        val loaded = store.load(id)!!

        assertEquals("legacy/**", loaded.remoteSyncExcludePatterns)
        assertFalse(loaded.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `customized remote sync exclude patterns parse newlines commas comments and normalize separators`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("exclude_patterns_multiline"))
        val shared = configuration(id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84", moduleName = "app", variant = "debug")
            .copy(
                remoteSyncExcludePatterns = "# comment line\nlocal-temp\\cache/**\r\n**/*.keystore, build-cache/; # ignored\n  logs/**  ",
                isRemoteSyncExcludePatternsCustomized = true,
            )

        val options = shared.toCompileOptions(pathManager)

        assertEquals(
            listOf("local-temp/cache/**", "**/*.keystore", "build-cache/", "logs/**"),
            options.remoteSyncExcludePatterns,
        )
        assertTrue(options.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `customized remote sync exclude patterns reject unsafe entries and ignore them when uncustomized`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("exclude_patterns_unsafe"))
        val base = configuration(id = "2d257e92-3d76-4c41-a792-93ac08a6d73f", moduleName = "app", variant = "debug")

        listOf("../shared/**", "foo'bar", "foo\"bar", "C:/temp/**").forEach { unsafePattern ->
            val customized = base.copy(
                remoteSyncExcludePatterns = unsafePattern,
                isRemoteSyncExcludePatternsCustomized = true,
            )
            assertThrows(JuggException::class.java) {
                customized.toCompileOptions(pathManager)
            }
        }

        val uncustomized = base.copy(
            remoteSyncExcludePatterns = "../ignored-when-default/**",
            isRemoteSyncExcludePatternsCustomized = false,
        )
        val options = uncustomized.toCompileOptions(pathManager)
        assertTrue(options.remoteSyncExcludePatterns.isEmpty())
        assertEquals(getDefaultRemoteSyncExcludePatterns(), options.effectiveRemoteSyncExcludePatterns)
    }

    @Test
    fun `custom apk install and sign scripts round trip through json and compile options`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("custom_apk_scripts_round_trip"))
        val projectInfo = projectInfo(applicationModule(pathManager.projectDir, "app", "debug"))
        val store = CliRunConfigurationStore(pathManager)
        val base = configuration(id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84", moduleName = "app", variant = "debug")
        val compileOptions = base.toCompileOptions(pathManager).copy(
            enableCustomApkInstallScript = true,
            customApkInstallScript = "./scripts/install_system_apk.sh",
            enableCustomApkSignScript = true,
            customApkSignScript = "./scripts/sign_apk.sh",
        )

        val persisted = CliRunConfigurationGenerator.fromCompileOptions(base, compileOptions, projectInfo, generatedAt = 25L)
        store.save(persisted)
        val loaded = store.load(persisted.id)!!
        val restored = loaded.toCompileOptions(pathManager)

        assertTrue(restored.enableCustomApkInstallScript)
        assertEquals("./scripts/install_system_apk.sh", restored.customApkInstallScript)
        assertTrue(restored.enableCustomApkSignScript)
        assertEquals("./scripts/sign_apk.sh", restored.customApkSignScript)
        assertFalse(loaded.toString().contains("./scripts/install_system_apk.sh"))
        assertFalse(loaded.toString().contains("./scripts/sign_apk.sh"))
        assertFalse(restored.toSafeString().contains("./scripts/install_system_apk.sh"))
        assertFalse(restored.toSafeString().contains("./scripts/sign_apk.sh"))
    }

    @Test
    fun `schema version 1 json without custom apk script fields deserializes with safe defaults`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("legacy_custom_scripts_json"))
        val store = CliRunConfigurationStore(pathManager)
        val id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84"
        val legacyJson = JsonParser.parseString(
            CliRunConfigurationSerializer().serialize(
                configuration(id = id, moduleName = "app", variant = "debug").copy(isRemoteCompile = false),
            ),
        ).asJsonObject.apply {
            remove("enableCustomApkInstallScript")
            remove("customApkInstallScript")
            remove("enableCustomApkSignScript")
            remove("customApkSignScript")
        }.toString()
        pathManager.runConfigurationsDir.mkdirs()
        File(pathManager.runConfigurationsDir, "$id.json").writeText(legacyJson)

        val loaded = store.load(id)!!
        assertFalse(loaded.enableCustomApkInstallScript)
        assertEquals("", loaded.customApkInstallScript)
        assertFalse(loaded.enableCustomApkSignScript)
        assertEquals("", loaded.customApkSignScript)
        val options = loaded.toCompileOptions(pathManager)

        assertFalse(options.enableCustomApkInstallScript)
        assertEquals("", options.customApkInstallScript)
        assertFalse(options.enableCustomApkSignScript)
        assertEquals("", options.customApkSignScript)
        options.checkConfig()
    }

    @Test
    fun `build identity prefers the generated command over project info`() {
        val projectDir = temporaryFolder.newFolder("identity_order")
        val projectInfo = projectInfo(applicationModule(projectDir, "app", "debug"))

        assertEquals(
            "paid" to "paidRelease",
            CliRunConfigurationGenerator.resolveBuildIdentity(projectInfo, "./gradlew :paid:assemblePaidRelease"),
        )
        assertEquals(
            "app" to "debug",
            CliRunConfigurationGenerator.resolveBuildIdentity(projectInfo, "./gradlew :app:assembleDebug"),
        )
    }

    @Test
    fun `build identity falls back to the confirmed identity and never fabricates one`() {
        val projectDir = temporaryFolder.newFolder("identity_without_application")
        val unknownModule = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Unknown,
            projectRootDir = projectDir,
            moduleRootDir = File(projectDir, "app"),
            buildVariant = "debug",
        )
        val projectInfo = projectInfo(unknownModule)

        assertEquals(
            "app" to "debug",
            CliRunConfigurationGenerator.resolveBuildIdentity(projectInfo, "./gradlew :app:assembleDebug"),
        )
        assertEquals(
            "app" to "debug",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                projectInfo,
                "./gradlew :app:deployDebug",
                "app" to "debug",
            ),
        )
        assertNull(CliRunConfigurationGenerator.resolveBuildIdentity(projectInfo, "./gradlew :app:deployDebug"))
    }

    @Test
    fun `build identity resolves generated commands with underscore variants`() {
        val projectDir = temporaryFolder.newFolder("identity_underscore_variants")
        val appProjectInfo = projectInfo(applicationModule(projectDir, "app", "debug"))
        val unknownProjectInfo = projectInfo(
            ModuleInfo.virtualModule.copy(
                name = "app",
                moduleType = ModuleInfo.Type.Unknown,
                projectRootDir = projectDir,
                moduleRootDir = File(projectDir, "app"),
                buildVariant = "debug",
            ),
        )

        assertEquals(
            "feature_home" to "cn_storeDebug",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                appProjectInfo,
                "./gradlew :feature_home:assembleCn_storeDebug",
            ),
        )
        assertEquals(
            "app" to "app_v2Release",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                appProjectInfo,
                "./gradlew :app:assembleApp_v2Release",
            ),
        )
        assertEquals(
            "feature_home" to "cn_storeDebug",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :feature_home:assembleCn_storeDebug",
            ),
        )
        assertEquals(
            "app" to "pro_v2Release",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :app:assemblePro_v2Release",
            ),
        )
        assertNull(
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew assembleCn_storeDebug",
            ),
        )
        assertNull(
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :app:assembleCn_storeDebug --offline",
            ),
        )
        assertNull(
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :app:assembleCn_storeDebug;id",
            ),
        )
    }

    @Test
    fun `build identity resolves generated commands with hyphenated variants`() {
        val projectDir = temporaryFolder.newFolder("identity_hyphenated_variants")
        val appProjectInfo = projectInfo(applicationModule(projectDir, "app", "debug"))
        val unknownProjectInfo = projectInfo(
            ModuleInfo.virtualModule.copy(
                name = "launcher.dev",
                moduleType = ModuleInfo.Type.Unknown,
                projectRootDir = projectDir,
                moduleRootDir = File(projectDir, "launcher/dev"),
                buildVariant = "api-devDebug",
            ),
        )

        assertEquals(
            "launcher.dev" to "api-devDebug",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                appProjectInfo,
                "./gradlew :launcher:dev:assembleApi-devDebug",
            ),
        )
        assertEquals(
            "launcher.dev" to "api-devDebug",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :launcher:dev:assembleApi-devDebug",
            ),
        )
        assertEquals(
            "app" to "pre-prodRelease",
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :app:assemblePre-prodRelease",
            ),
        )
        assertNull(
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :app:assemble-Debug",
            ),
        )
        assertNull(
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew assembleApi-devDebug",
            ),
        )
        assertNull(
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :launcher:dev:assembleApi-devDebug --offline",
            ),
        )
        assertNull(
            CliRunConfigurationGenerator.resolveBuildIdentity(
                unknownProjectInfo,
                "./gradlew :launcher:dev:assembleApi-devDebug;id",
            ),
        )
    }

    @Test
    fun `safe description never exposes remote password`() {
        val configuration = configuration(id = "014f6d67-28c7-4a25-bd8d-7bd467cb9a84", moduleName = "app", variant = "debug")
        val pathManager = JuggPathManager(temporaryFolder.newFolder("safe_description"))

        assertFalse(configuration.toString().contains("secret-password"))
        assertFalse(configuration.toString().contains(configuration.compileCommand))
        assertFalse(configuration.toString().contains(configuration.environmentVariables))
        assertTrue(configuration.toString().contains("has_password"))
        val compileOptionsDescription = configuration.toCompileOptions(pathManager).toSafeString()
        assertFalse(compileOptionsDescription.contains(configuration.compileCommand))
        assertFalse(compileOptionsDescription.contains("secret-password"))
    }

    private fun projectInfo(vararg modules: ModuleInfo): JuggProjectInfo {
        return JuggProjectInfo(linkedMapOf(*modules.map { it.name to it }.toTypedArray()), agpR8Classpath = null)
    }

    private fun applicationModule(projectDir: File, name: String, variant: String): ModuleInfo {
        val moduleDir = File(projectDir, name)
        return ModuleInfo.virtualModule.copy(
            name = name,
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = moduleDir,
            buildVariant = variant,
            buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, variant, buildDirRelativePath = ""),
        )
    }

    private fun configuration(id: String, moduleName: String, variant: String): CliRunConfiguration {
        return CliRunConfiguration(
            id = id,
            name = "$moduleName $variant",
            generatedBy = "idea",
            generatedAt = 10L,
            moduleName = moduleName,
            variant = variant,
            buildTarget = BuildTarget.APP,
            compileCommand = "./gradlew :$moduleName:assemble${variant.replaceFirstChar { it.uppercase() }}",
            outputApkName = "$moduleName/build/outputs/apk/$variant/*.apk",
            isRemoteCompile = true,
            remoteSshPassword = "secret-password",
            environmentVariables = "TOKEN=secret-token",
        )
    }
}
