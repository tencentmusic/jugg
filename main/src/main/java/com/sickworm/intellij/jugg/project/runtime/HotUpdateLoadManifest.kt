package com.sickworm.intellij.jugg.project.runtime

import com.sickworm.intellij.jugg.ide.logic.PluginVersionComparator

/**
 * Describes the complete shared runtime jar set for one embedded build.
 */
data class HotUpdateLoadManifest(
    val baseEmbeddedBuildTime: String,
    val jarFileNames: List<String>,
)

/** Describes the complete standalone runtime snapshot selected at daemon startup. */
data class StandaloneHotUpdateManifest(
    val schemaVersion: Int,
    val runtimeApiVersion: Int,
    val bootstrapApiVersion: Int,
    val targetVersion: String,
    val releaseBuildId: String,
    val releaseChannel: String,
    val toolingReleaseBuildId: String,
    val managedBy: String,
    val jarFileNames: List<String>,
    val jarSha256: Map<String, String>,
) {
    /** Returns true when a candidate standalone build is strictly newer than this active snapshot. */
    fun isOlderThan(candidateVersion: String, candidateBuildId: String): Boolean {
        val versionCompare = PluginVersionComparator.compare(candidateVersion, targetVersion)
        if (versionCompare != 0) {
            return versionCompare > 0
        }
        return candidateBuildId > releaseBuildId
    }
}
