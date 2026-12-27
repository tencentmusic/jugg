package com.sickworm.intellij.jugg.gradle.script

import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.plugins.ExtensionContainer
import org.gradle.api.plugins.ExtraPropertiesExtension
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals

/**
 * L1 tests for AGP 9+ variant collection via androidComponents.onVariants,
 * verifying signingConfigName resolution precedence (buildType > productFlavors > defaultConfig).
 */
class GradleVariantCollectorTest {

    @Test
    fun registerAndroidComponentsVariants_resolvesSigningConfigFromBuildTypeFlavorsAndDefaultConfig() {
        val extras = mutableMapOf<String, Any?>()
        val extraProperties = mock<ExtraPropertiesExtension>()
        whenever(extraProperties.has(any())).thenAnswer { extras.containsKey(it.getArgument(0)) }
        whenever(extraProperties.get(any())).thenAnswer { extras[it.getArgument(0)] }
        whenever(extraProperties.set(any(), any())).thenAnswer {
            extras[it.getArgument(0)] = it.getArgument(1)
            Unit
        }

        val rootExtensions = mock<ExtensionContainer>()
        whenever(rootExtensions.extraProperties).thenReturn(extraProperties)
        val rootProject = mock<Project>()
        whenever(rootProject.extensions).thenReturn(rootExtensions)

        val variants = listOf(
            FakeAgp9Variant("freeDebug", "debug", listOf("tier" to "free"), 24, false),
            FakeAgp9Variant("paidRelease", "release", listOf("tier" to "paid"), 24, true),
            FakeAgp9Variant("qaRelease", "qaRelease", emptyList(), 24, true),
            FakeAgp9Variant("customStage", "stage", listOf("tier" to "paid"), 26, false),
            FakeAgp9Variant("fallbackStage", "stage", listOf("tier" to "free"), 26, false),
        )
        val androidExt = FakeAndroidExtension(
            buildTypes = listOf(
                FakeNamedSigningHolder("debug", FakeSigningConfig("debug")),
                FakeNamedSigningHolder("release", FakeSigningConfig("release")),
                FakeNamedSigningHolder("qaRelease", FakeSigningConfig("release")),
                FakeNamedSigningHolder("stage", null),
            ),
            productFlavors = listOf(
                FakeNamedSigningHolder("free", null),
                FakeNamedSigningHolder("paid", FakeSigningConfig("paidSigning")),
            ),
            defaultConfig = FakeNamedSigningHolder("defaultConfig", FakeSigningConfig("defaultSigning")),
        )

        val projectExtensions = mock<ExtensionContainer>()
        whenever(projectExtensions.findByName("androidComponents")).thenReturn(FakeAndroidComponents(variants))
        whenever(projectExtensions.findByName("android")).thenReturn(androidExt)
        val appProject = mock<Project>()
        whenever(appProject.path).thenReturn(":app")
        whenever(appProject.extensions).thenReturn(projectExtensions)

        registerAndroidComponentsVariants(rootProject, appProject)
        val collected = getCollectedAndroidVariants(rootProject, appProject)

        assertEquals(
            mapOf(
                "freeDebug" to "debug",
                "paidRelease" to "release",
                "qaRelease" to "release",
                "customStage" to "paidSigning",
                "fallbackStage" to "defaultSigning",
            ),
            collected.associate { it.name to it.signingConfigName },
        )
        assertEquals(
            mapOf(
                "freeDebug" to "24",
                "paidRelease" to "24",
                "qaRelease" to "24",
                "customStage" to "26",
                "fallbackStage" to "26",
            ),
            collected.associate { it.name to it.minSdkVersion },
        )
        assertEquals(
            mapOf(
                "freeDebug" to false,
                "paidRelease" to true,
                "qaRelease" to true,
                "customStage" to false,
                "fallbackStage" to false,
            ),
            collected.associate { it.name to it.minifyEnabled },
        )
    }

    @Test
    fun registerAndroidComponentsVariants_returnsNullSigningConfigForLibraryWithoutSigningConfig() {
        val extras = mutableMapOf<String, Any?>()
        val extraProperties = mock<ExtraPropertiesExtension>()
        whenever(extraProperties.has(any())).thenAnswer { extras.containsKey(it.getArgument(0)) }
        whenever(extraProperties.get(any())).thenAnswer { extras[it.getArgument(0)] }
        whenever(extraProperties.set(any(), any())).thenAnswer {
            extras[it.getArgument(0)] = it.getArgument(1)
            Unit
        }

        val rootExtensions = mock<ExtensionContainer>()
        whenever(rootExtensions.extraProperties).thenReturn(extraProperties)
        val rootProject = mock<Project>()
        whenever(rootProject.extensions).thenReturn(rootExtensions)

        val variants = listOf(
            FakeAgp9Variant("debug", "debug", emptyList(), 21, false),
            FakeAgp9Variant("release", "release", emptyList(), 21, false),
        )
        val libraryExt = FakeLibraryExtension(
            buildTypes = listOf(FakeLibraryBuildType("debug"), FakeLibraryBuildType("release")),
        )

        val projectExtensions = mock<ExtensionContainer>()
        whenever(projectExtensions.findByName("androidComponents")).thenReturn(FakeAndroidComponents(variants))
        whenever(projectExtensions.findByName("android")).thenReturn(libraryExt)
        val libProject = mock<Project>()
        whenever(libProject.path).thenReturn(":lib")
        whenever(libProject.extensions).thenReturn(projectExtensions)

        registerAndroidComponentsVariants(rootProject, libProject)
        val collected = getCollectedAndroidVariants(rootProject, libProject)

        assertEquals(
            mapOf("debug" to null, "release" to null),
            collected.associate { it.name to it.signingConfigName },
        )
    }

    private class FakeAndroidComponents(private val variants: List<Any>) {
        @Suppress("unused")
        fun selector(): Any = Any()

        @Suppress("unused", "UNUSED_PARAMETER")
        fun onVariants(selector: Any, callback: Action<Any>) {
            variants.forEach { callback.execute(it) }
        }
    }

    private class FakeMinSdk(val apiLevel: Int)

    private class FakeAgp9Variant(
        val name: String,
        val buildType: String?,
        val productFlavors: List<Pair<String, String>>,
        minSdkApiLevel: Int,
        val isMinifyEnabled: Boolean,
    ) {
        val minSdk = FakeMinSdk(minSdkApiLevel)
    }

    private class FakeSigningConfig(val name: String)

    private class FakeNamedSigningHolder(
        val name: String,
        val signingConfig: FakeSigningConfig?,
    )

    private class FakeAndroidExtension(
        val buildTypes: List<FakeNamedSigningHolder>,
        val productFlavors: List<FakeNamedSigningHolder>,
        val defaultConfig: FakeNamedSigningHolder,
    )

    private class FakeLibraryBuildType(val name: String)

    private class FakeLibraryExtension(
        val buildTypes: List<FakeLibraryBuildType>,
    )
}
