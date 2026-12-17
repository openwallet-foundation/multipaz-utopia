package org.multipaz.server.common

import kotlinx.io.bytestring.ByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.multipaz.rpc.backend.Configuration
import java.io.File

/** Tests for `custom_footer_html` and combined `injectCustomHtml` injection. */
class CustomFooterHtmlTest {
    private fun inject(content: String, footerHtml: String?): String =
        injectCustomFooterHtml(
            ByteString(content.encodeToByteArray()),
            footerHtml
        ).toByteArray().decodeToString()

    @Test
    fun testInsertedBeforeClosingBodyTag() {
        assertEquals(
            "<html><head><title>t</title></head><body><main>hi</main><footer>f</footer></body></html>",
            inject(
                "<html><head><title>t</title></head><body><main>hi</main></body></html>",
                "<footer>f</footer>"
            )
        )
    }

    @Test
    fun testTagMatchIsCaseInsensitive() {
        assertEquals(
            "<BODY>X</BODY>",
            inject("<BODY></BODY>", "X")
        )
    }

    @Test
    fun testOnlyLastClosingBodyTagIsUsed() {
        assertEquals(
            "<body><script>var s = '</body>';</script>X</body>",
            inject("<body><script>var s = '</body>';</script></body>", "X")
        )
    }

    @Test
    fun testUnchangedWhenNotConfigured() {
        val page = "<html><body></body></html>"
        assertEquals(page, inject(page, null))
        assertEquals(page, injectCustomFooterHtml(page, null))
    }

    @Test
    fun testUnchangedWhenConfiguredValueIsBlank() {
        val page = "<html><body></body></html>"
        assertEquals(page, inject(page, "   "))
        assertEquals(page, injectCustomFooterHtml(page, "   "))
    }

    @Test
    fun testUnchangedWhenThereIsNoBodyTag() {
        val page = "<html><head></head></html>"
        assertEquals(page, inject(page, "<footer>x</footer>"))
    }

    @Test
    fun testUnchangedWhenContentIsShorterThanTheTag() {
        assertEquals("<p>", inject("<p>", "X"))
    }

    @Test
    fun testNonUtf8BytesArePreserved() {
        val latin1 = byteArrayOf(0x3C, 0x62, 0x6F, 0x64, 0x79, 0x3E)   // "<body>"
            .plus(0xE9.toByte())                                        // 'é' in ISO-8859-1
            .plus("</body>".encodeToByteArray())
        val result = injectCustomFooterHtml(ByteString(latin1), "X").toByteArray()
        val expected = byteArrayOf(0x3C, 0x62, 0x6F, 0x64, 0x79, 0x3E)
            .plus(0xE9.toByte())
            .plus("X".encodeToByteArray())
            .plus("</body>".encodeToByteArray())
        assertArrayEquals(expected, result)
    }

    @Test
    fun testInjectedHtmlIsEncodedAsUtf8() {
        val result = injectCustomFooterHtml(
            ByteString("<body></body>".encodeToByteArray()),
            "©"
        ).toByteArray()
        val expected = "<body>".encodeToByteArray()
            .plus(byteArrayOf(0xC2.toByte(), 0xA9.toByte()))
            .plus("</body>".encodeToByteArray())
        assertArrayEquals(expected, result)
    }

    @Test
    fun testInjectCustomHtmlAppliesBothHeadAndFooter() {
        val config = object : Configuration {
            override fun getValue(key: String): String? = when (key) {
                "custom_head_html" -> "<link rel=\"stylesheet\" href=\"a.css\">"
                "custom_footer_html" -> "<footer>Copyright</footer>"
                else -> null
            }
        }
        val html = "<html><head><title>t</title></head><body><p>hi</p></body></html>"
        assertEquals(
            "<html><head><title>t</title><link rel=\"stylesheet\" href=\"a.css\"></head>" +
                "<body><p>hi</p><footer>Copyright</footer></body></html>",
            injectCustomHtml(html, config)
        )
    }

    @Test
    fun testLoadedFromConfigFile() {
        val footer = "<footer>Copyright Linux Foundation Europe For web site terms of use, " +
            "trademark policy and other project policies please see " +
            "<a href=\"https://linuxfoundation.eu/en/policies\">https://linuxfoundation.eu/en/policies</a>.</footer>"
        val configFile = File.createTempFile("multipaz-footer-test", ".conf")
        try {
            val escaped = footer.replace("\"", "\\\"")
            configFile.writeText("""{"custom_footer_html": "$escaped"}""")
            val config = ServerConfiguration(arrayOf("-config", configFile.absolutePath))
            assertEquals(footer, config.customFooterHtml)
            val rendered = injectCustomHtml("<html><body><h1>Hi</h1></body></html>", config)
            assertEquals("<html><body><h1>Hi</h1>$footer</body></html>", rendered)
        } finally {
            configFile.delete()
        }
    }
}
