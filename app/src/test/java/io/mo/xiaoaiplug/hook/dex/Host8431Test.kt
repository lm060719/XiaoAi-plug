package io.mo.xiaoaiplug.hook.dex

import org.junit.Assert.*
import org.junit.Test

class Host8431Test {
    private val api = HostApi(508004031L)

    @Test fun aliasesAreLimitedToVerifiedBuild() {
        for (version in listOf(0L, 508002062L, 508004032L)) {
            val other = HostApi(version)
            assertFalse(other.is8431)
            assertEquals("processed", other["processed"])
            assertEquals("addCard", other.floatAdd)
            assertEquals("stop", other.streamStop)
        }
        assertNotEquals(api.flowAdd, api.floatAdd)
        assertNotEquals(api.operationDialogId, api["getDialogId"])
    }

    @Test fun checksAllSymbolsIncludingOptionalPlayback() {
        val seen = mutableSetOf<String>()
        val result = scan8431(api) { seen += it; true }
        assertEquals(TargetSymbols().getDetailedList().map { it.key }.toSet(), result.states.keys)
        assertTrue(result.cacheable)
        assertTrue("Lw80/c;->a(Lcom/xiaomi/ai/api/common/Instruction;)Z" in seen)
        assertTrue("Lpi0/v1;->q(Ljava/lang/String;)Ljava/lang/String;" in seen)
        assertTrue("Lcom/xiaomi/voiceassistant/instruction/utils/IntentUtilsWrapper;->startActivitySafely(Landroid/content/Intent;)I" in seen)
    }

    @Test fun missingMethodDisablesOnlyItsFeature() {
        val result = scan8431(api) { it != "Lpi0/r1;->q(Ljava/lang/String;)Ljava/lang/String;" }
        assertFalse(result.cacheable)
        assertEquals("", result.symbols.toastStreamPlayerClass)
        assertEquals(SymbolState.NOT_FOUND, result.states["toastStreamPlayerClass"]?.state)
        assertEquals("pi0.v1", result.symbols.streamingTtsClass)
    }

    @Test fun optionalScanFailureDoesNotDisableWholeAnswerPlayback() {
        val result = scan8431(api) {
            if (it.startsWith("Lg90/a0;")) error("missing registry")
            true
        }
        assertTrue(result.cacheable)
        assertEquals("", result.symbols.miClawRegistryClass)
        assertEquals(SymbolState.ERROR, result.states["miClawRegistryClass"]?.state)
        assertEquals("pi0.r1", result.symbols.toastStreamPlayerClass)
    }
}
