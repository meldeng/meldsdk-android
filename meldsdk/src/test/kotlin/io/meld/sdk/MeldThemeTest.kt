package io.meld.sdk

import android.view.ViewGroup
import io.meld.sdk.banxa.BanxaCheckoutPresenter
import io.meld.sdk.banxa.BanxaTheme
import io.meld.sdk.banxa.BanxaWebCheckoutPresenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The integrator's theme, from the public value to the stylesheet the Banxa card form is given.
 *
 * Two things must hold whatever the theme is: with no theme nothing about the form changes, and a
 * value the SDK cannot use is dropped on its own instead of failing the mount or reaching the page.
 */
class MeldThemeTest {

    private val full = MeldTheme(
        colors = MeldTheme.Colors(
            primary = "#E11D48", background = "#FFF7ED", text = "#3B0764", border = "#F59E0B", error = "#7C2D12",
        ),
        borderRadius = 20.0,
        fontFamily = "Georgia, serif",
    )

    private fun resolve(theme: MeldTheme?): Pair<MeldResolvedTheme?, List<String>> {
        val warnings = mutableListOf<String>()
        return MeldResolvedTheme.resolve(theme) { warnings += it } to warnings
    }

    // MARK: - Validation

    @Test
    fun `no theme and an empty theme both resolve to nothing`() {
        assertNull(resolve(null).first)
        assertEquals(null to emptyList<String>(), resolve(MeldTheme()))
    }

    @Test
    fun `a full theme resolves unchanged and without warnings`() {
        val (resolved, warnings) = resolve(full)
        assertEquals(
            MeldResolvedTheme("#E11D48", "#FFF7ED", "#3B0764", "#F59E0B", "#7C2D12", 20.0, "Georgia, serif"),
            resolved,
        )
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `every hex length is accepted and surrounding space is trimmed`() {
        val (resolved, warnings) = resolve(
            MeldTheme(MeldTheme.Colors(primary = " #abc ", background = "#ABCD", text = "#a1b2c3", border = "#A1B2C3D4")),
        )
        assertEquals(MeldResolvedTheme("#abc", "#ABCD", "#a1b2c3", "#A1B2C3D4"), resolved)
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `invalid values are dropped one by one and the rest still applies`() {
        val (resolved, warnings) = resolve(
            MeldTheme(
                colors = MeldTheme.Colors(
                    primary = "red", background = "rgb(0,0,0)", text = "#12345", border = "#F59E0B",
                    error = "#fff;} body{display:none",
                ),
                borderRadius = 500.0,
                fontFamily = "Arial; } * { display: none",
            ),
        )
        assertEquals(MeldResolvedTheme(border = "#F59E0B"), resolved)
        assertEquals(
            listOf("colors.primary", "colors.background", "colors.text", "colors.error", "borderRadius", "fontFamily"),
            warnings,
        )
    }

    @Test
    fun `radius bounds are inclusive and non-finite values are refused`() {
        assertEquals(0.0, resolve(MeldTheme(borderRadius = 0.0)).first?.borderRadius)
        assertEquals(64.0, resolve(MeldTheme(borderRadius = 64.0)).first?.borderRadius)
        listOf(-1.0, 64.5, Double.NaN, Double.POSITIVE_INFINITY).forEach {
            assertNull("$it must be refused", resolve(MeldTheme(borderRadius = it)).first)
        }
    }

    @Test
    fun `a font with a stray quote is refused with a warning`() {
        listOf("Inter\"", "'Open Sans", "'Open Sans\", serif", "Inter, 'Open' Sans'").forEach {
            val (resolved, warnings) = resolve(MeldTheme(fontFamily = it))
            assertNull("$it must be refused", resolved)
            assertEquals(listOf("fontFamily"), warnings)
        }
    }

    @Test
    fun `a font list may carry quotes but nothing that ends a declaration`() {
        val quoted = "'Helvetica Neue', \"Open Sans\", sans-serif"
        assertEquals(quoted, resolve(MeldTheme(fontFamily = quoted)).first?.fontFamily)
        listOf("", "   ", "url(x)", "a;b", "a{b}", "a</style>", "a\\b", "a\nb", "a".repeat(201)).forEach {
            assertNull("$it must be refused", resolve(MeldTheme(fontFamily = it)).first)
        }
    }

    // MARK: - JSON form (the React Native bridge)

    @Test
    fun `the map form reads the same shape the web SDK takes`() {
        val theme = MeldTheme.fromMap(
            mapOf(
                "colors" to mapOf(
                    "primary" to "#E11D48", "background" to "#FFF7ED", "text" to "#3B0764",
                    "border" to "#F59E0B", "error" to "#7C2D12",
                ),
                "borderRadius" to 20,
                "fontFamily" to "Georgia, serif",
            ),
        )
        assertEquals(full, theme)
    }

    @Test
    fun `the map form ignores unknown keys and wrong types`() {
        val theme = MeldTheme.fromMap(
            mapOf(
                "colors" to mapOf("primary" to 0xE11D48, "text" to "#3B0764", "shadow" to "#000"),
                "borderRadius" to "20",
                "fontFamily" to listOf("Georgia"),
                "spacing" to 4,
            ),
        )
        assertEquals(MeldTheme(MeldTheme.Colors(text = "#3B0764")), theme)
        assertEquals(MeldTheme(), MeldTheme.fromMap(mapOf("colors" to "blue")))
        assertEquals(MeldTheme(), MeldTheme.fromMap(mapOf("borderRadius" to true)))
        assertEquals(12.5, MeldTheme.fromMap(mapOf("borderRadius" to 12.5)).borderRadius)
    }

    // MARK: - custom-styles

    @Test
    fun `declarations match the web SDK token for token`() {
        // The exact string the web SDK writes inside `primer-checkout{…}` for the same theme
        // (sdk/meld-sdk.test.js in meldsdk), so one theme renders alike on every platform.
        assertEquals(
            "--primer-color-brand:#E11D48;" +
                "--primer-color-background-primary:#FFF7ED;" +
                "--primer-color-text-primary:#3B0764;" +
                "--primer-color-border-outlined-default:#F59E0B;" +
                "--primer-color-border-outlined-error:#7C2D12;" +
                "--primer-color-text-negative:#7C2D12;" +
                "--primer-color-icon-negative:#7C2D12;" +
                "--primer-radius-base:20px;--primer-radius-small:20px;--primer-radius-medium:20px;" +
                "--primer-radius-button:20px;" +
                "--primer-typography-brand:Georgia, serif;" +
                "--primer-typography-body-small-font:Georgia, serif;" +
                "--primer-typography-body-medium-font:Georgia, serif;" +
                "--primer-typography-title-large-font:Georgia, serif;",
            BanxaTheme.declarations(resolve(full).first),
        )
    }

    @Test
    fun `declarations cover only what the theme sets`() {
        assertEquals("", BanxaTheme.declarations(null))
        assertEquals(
            "--primer-color-brand:#000;",
            BanxaTheme.declarations(resolve(MeldTheme(MeldTheme.Colors(primary = "#000"))).first),
        )
        assertTrue(
            BanxaTheme.declarations(resolve(MeldTheme(borderRadius = 12.5)).first).contains("--primer-radius-base:12.5px;"),
        )
    }

    @Test
    fun `without a theme the bootstrap page is unchanged`() {
        val plain = BanxaWebCheckoutPresenter.bootstrapHtml("/*bundle*/", "/*theme*/", "tok")
        val empty = BanxaWebCheckoutPresenter.bootstrapHtml("/*bundle*/", "/*theme*/", "tok", resolve(MeldTheme()).first)

        assertEquals(plain, empty)
        assertFalse(plain.contains("--primer-color-brand"))
        // The SDK's own phone tuning is still the whole rule.
        assertTrue(plain.contains("'--primer-radius-button:12px;',\n      '}'"))
    }

    @Test
    fun `the theme follows the built-in tuning in the same rule so it wins`() {
        val html = BanxaWebCheckoutPresenter.bootstrapHtml("/*bundle*/", "/*theme*/", "tok", resolve(full).first)

        val builtIn = html.indexOf("'--primer-radius-button:12px;',")
        val themed = html.indexOf("--primer-radius-button:20px;")
        val close = html.indexOf("'}'\n    ].join('')")
        assertTrue(builtIn >= 0 && themed > builtIn) // a later declaration wins, so the theme comes second
        assertTrue(close > themed) // and inside the same primer-checkout rule
        assertTrue(html.contains("--primer-color-brand:#E11D48;"))
    }

    @Test
    fun `with a theme primer's defaults are declared again on the themed element`() {
        val css = "/* c */\n:root,primer-checkout{--primer-color-focus:var(--primer-color-brand);--primer-space-medium:12px}"
        val html = BanxaWebCheckoutPresenter.bootstrapHtml("/*bundle*/", css, "tok", resolve(full).first)

        val defaults = html.indexOf("'--primer-color-focus:var(--primer-color-brand);--primer-space-medium:12px;',")
        val builtIn = html.indexOf("'--primer-space-medium:14px;',")
        val themed = html.indexOf("--primer-color-brand:#E11D48;")
        // Defaults first, then the SDK's tuning, then the theme: each later one wins.
        assertTrue(defaults >= 0 && builtIn > defaults && themed > builtIn)
        assertTrue(html.indexOf("'primer-checkout{',") < defaults)
    }

    @Test
    fun `without a theme primer's defaults are not declared again`() {
        val css = ":root,primer-checkout{--primer-color-focus:var(--primer-color-brand)}"
        val html = BanxaWebCheckoutPresenter.bootstrapHtml("/*bundle*/", css, "tok")

        assertFalse(html.contains("'--primer-color-focus:var(--primer-color-brand);',"))
    }

    @Test
    fun `a quoted font cannot end the script string it is written into`() {
        val html = BanxaWebCheckoutPresenter.bootstrapHtml(
            "/*bundle*/", "/*theme*/", "tok", resolve(MeldTheme(fontFamily = "'Helvetica Neue', sans-serif")).first,
        )
        assertTrue(html.contains("--primer-typography-title-large-font:\\'Helvetica Neue\\', sans-serif;',"))
    }

    // MARK: - From mount to the presenter

    private class RecordingPresenter : BanxaCheckoutPresenter {
        override val capabilities = MeldCapabilities(embeddable = true, surface = "recording", requiresUserGesture = false)
        var theme: MeldTheme? = null
        var calls = 0

        override fun present(
            clientToken: String,
            orderId: String?,
            host: ViewGroup,
            handlers: MeldEventHandlers,
            theme: MeldTheme?,
        ): MeldProviderSession {
            this.theme = theme
            calls += 1
            return object : MeldProviderSession {
                override fun unmount() = Unit
            }
        }
    }

    @Test
    fun `the theme given at mount reaches the presenter and the plain mount passes none`() {
        val order = MeldOrder.fromMap(
            mapOf(
                "id" to "order-1",
                "paymentMethodType" to "CREDIT_DEBIT_CARD",
                "payload" to mapOf("serviceProvider" to "BANXA"),
                "paymentMethodResponseDetails" to mapOf("renderMode" to "IFRAME", "sdkSessionToken" to "primer-token"),
            ),
        )
        val host = object : ViewGroup(null) {
            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit
        }
        val presenter = RecordingPresenter()
        val adapter: MeldAdapter = BanxaCardAdapter(presenter)

        adapter.mount(order, host, MeldEventHandlers(), full)
        assertEquals(full, presenter.theme)

        adapter.mount(order, host, MeldEventHandlers())
        assertNull(presenter.theme)
        assertEquals(2, presenter.calls)
    }
}
