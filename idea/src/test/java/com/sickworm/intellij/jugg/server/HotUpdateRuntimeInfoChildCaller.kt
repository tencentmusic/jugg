package com.sickworm.intellij.jugg.server

import com.sickworm.intellij.jugg.ide.logic.IdeaPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.runtime.PluginInfoReader

/** Simulates a hot-update runtime initializing the host-pinned platform API and querying RuntimeInfo. */
class HotUpdateRuntimeInfoChildCaller {

    fun pluginVersionFromChildClassLoader(): String {
        return PluginInfoReader.getPluginVersion()
    }

    fun compileTimestampFromChildClassLoader(): String {
        return PluginInfoReader.getPluginCompileTimestamp()
    }

    fun initPlatformApiAndGetRuntimeInfo(): RuntimeInfo {
        PlatformApi.impl = IdeaPlatformApi()
        return PlatformApi.getRuntimeInfo()
    }
}
