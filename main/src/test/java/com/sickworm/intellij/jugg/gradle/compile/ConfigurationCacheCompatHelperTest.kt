package com.sickworm.intellij.jugg.gradle.compile

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConfigurationCacheCompatHelperTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `missing gradle properties or disabled configuration cache returns empty args`() {
        val emptyDir = folder.newFolder("no-props")
        assertEquals("", ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(emptyDir, "./gradlew assembleDebug"))

        File(emptyDir, "gradle.properties").writeText("org.gradle.configuration-cache=false\n")
        assertEquals("", ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(emptyDir, "./gradlew assembleDebug"))
    }

    @Test
    fun `new and legacy configuration cache properties emit matching disable flags`() {
        val newPropDir = folder.newFolder("new-prop")
        File(newPropDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(newPropDir, "./gradlew assembleDebug"),
        )

        val oldPropDir = folder.newFolder("old-prop")
        File(oldPropDir, "gradle.properties").writeText("org.gradle.unsafe.configuration-cache=true\n")
        assertEquals(
            " -Dorg.gradle.unsafe.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(oldPropDir, "./gradlew assembleDebug"),
        )
    }

    @Test
    fun `explicit configuration cache flag in compile command suppresses auto-disable`() {
        val dir = folder.newFolder("explicit")
        File(dir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")

        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                dir,
                "./gradlew assembleDebug -Dorg.gradle.configuration-cache=true",
            ),
        )
        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                dir,
                "./gradlew assembleDebug -Dorg.gradle.configuration-cache.problems=warn",
            ),
        )
    }
}
