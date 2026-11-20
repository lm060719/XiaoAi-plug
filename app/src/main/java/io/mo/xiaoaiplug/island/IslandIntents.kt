package io.mo.xiaoaiplug.island

/** 岛/通知和宿主之间的固定名字。 */
object IslandIntents {
    const val HOST_PACKAGE = "com.miui.voiceassist"
    const val SELF_PACKAGE = "io.mo.xiaoaiplug"

    const val ACTION_STOP = "io.mo.xiaoaiplug.island.STOP"
    const val ACTION_SUPPLEMENT_TEXT = "io.mo.xiaoaiplug.island.SUPPLEMENT_TEXT"
    const val KEY_SUPPLEMENT = "island_supplement"

    /** 模块自己的签名权限：只有本模块能往宿主进程塞补充文本。 */
    const val PERMISSION_INJECT = "io.mo.xiaoaiplug.permission.INJECT"

    const val SUPPLEMENT_ACTIVITY = "io.mo.xiaoaiplug.island.IslandSupplementActivity"
    const val HYPER_PACKAGE = "io.github.hyperisland"
    const val SYSTEMUI_PACKAGE = "com.android.systemui"
}
