package com.questcast.app.handoff

import com.questcast.app.protocol.CastProtocol

data class DisplayLaunchDecision(
    val requestedDisplayMode: String,
    val effectiveDisplayMode: String,
    val targetDisplayId: Int?,
    val fallbackUsed: Boolean,
    val note: String,
    val useShizukuVirtualDisplay: Boolean = false
)

/**
 * Policy for deciding whether a handed-off app should launch on a Shizuku shell-managed
 * single-app virtual display, an existing secondary display, or MIRROR mode.
 */
object VirtualDisplayLaunchPolicy {

    fun isSingleAppWindowSelectable(shizukuAvailable: Boolean): Boolean = shizukuAvailable

    fun normalizeMode(rawMode: String?): String {
        return if (rawMode.equals(CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP, ignoreCase = true)) {
            CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP
        } else {
            CastProtocol.DisplayMode.MIRROR
        }
    }

    fun resolve(
        requestedDisplayMode: String?,
        availableDisplayIds: List<Int>,
        defaultDisplayId: Int = 0,
        shizukuAvailable: Boolean = false
    ): DisplayLaunchDecision {
        val requested = normalizeMode(requestedDisplayMode)
        if (requested == CastProtocol.DisplayMode.MIRROR) {
            return DisplayLaunchDecision(
                requestedDisplayMode = CastProtocol.DisplayMode.MIRROR,
                effectiveDisplayMode = CastProtocol.DisplayMode.MIRROR,
                targetDisplayId = null,
                fallbackUsed = false,
                note = "全屏镜像模式启动",
                useShizukuVirtualDisplay = false
            )
        }

        if (shizukuAvailable) {
            return DisplayLaunchDecision(
                requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                effectiveDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                targetDisplayId = null,
                fallbackUsed = false,
                note = "通过稳定控制模式（Shizuku）创建单应用独立虚拟屏，手机主屏不受影响",
                useShizukuVirtualDisplay = true
            )
        }

        val secondaryIds = availableDisplayIds
            .filter { it != defaultDisplayId && it > 0 }
            .distinct()

        return if (secondaryIds.isNotEmpty()) {
            val targetId = secondaryIds.first()
            DisplayLaunchDecision(
                requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                effectiveDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                targetDisplayId = targetId,
                fallbackUsed = false,
                note = "已在独立虚拟/辅助屏 (#$targetId) 启动单应用",
                useShizukuVirtualDisplay = false
            )
        } else {
            DisplayLaunchDecision(
                requestedDisplayMode = CastProtocol.DisplayMode.VIRTUAL_SINGLE_APP,
                effectiveDisplayMode = CastProtocol.DisplayMode.MIRROR,
                targetDisplayId = null,
                fallbackUsed = true,
                note = "需要开启稳定控制模式（Shizuku），已降级为全屏镜像模式",
                useShizukuVirtualDisplay = false
            )
        }
    }
}
