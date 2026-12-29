package io.meld.sdk

import android.view.ViewGroup
import io.meld.sdk.banxa.BanxaCheckoutPresenter
import io.meld.sdk.banxa.BanxaWebCheckoutPresenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the two ways Banxa card support fails silently rather than loudly: registry dispatch (a
 * Banxa order being claimed by the Mercuryo catch-all) and the Banxa→Meld event mapping. Pure
 * logic — no Android framework, runs on the JVM.
 */
class BanxaCardAdapterTest {

    private fun order(
        serviceProvider: String? = "BANXA",
        paymentMethodType: String? = "CREDIT_DEBIT_CARD",
        renderMode: String? = "IFRAME",
        widgetUrl: String? = null,
        extra: Map<String, Any?> = mapOf("sdkSessionToken" to "primer-token"),
    ): MeldOrder {
        val details = buildMap<String, Any?> {
            putAll(extra)
            put("renderMode", renderMode)
            if (widgetUrl != null) put("serviceProviderWidgetUrl", widgetUrl)
        }
        return MeldOrder.fromMap(
            buildMap {
                put("id", "order-1")
                put("paymentMethodResponseDetails", details)
                if (paymentMethodType != null) put("paymentMethodType", paymentMethodType)
                if (serviceProvider != null) put("payload", mapOf("serviceProvider" to serviceProvider))
            },
        )
    }

    @Test
    fun meldOrder_parses_serviceProvider_from_payload() {
        assertEquals("BANXA", order().serviceProvider)
        assertEquals(null, order(serviceProvider = null).serviceProvider)
    }

    // MARK: - Registry dispatch

    @Test
    fun banxa_order_resolves_to_BanxaAdapter_not_the_Mercuryo_catchAll() {
        // The regression that matters: MercuryoCardAdapter matches any CREDIT_DEBIT_CARD + IFRAME
        // order, so without Banxa registered ahead of it a Banxa order lands in Mercuryo's adapter
        // and dies on the missing widget URL.
        assertTrue(Meld.adapterFor(order()) is BanxaCardAdapter)
    }

    @Test
    fun banxa_does_not_steal_a_mercuryo_order() {
        // Legacy signatures are independently testable with the pure JVM origin parser.
        val mercuryo = order(
            serviceProvider = "MERCURYO",
            widgetUrl = "https://exchange.mercuryo.io/?widget_id=x",
            extra = emptyMap(),
        )
        assertFalse(BanxaCardAdapter().matches(mercuryo))
        assertTrue(MercuryoCardAdapter().matches(mercuryo))
        assertTrue(Meld.adapterFor(mercuryo) is MercuryoCardAdapter)
    }

    @Test
    fun another_primer_backed_provider_is_not_claimed_by_Banxa() {
        // The reason dispatch keys on the provider rather than on the rendering technology: another
        // Primer-backed provider carries the same token shape and must NOT land in Banxa's adapter.
        assertFalse(BanxaCardAdapter().matches(order(serviceProvider = "STRIPE")))
    }

    @Test
    fun order_with_no_provider_is_not_claimed_by_Banxa() {
        // e.g. the mid-flow authorize-session response, which carries no payload.
        assertFalse(BanxaCardAdapter().matches(order(serviceProvider = null)))
    }

    @Test
    fun banxa_legacy_dispatch_does_not_depend_on_registration_order() {
        val registry = MeldAdapterRegistry(Meld.adapters.reversed())
        assertTrue(registry.adapter(order()) is BanxaCardAdapter)
    }

    @Test
    fun banxa_order_without_a_token_is_still_claimed_and_names_the_real_fault() {
        // A Banxa card order arrives without sdkSessionToken when the merchant is not provisioned for
        // native payments. Declining it here would not leave it unclaimed — the un-gated Mercuryo
        // CREDIT_DEBIT_CARD + IFRAME catch-all takes it and fails on a missing serviceProviderWidgetUrl,
        // sending the integrator after a widget Banxa never issues. Claiming it and failing at mount
        // names the provisioning fault instead.
        val tokenless = order(
            widgetUrl = "https://meld.banxa-sandbox.com/papi/transit/?initId=x",
            extra = emptyMap(),
        )
        //
        // Only the claim is asserted here: mount needs a real ViewGroup, and this suite runs on the
        // JVM with no Android framework. What mount does with a token-less order it has claimed is
        // its own documented contract — it throws Unsupported naming sdkSessionToken.
        assertTrue(BanxaCardAdapter().matches(tokenless))
    }

    @Test
    fun bootstrap_page_does_not_claim_primers_origin() {
        // The vendored bundle mounts Primer's hosted card inputs and its api-controller from
        // sdk.primer.io, and the JS bridge runs in every frame. If the page claimed that origin too,
        // page-context script could read iframe.contentDocument — PAN and CVV — and the
        // api-controller's token, which is the isolation those hosted fields exist to provide. An
        // earlier revision did claim it, to keep the page "same-origin with the SDK it loads".
        assertFalse(BanxaWebCheckoutPresenter.PAGE_ORIGIN.contains("primer.io"))
        assertTrue(BanxaWebCheckoutPresenter.PAGE_ORIGIN.startsWith("https://"))
        // Primer's own hosts stay allowlisted, or its subframes cannot post to the bridge.
        assertTrue(BanxaWebCheckoutPresenter.ALLOWED_ORIGINS.contains("https://sdk.primer.io"))
        assertFalse(BanxaWebCheckoutPresenter.ALLOWED_ORIGINS.contains(BanxaWebCheckoutPresenter.PAGE_ORIGIN))
    }

    @Test
    fun bootstrap_token_cannot_close_its_own_script_tag() {
        // Two hazards in one interpolated token. A quote would end the string literal; a `</script`
        // would end the *tag*, which the HTML parser acts on before JavaScript sees the string at all.
        // org.json covers both — it escapes `/` when the previous character is `<`, which plain JSON
        // has no reason to do — so this pins a library behaviour the page depends on rather than a
        // property of JSON encoding in general.
        val html = BanxaWebCheckoutPresenter.bootstrapHtml(
            bundleJs = "/*bundle*/",
            themeCss = "/*theme*/",
            clientToken = "tok\"</script><b>x",
        )
        assertTrue(html.contains("el.clientToken ="))
        assertFalse(html.contains("</script><b>x"))
        assertTrue(html.contains("<\\/script><b>x"))
    }

    @Test
    fun applePay_order_is_not_claimed() {
        // Banxa serves Apple Pay from the same component and the same token as card, and the web SDK
        // presents it — but this adapter cannot. A wallet sheet in a WebView requires the page origin
        // to be one registered with the processor, and the bootstrap page's origin is Primer's, which
        // is not ours to register. Claiming the order would put a button on screen that can never open
        // a sheet. A native Primer session is the only route, and it is not built.
        assertFalse(BanxaCardAdapter().matches(order(paymentMethodType = "APPLE_PAY")))
    }

    @Test
    fun capabilities_report_embeddable() {
        assertTrue(Meld.capabilities(order()).embeddable)
    }

    // MARK: - Event mapping

    @Test
    fun ready_maps_to_Ready() {
        assertEquals(listOf(MeldEvent.Ready), BanxaWebCheckoutPresenter.interpret(mapOf("type" to "ready"), "order-1"))
    }

    @Test
    fun paymentSuccess_maps_to_PaymentSubmitted() {
        // UX hint only — settlement is confirmed from Banxa's webhook, not from this event.
        assertEquals(
            listOf(MeldEvent.PaymentSubmitted),
            BanxaWebCheckoutPresenter.interpret(mapOf("type" to "payment-success"), "order-1"),
        )
    }

    @Test
    fun paymentCancel_maps_to_Cancel() {
        assertEquals(
            listOf(MeldEvent.Cancel),
            BanxaWebCheckoutPresenter.interpret(mapOf("type" to "payment-cancel"), "order-1"),
        )
    }

    @Test
    fun paymentFailure_carries_primer_errorCode_and_message() {
        // Primer's payment-failure detail is {errorCode, errorMessage}, not {error:{code,message}}.
        val events = BanxaWebCheckoutPresenter.interpret(
            mapOf(
                "type" to "payment-failure",
                "detail" to mapOf("errorCode" to "card_declined", "errorMessage" to "Card was declined"),
            ),
            "order-1",
        )
        assertEquals(1, events.size)
        val error = (events[0] as MeldEvent.Error).error
        assertEquals("card_declined", error.code)
        assertEquals("Card was declined", error.message)
        assertEquals("order-1", error.orderId)
        assertEquals(null, error.detail)
    }

    @Test
    fun bootstrap_load_mount_and_init_failures_map_to_Meld_codes_with_the_bootstrap_code_in_detail() {
        fun bootstrapError(code: String) = (BanxaWebCheckoutPresenter.interpret(
            mapOf("type" to "error", "detail" to mapOf("error" to mapOf("code" to code, "message" to "m"))),
            "order-1",
        ).single() as MeldEvent.Error).error

        val load = bootstrapError("sdk_unavailable")
        assertEquals("PROVIDER_LOAD_FAILED", load.code)
        assertEquals("banxa_card_failed:sdk_unavailable", load.detail)
        assertTrue(load.attemptMayExist)

        for (code in listOf("mount_failed", "checkout_init_failed")) {
            val error = bootstrapError(code)
            assertEquals(code, "PRESENTATION_FAILED", error.code)
            assertEquals(code, "banxa_card_failed:$code", error.detail)
            assertEquals(code, "m", error.message)
            assertFalse(code, error.attemptMayExist)
        }
    }

    @Test
    fun cardError_is_not_surfaced_as_a_Meld_error() {
        // Inline field validation fires while the user types; surfacing it would spam onError.
        assertTrue(
            BanxaWebCheckoutPresenter.interpret(mapOf("type" to "card-error", "detail" to mapOf("errors" to emptyList<Any>())), "order-1")
                .isEmpty(),
        )
    }

    @Test
    fun events_without_a_Meld_equivalent_are_dropped() {
        assertTrue(BanxaWebCheckoutPresenter.interpret(mapOf("type" to "payment-start"), "order-1").isEmpty())
        assertTrue(BanxaWebCheckoutPresenter.interpret(mapOf("type" to "state-change"), "order-1").isEmpty())
    }

    // MARK: - Bootstrap

    @Test
    fun bootstrap_passes_token_as_a_property_and_escapes_it() {
        val html = BanxaWebCheckoutPresenter.bootstrapHtml("/*bundle*/", "/*theme*/", "tok\"</script>")
        assertTrue(html.contains("el.clientToken ="))
        // The token is JSON-encoded, so a quote or a </script> inside it cannot break out.
        assertFalse(html.contains("tok\"</script>"))
        assertTrue(html.contains("banxa-primer-checkout"))
    }

    // MARK: - Presenter seam

    /** Records what the adapter hands a presenter, so the seam can be tested without a WebView. */
    private class RecordingPresenter : BanxaCheckoutPresenter {
        override val capabilities: MeldCapabilities =
            MeldCapabilities(embeddable = false, surface = "recording", requiresUserGesture = true)
        var clientToken: String? = null
        var orderId: String? = null

        object Session : MeldProviderSession {
            override fun unmount() = Unit
        }

        override fun present(
            clientToken: String,
            orderId: String?,
            host: ViewGroup,
            handlers: MeldEventHandlers,
            theme: MeldTheme?,
        ): MeldProviderSession {
            this.clientToken = clientToken
            this.orderId = orderId
            return Session
        }
    }

    /**
     * Unit tests run against android.jar stubs with `isReturnDefaultValues`, so no real ViewGroup can
     * be built. The seam never touches the host — it only passes it through — so a stub stands in.
     */
    private fun stubHost(): ViewGroup = object : ViewGroup(null) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = Unit
    }

    @Test
    fun mount_delegates_token_and_orderId_to_the_injected_presenter() {
        // The seam that lets the Primer-native presenter replace the web one: selection, the token
        // guard and event mapping stay on the adapter, and only presentation is swapped.
        val presenter = RecordingPresenter()
        val session = BanxaCardAdapter(presenter).mount(order(), stubHost(), MeldEventHandlers())

        assertTrue(session === RecordingPresenter.Session)
        assertEquals("primer-token", presenter.clientToken)
        assertEquals("order-1", presenter.orderId)
    }

    @Test
    fun missing_token_is_rejected_before_any_presenter_runs() {
        // A provisioning fault must not reach a presenter — the native one would otherwise open a
        // Primer session with an empty token and fail somewhere far less legible.
        val presenter = RecordingPresenter()
        val thrown = runCatching {
            BanxaCardAdapter(presenter).mount(order(extra = emptyMap()), stubHost(), MeldEventHandlers())
        }.exceptionOrNull()

        assertTrue(thrown is MeldMountException.Unsupported)
        assertEquals(null, presenter.clientToken)
    }

    @Test
    fun default_presenter_is_the_web_component_so_existing_integrations_are_unchanged() {
        assertTrue(BanxaCardAdapter().presenter is BanxaWebCheckoutPresenter)
        assertEquals("embedded", BanxaCardAdapter().capabilities.surface)
        assertTrue(BanxaCardAdapter().capabilities.embeddable)
    }

    @Test
    fun capabilities_follow_the_presenter_rather_than_being_fixed_on_the_adapter() {
        // A native Primer sheet is not embeddable. An integrator guards on `embeddable`, so this has
        // to be the presenter's answer and not a constant that outlives the web component.
        val adapter = BanxaCardAdapter(RecordingPresenter())
        assertFalse(adapter.capabilities.embeddable)
        assertEquals("recording", adapter.capabilities.surface)
    }

    /**
     * Primer ships no theme, so without this the card form renders as bare labels and unstyled
     * inputs — the defect the iOS SDK hit first. The escape matters for the same reason it does one
     * tag over: a `</style` sequence would close the block early and spill the rest into the page.
     */
    @Test
    fun `theme is injected and cannot close its own style block`() {
        val html = BanxaWebCheckoutPresenter.bootstrapHtml("/*bundle*/", "a{}</style><b>", "tok")

        assertTrue(html.contains("a{}"))
        assertFalse(html.contains("</style><b>"))
        assertTrue(html.contains("<\\/style><b>"))
        // Design-system tokens reach Primer's shadow root through the component's own hook.
        assertTrue(html.contains("custom-styles"))
    }
}
