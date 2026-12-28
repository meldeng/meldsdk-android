package io.meld.sdk.banxa

import io.meld.sdk.MeldResolvedTheme

/** A Meld theme as the Banxa web component takes it: Primer's design tokens. */
internal object BanxaTheme {

    /**
     * The theme as CSS declarations for the component's `custom-styles`, or an empty string.
     *
     * The token names and their order are the web SDK's (`sdk/src/adapters/banxa.js`), so the same
     * theme produces the same declarations on every platform. Only tokens travel into Primer's nested
     * shadow roots, which is why this sets tokens rather than selecting elements.
     */
    fun declarations(theme: MeldResolvedTheme?): String {
        if (theme == null) return ""
        val out = StringBuilder()
        fun declare(value: String?, vararg tokens: String) {
            if (value != null) tokens.forEach { out.append(it).append(':').append(value).append(';') }
        }
        declare(theme.primary, "--primer-color-brand")
        declare(theme.background, "--primer-color-background-primary")
        declare(theme.text, "--primer-color-text-primary")
        declare(theme.border, "--primer-color-border-outlined-default")
        declare(
            theme.error,
            "--primer-color-border-outlined-error", "--primer-color-text-negative", "--primer-color-icon-negative",
        )
        // `--primer-radius-button` is not in Primer's token sheet but is what its buttons read first.
        declare(
            theme.borderRadius?.let { "${cssNumber(it)}px" },
            "--primer-radius-base", "--primer-radius-small", "--primer-radius-medium", "--primer-radius-button",
        )
        // Primer's components read the per-style font tokens, not the brand one: set them all.
        declare(
            theme.fontFamily,
            "--primer-typography-brand",
            "--primer-typography-body-small-font",
            "--primer-typography-body-medium-font",
            "--primer-typography-title-large-font",
        )
        return out.toString()
    }

    /** `12` rather than `12.0`, as JavaScript prints it, so the stylesheet matches the web SDK's. */
    fun cssNumber(value: Double): String =
        if (value == Math.rint(value)) value.toLong().toString() else value.toString()
}
