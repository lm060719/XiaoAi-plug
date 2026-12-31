package io.mo.xiaoaiplug.hook.dex

private const val HOST = "com.xiaomi.voiceassistant."
private const val STRING = "Ljava/lang/String;"
private const val CARD = "Lcom/xiaomi/voiceassistant/card/p;"
private const val BIND = "(Landroid/content/Context;Landroidx/recyclerview/widget/RecyclerView\$ViewHolder;I)V"

/** 8.4.31.1515 混淆了方法名。逐项检查完整 DEX 签名，避免同名重载或伴生类误命中。 */
internal fun scan8431(api: HostApi, exists: (String) -> Boolean): DexScanResult {
    require(api.is8431)
    val values = TargetSymbols().toJson()
    val states = mutableMapOf<String, SymbolScan>()

    fun check(key: String, owner: String, vararg methods: String, value: String = owner) {
        val start = System.nanoTime()
        val missing = try {
            methods.firstOrNull { method ->
                val descriptor = if ("->" in method) method else {
                    val name = api[method.substringBefore('(')]
                    "L${owner.replace('.', '/')};->$name(${method.substringAfter('(')}"
                }
                !exists(descriptor)
            }
        } catch (e: Exception) {
            states[key] = SymbolScan(SymbolState.ERROR, detail = e.toString())
            return
        }
        val elapsed = (System.nanoTime() - start) / 1_000_000
        states[key] = if (missing == null) {
            values.put(key, value)
            SymbolScan(SymbolState.MATCHED, elapsed, "已验证: $value")
        } else SymbolScan(SymbolState.NOT_FOUND, elapsed, "未找到: $owner $missing")
    }

    check("operationManagerClass", HOST + "instruction.base.OperationManager",
        "setQueryInfo($STRING${STRING}Lorg/json/JSONObject;)V")
    check("intentUtilsWrapperClass", HOST + "instruction.utils.IntentUtilsWrapper",
        "Lcom/xiaomi/voiceassistant/instruction/utils/IntentUtilsWrapper;->startActivitySafely(Landroid/content/Intent;)I")
    check("rnCardClass", HOST + "instruction.card.TemplateReactNativeCard",
        "rnStartReceiveInstruction()V", "configCardPressMenu(Lorg/json/JSONObject;)V", "bindView$BIND")
    check("asrProcessorClass", "w80.c", "processed(Lcom/xiaomi/ai/api/common/Instruction;)Z")
    check("bridgeClass", "sf0.b", "sendStreamData($STRING$STRING)V")
    check("audioTrackManagerClass", "u90.f", "getMainAudioTrack()Lu90/f;",
        "getAudioTrackByName($STRING)Lu90/f;", "stopPlayAndClearQueue()V", "${api.trackStop}()V",
        "B([BI)V", "J(Lcom/xiaomi/voiceassist/baselibrary/engine/ITtsPlayCallback;I)V")
    check("toastStreamPlayerClass", "pi0.r1", "speakTts($STRING)$STRING", "stopPlay()V",
        "setPlayTtsConfig(Lcom/xiaomi/ai/api/Settings\$TtsConfig;)V")
    check("ttsBridgeClass", HOST + "h2", "${api.ttsInstance}()Lcom/xiaomi/voiceassistant/h2;",
        "${api.ttsStops.single()}()V")
    check("agentActionClass", "cq0.u0", "h(Lcom/xiaomi/ai/api/Agent\$Action;$STRING)Z")
    check("toastOperationClass", HOST + "instruction.impl.nf", "i1(I)$CARD", "j1(I)$CARD",
        "Lcom/xiaomi/voiceassistant/instruction/base/BaseOperation;->${api.operationDialogId}()$STRING")
    val nav = HOST + "instruction.impl.pg"
    check("uiNavOperationClass", nav, "B1()V")
    check("uiNavMethodName", nav, "B1()V", value = "B1")
    check("speakContentClass", HOST + "instruction.utils.n2", "addFragment($STRING$STRING)V", "clean()V")
    check("intentUtilsClass", HOST + "utils.n2", "startActivitySafely(Landroid/content/Intent;$STRING)I")
    check("chatDbManagerClass", HOST + "skills.model.chat.ChatDbManager",
        "${api.chatInstance}()Lcom/xiaomi/voiceassistant/skills/model/chat/ChatDbManager;",
        "recordToSpeak($STRING)V", "insert(Lov0/e;)Z", "Lov0/e;->${api["getIsSend"]}()I",
        "Lov0/e;->${api["getUserContent"]}()$STRING")
    check("flowToastCardClass", HOST + "instruction.card.stream.b", "<init>(I$STRING)V",
        "updateCardText($STRING)V", "bindView$BIND", "$CARD->${api["setDialogId"]}($STRING)V",
        "$CARD->${api["getDialogId"]}()$STRING",
        "$CARD->${api["getInsertPosition"]}()I", "$CARD->${api["isHistoryCard"]}()Z",
        "$CARD->${api["getCardName"]}()$STRING",
        "Lcom/xiaomi/voiceassistant/instruction/card/stream/b\$d;->${api["getToastTv"]}()Landroid/widget/TextView;")
    check("flowControllerClass", "wn0.q0", "${api.flowAdd}($CARD)V")
    check("floatManagerClass", HOST + "widget.x1", "${api.floatAdd}($CARD)V", "${api.floatReset}()V")
    check("settingsSwitchClass", HOST + "utils.p6", "change(Landroid/content/Context;${STRING}I)Z")
    check("streamingTtsClass", "pi0.v1", "onStreamStart($STRING)$STRING", "onTextReceived($STRING)V",
        "onStreamFinish()V", "${api.streamStop}()V")
    check("miClawRegistryClass", "g90.a0", "markMiClawResult($STRING)V", "b($STRING)Z")
    return DexScanResult(TargetSymbols.fromJson(values), states)
}
