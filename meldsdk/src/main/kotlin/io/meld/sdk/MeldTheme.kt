package io.meld.sdk

import android.util.Log

/**
 * How the payment form should look. Pass it to [Meld.mount] with the handlers.
 *
 * The same few semantic values on every Meld SDK (web, iOS, Android, React Native), so one brand
 * definition themes every platform. Every value is optional, and a value the SDK cannot use is
 * dropped on its own with a log line: a bad theme never throws and never blocks the payment form.
 * With no theme, or one with nothing valid in it, the form looks exactly as it does today.
 *
 * Applied by the surfaces that can be themed, today the Banxa card form. A provider's hosted page
 * and the Google Pay sheet keep their own look.
 *
 * @property borderRadius corner radius of fields and buttons, in CSS pixels (dp), from 0 to 64.
 * @property fontFamily a CSS font-family list, such as `"Inter, sans-serif"`. Letters, digits, spaces,
 *   commas, quotes, hyphens and underscores only. The font must be one the device's WebView can
 *   resolve; the form does not load fonts from your app.
 */
data class MeldTheme @JvmOverloads constructor(
    val colors: Colors = Colors(),
    val borderRadius: Double? = null,
    val fontFamily: String? = null,
) {
    /**
     * Colours as hex strings: `#RGB`, `#RGBA`, `#RRGGBB` or `#RRGGBBAA`. Any other notation is ignored.
     *
     * @property primary the brand colour: the pay button, the focused field and the loader.
     * @property background the form's background.
     * @property text labels and typed text.
     * @property border a field's border at rest.
     * @property error a field's border and message when its value is invalid.
     */
    data class Colors @JvmOverloads constructor(
        val primary: String? = null,
        val background: String? = null,
        val text: String? = null,
        val border: String? = null,
        val error: String? = null,
    )

    companion object {
        /**
         * A theme from its JSON form, the object the web and React Native SDKs take:
         * `{"colors": {"primary": "#E11D48"}, "borderRadius": 12, "fontFamily": "Inter, sans-serif"}`.
         * Unknown keys and values of the wrong type are ignored.
         */
        @JvmStatic
        fun fromMap(map: Map<String, Any?>): MeldTheme {
            val colors = map["colors"] as? Map<*, *>
            return MeldTheme(
                colors = Colors(
                    primary = colors?.get("primary") as? String,
                    background = colors?.get("background") as? String,
                    text = colors?.get("text") as? String,
                    border = colors?.get("border") as? String,
                    error = colors?.get("error") as? String,
                ),
                borderRadius = (map["borderRadius"] as? Number)?.toDouble(),
                fontFamily = map["fontFamily"] as? String,
            )
        }
    }
}

/**
 * A theme with everything unusable removed: what a surface may apply without checking again.
 *
 * The values are written into a stylesheet (the web component's `custom-styles`), so nothing reaches
 * it unvalidated. The rules are the web SDK's, to the character, so one theme object gives the same
 * result on every platform.
 */
internal data class MeldResolvedTheme(
    val primary: String? = null,
    val background: String? = null,
    val text: String? = null,
    val border: String? = null,
    val error: String? = null,
    val borderRadius: Double? = null,
    val fontFamily: String? = null,
) {
    internal companion object {
        private const val TAG = "MeldSDK"
        internal const val MAX_RADIUS = 64.0

        // Hex only: the one colour notation every platform reads alike.
        private val HEX_COLOR = Regex("^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")

        // A font-family list and nothing else. Anything that could end the declaration or the rule
        // (; { } < > \ / and parentheses) is refused outright.
        private val FONT_FAMILY = Regex("^[a-zA-Z0-9 ,'\"_-]{1,200}$")

        // Each family in the list is bare, or wrapped in one matching pair of quotes. A stray quote
        // would open a CSS string that never closes and swallow every declaration written after it.
        private val FONT_NAME = Regex("^(?:[^'\"]*|'[^'\"]*'|\"[^'\"]*\")$")

        internal fun isFontFamily(value: String): Boolean =
            FONT_FAMILY.matches(value) && value.split(',').all { FONT_NAME.matches(it.trim()) }

        /** Null when [theme] is null or holds nothing valid, so a caller can treat both as "no theme". */
        internal fun resolve(
            theme: MeldTheme?,
            warn: (String) -> Unit = { name -> Log.w(TAG, "theme.$name ignored: not a supported value.") },
        ): MeldResolvedTheme? {
            if (theme == null) return null
            fun color(value: String?, name: String): String? {
                val trimmed = value?.trim() ?: return null
                return if (HEX_COLOR.matches(trimmed)) trimmed else null.also { warn("colors.$name") }
            }
            // Colours first, so warnings come in the order the theme is documented.
            val colors = MeldResolvedTheme(
                primary = color(theme.colors.primary, "primary"),
                background = color(theme.colors.background, "background"),
                text = color(theme.colors.text, "text"),
                border = color(theme.colors.border, "border"),
                error = color(theme.colors.error, "error"),
            )
            val radius = theme.borderRadius?.let {
                if (it.isFinite() && it >= 0 && it <= MAX_RADIUS) it else null.also { warn("borderRadius") }
            }
            val font = theme.fontFamily?.trim()?.let {
                if (isFontFamily(it)) it else null.also { warn("fontFamily") }
            }
            val resolved = colors.copy(borderRadius = radius, fontFamily = font)
            return resolved.takeIf { it != MeldResolvedTheme() }
        }
    }
}
