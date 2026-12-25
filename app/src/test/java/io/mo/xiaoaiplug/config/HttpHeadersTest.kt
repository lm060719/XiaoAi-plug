package io.mo.xiaoaiplug.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpHeadersTest {
    @Test
    fun usesFirstSeparatorWithMixedColons() {
        assertEquals(mapOf("Referer" to "https://example.com:443", "X" to "a：b"),
            HttpHeaders.parse("Referer：https://example.com:443\nX: a：b"))
    }


    @Test
    fun blankInputHasNoHeaders() {
        assertTrue(HttpHeaders.parse("").isEmpty())
        assertTrue(HttpHeaders.parse("   \n\n  ").isEmpty())
    }

    @Test
    fun parsesKeyValueLines() {
        val headers = HttpHeaders.parse(
            """
            Authorization: Bearer sk-test
            x-opencode-session: 1f2e3d
            """.trimIndent()
        )
        assertEquals("Bearer sk-test", headers["Authorization"])
        assertEquals("1f2e3d", headers["x-opencode-session"])
    }

    @Test
    fun keepsColonsInsideValues() {
        val headers = HttpHeaders.parse("Referer: https://example.com/a:b?c=d")
        assertEquals("https://example.com/a:b?c=d", headers["Referer"])
    }

    @Test
    fun trimsWhitespaceAndIgnoresMalformedLines() {
        val headers = HttpHeaders.parse(
            " X-Test :  value with spaces  \nno-colon-here\n: empty-key\nX-Other:ok"
        )
        assertEquals("value with spaces", headers["X-Test"])
        assertEquals("ok", headers["X-Other"])
        assertEquals(2, headers.size)
    }

    @Test
    fun acceptsFullWidthColon() {
        val headers = HttpHeaders.parse("x-opencode-session：abc-123")
        assertEquals("abc-123", headers["x-opencode-session"])
    }

    @Test
    fun parsesJsonObject() {
        val headers = HttpHeaders.parse("""{"Authorization":"Bearer x","x-opencode-session":"abc"}""")
        assertEquals("Bearer x", headers["Authorization"])
        assertEquals("abc", headers["x-opencode-session"])
    }

    @Test
    fun duplicateKeysLastOneWins() {
        val headers = HttpHeaders.parse(
            """
            X-Test: first
            X-Test: second
            """.trimIndent()
        )
        assertEquals("second", headers["X-Test"])
    }

    @Test
    fun mergeOverridesProviderDefaults() {
        val base = mutableMapOf(
            "Authorization" to "Bearer old",
            "anthropic-version" to "2023-06-01"
        )
        HttpHeaders.merge(base, "Authorization: Bearer new")
        assertEquals("Bearer new", base["Authorization"])
        assertEquals("2023-06-01", base["anthropic-version"])
    }
}
