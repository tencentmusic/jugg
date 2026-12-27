/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.sickworm.intellij.jugg.apk

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.manifest.ManifestActivityInfo
import com.sickworm.intellij.jugg.apk.manifest.NodeActivity
import java.util.stream.Collectors

/**
 * Copied from DefaultApkActivityLocator in Android Plugin
 */
class DefaultApkActivityLocator(val logger: Logger) {

    fun computeDefaultActivityFromApks(manifest: ManifestActivityInfo): String? {
        val activities = manifest.activities()
        val defaultActivityName = computeDefaultActivity(activities)

        // Useful information to investigate bug reports
        if (defaultActivityName == null) {
            val errorMessage = StringBuilder("Unable to find Default Activity in:\n")
            printActivities(activities, errorMessage)
            logger.debug(errorMessage.toString())
        }
        return defaultActivityName
    }

    /**
     * Returns the qualified name of the first activity that declares MAIN with HOME.
     */
    fun computeHomeActivity(manifest: ManifestActivityInfo): String? {
        return manifest.activities()
            .firstOrNull { isStartableActivity(it) && isHomeActivity(it) }
            ?.qualifiedName
    }

    private fun isStartableActivity(activity: NodeActivity): Boolean {
        return activity.isEnabled &&
                activity.exported == true &&
                !activity.qualifiedName.isNullOrEmpty()
    }

    private fun isHomeActivity(activity: NodeActivity): Boolean {
        return activity.hasAction("android.intent.action.MAIN") &&
                activity.hasCategory("android.intent.category.HOME")
    }

    private fun printActivities(activities: List<NodeActivity>, message: StringBuilder) {
        for (activity in activities) {
            message.append("  ${activity.qualifiedName}:\n")
            for (intent in activity.intentFilters) {
                for (action in intent.actions) {
                    message.append("    $action\n")
                }
                for (category in intent.categories) {
                    message.append("    $category\n")
                }
            }
        }
    }

    private fun computeDefaultActivity(activities: List<NodeActivity>): String? {
        val launchableActivities = getLaunchableActivities(activities)
        if (launchableActivities.isEmpty()) {
            return null
        }
        if (launchableActivities.size == 1) {
            return launchableActivities[0].qualifiedName
        }

        // Match Android PackageManager resolution: higher intent-filter priority wins first.
        val maxPriority = launchableActivities.maxOf { launcherIntentPriority(it) }
        val topPriorityLaunchers = launchableActivities.filter { launcherIntentPriority(it) == maxPriority }
        if (topPriorityLaunchers.size == 1) {
            return topPriorityLaunchers[0].qualifiedName
        }

        // Prefer the launcher which has the CATEGORY_DEFAULT intent filter among tied priorities.
        // https://code.google.com/p/android/issues/detail?id=67068
        val defaultLauncher = findDefaultLauncher(topPriorityLaunchers)
        return (defaultLauncher ?: topPriorityLaunchers[0]).qualifiedName
    }

    private fun getLaunchableActivities(allActivities: List<NodeActivity>): List<NodeActivity> {
        val launchableActivities = allActivities
            .stream()
            .filter { activity: NodeActivity ->
                isStartableActivity(activity) && containsLauncherIntent(activity)
            }
            .collect(Collectors.toList())
        if (launchableActivities.isEmpty() && logger.isDebugEnabled()) {
            logger.debug("No launchable activities found, total # of activities: " + allActivities.size)
            allActivities
                .forEach { wrapper: NodeActivity ->
                    logger.debug(
                        String.format(
                            "activity: %1\$s, isEnabled: %2\$s, exported: %3\$s, containsLauncherIntent: %4\$s",
                            wrapper.qualifiedName,
                            wrapper.isEnabled,
                            wrapper.exported,
                            containsLauncherIntent(wrapper)
                        )
                    )
                }
        }
        return launchableActivities
    }

    private fun findDefaultLauncher(launcherActivities: List<NodeActivity>): NodeActivity? {
        for (activity in launcherActivities) {
            if (activity.hasCategory("android.intent.category.DEFAULT")) {
                return activity
            }
        }
        return null
    }

    private fun launcherIntentPriority(activity: NodeActivity): Int {
        return activity.intentFilters
            .filter { isLauncherIntentFilter(it) }
            .maxOfOrNull { it.priority }
            ?: 0
    }

    private fun isLauncherIntentFilter(filter: com.sickworm.intellij.jugg.apk.manifest.IntentFilter): Boolean {
        return filter.hasAction("android.intent.action.MAIN") &&
                (filter.hasCategory("android.intent.category.LAUNCHER") ||
                        filter.hasCategory("android.intent.category.LEANBACK_LAUNCHER"))
    }

    private fun containsLauncherIntent(activity: NodeActivity): Boolean {
        return activity.intentFilters.any { isLauncherIntentFilter(it) }
    }

}