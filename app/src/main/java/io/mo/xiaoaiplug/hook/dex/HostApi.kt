package io.mo.xiaoaiplug.hook.dex

/** Only this exact host build uses these R8 names. Never guess them on later builds. */
internal class HostApi(version: Long) {
    val is8431 = version == 508004031L
    val queryCard = if (is8431) "com.xiaomi.voiceassistant.instruction.card.stream.a" else null
    val baseCard = if (is8431) "com.xiaomi.voiceassistant.card.p" else "com.xiaomi.voiceassistant.card.a"
    val operationDialogId = if (is8431) "a" else "getDialogId"
    val chatInstance = if (is8431) "r" else "getInstance"
    val ttsInstance = if (is8431) "t" else "getInstance"
    val flowAdd = if (is8431) "M" else "addCard"
    val floatAdd = if (is8431) "q1" else "addCard"
    val floatReset = if (is8431) "w9" else "resetUiStateAsCapsuleShow"
    val ttsStops = if (is8431) listOf("m0") else listOf("stopTTS", "stop", "stopPlay", "stopSpeak")
    val streamStop = if (is8431) "z" else "stop"
    val trackStop = if (is8431) "P" else "stop"
    val playback = if (is8431) setOf("B", "H", "I", "J", "K")
        else setOf("startPlay", "startGroupPlay", "resumePlay", "put")
    val actions = if (is8431) setOf("e", "h", "i") else setOf("executeActionsAsync", "execute")

    private val names = if (is8431) mapOf(
        "processed" to "a",
        "sendStreamData" to "C",
        "getMainAudioTrack" to "r",
        "getAudioTrackByName" to "n",
        "stopPlayAndClearQueue" to "T",
        "stopPlay" to "r",
        "speakTts" to "q",
        "setPlayTtsConfig" to "n",
        "clean" to "b",
        "addFragment" to "a",
        "change" to "b",
        "startActivitySafely" to "b0",
        "insert" to "s",
        "getIsSend" to "d",
        "getUserContent" to "j",
        "recordToSpeak" to "A",
        "updateCardText" to "K4",
        "getToastTv" to "R",
        "getCardName" to "L0",
        "getDialogId" to "S0",
        "setDialogId" to "m3",
        "getInsertPosition" to "Z0",
        "isHistoryCard" to "F1",
        "bindView" to "d0",
        "onCardAttached" to "c",
        "onCardDetached" to "a",
        "onCardInvisible" to "D2",
        "onCardRemoved" to "F2",
        "onCardVisible" to "G2",
        "configCardPressMenu" to "R",
        "rnStartReceiveInstruction" to "h",
        "markMiClawResult" to "c",
        "onStreamStart" to "q",
        "onTextReceived" to "r",
        "onStreamFinish" to "p",
        "show" to "w0",
        "releaseResources" to "v0"
    ) else emptyMap()

    operator fun get(name: String): String = names[name] ?: name
}
