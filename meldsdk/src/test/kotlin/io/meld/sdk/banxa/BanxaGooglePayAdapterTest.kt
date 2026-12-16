package io.meld.sdk.banxa

import android.content.Context
import android.content.ContextWrapper
import io.meld.sdk.Meld
import io.meld.sdk.MeldError
import io.meld.sdk.MeldErrorCode
import io.meld.sdk.MeldEventHandlers
import io.meld.sdk.MeldEnvironment
import io.meld.sdk.MeldMountException
import io.meld.sdk.MeldOrder
import io.meld.sdk.MeldReadiness
import io.meld.sdk.ReadinessQuery
import io.meld.sdk.googlepay.GooglePayReadiness
import io.meld.sdk.hosted.Cancellable
import io.meld.sdk.hosted.HostForeground
import io.meld.sdk.hosted.PresentationDeadline
import io.meld.sdk.hosted.VirtualClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BanxaGooglePayAdapterTest {

    private fun order(declared: Boolean = true, token: String? = "primer-token") = MeldOrder.fromMap(
        buildMap {
            put("id", "order-1")
            put("paymentMethodType", "GOOGLE_PAY")
            put("payload", mapOf("serviceProvider" to "BANXA"))
            if (declared) {
                put("headlessPresentation", mapOf("surface" to "VENDOR_SDK", "protocol" to "BANXA_CHECKOUT", "version" to 1))
            }
            put("paymentMethodResponseDetails", if (token == null) emptyMap() else mapOf("sdkSessionToken" to token))
        },
    )

    @Test
    fun declared_and_legacy_banxa_google_pay_orders_resolve_to_this_adapter() {
        assertTrue(Meld.adapterFor(order()) is BanxaGooglePayAdapter)
        assertTrue(Meld.adapterFor(order(declared = false)) is BanxaGooglePayAdapter)
    }

    @Test
    fun an_order_without_its_primer_token_is_claimed_and_refused_by_name() {
        val missing = order(token = " ")
        assertTrue(Meld.adapterFor(missing) is BanxaGooglePayAdapter)
        val error = runCatching {
            BanxaGooglePayAdapter().mount(missing, android.app.Activity(), MeldEventHandlers())
        }.exceptionOrNull()
        assertTrue(error is MeldMountException.Unsupported)
        assertTrue(error!!.message!!.contains("sdkSessionToken"))
    }

    @Test
    fun a_wallet_primer_cannot_call_is_unavailable_and_never_mounts() {
        val adapter = BanxaGooglePayAdapter(walletCompatible = { false })
        val answers = mutableListOf<MeldReadiness>()
        val key = adapter.presentations.single()
        adapter.readiness(ReadinessQuery(ContextWrapper(null), key.presentation, key.paymentMethodType)) { answers += it }
        assertEquals(
            listOf<MeldReadiness>(
                MeldReadiness.Unavailable(MeldErrorCode.PAYMENT_METHOD_UNAVAILABLE, BanxaGooglePayAdapter.WALLET_INCOMPATIBLE),
            ),
            answers,
        )
        val error = runCatching { adapter.mount(order(), android.app.Activity(), MeldEventHandlers()) }.exceptionOrNull()
        assertTrue(error is MeldMountException.Unsupported)
        assertEquals(BanxaGooglePayAdapter.WALLET_INCOMPATIBLE, error!!.message)
    }

    @Test
    fun the_pinned_wallet_has_the_method_primer_calls() {
        assertTrue(primerWalletCompatible())
    }

    @Test
    fun readiness_asks_google_pay_for_the_cards_primer_requests() {
        val asked = mutableListOf<String>()
        val adapter = BanxaGooglePayAdapter(
            walletCompatible = { true },
            googlePay = GooglePayReadiness(
                client = { _, json, onResult -> asked += json; onResult(Result.success(true)) },
                environment = { MeldEnvironment.PRODUCTION },
            ),
        )
        val answers = mutableListOf<MeldReadiness>()
        val key = adapter.presentations.single()
        adapter.readiness(ReadinessQuery(ContextWrapper(null), key.presentation, key.paymentMethodType)) { answers += it }

        assertEquals(listOf<MeldReadiness>(MeldReadiness.Ready), answers)
        assertEquals(BanxaGooglePayAdapter.PRIMER_CARDS.requestJson(), asked.single())
    }

    private class FakePrimer : PrimerGooglePay {
        val calls = mutableListOf<String>()
        var startError: RuntimeException? = null
        var showError: RuntimeException? = null

        override fun start(context: Context, clientToken: String, events: PrimerGooglePay.Events) {
            calls += "start:$clientToken"
            startError?.let { throw it }
        }

        override fun show(context: Context, events: PrimerGooglePay.Events) {
            calls += "show"
            showError?.let { throw it }
        }

        override fun cleanup(events: PrimerGooglePay.Events) {
            calls += "cleanup"
        }
    }

    private class FakeForeground : HostForeground {
        override var resumed = true
        private val listeners = mutableListOf<() -> Unit>()

        fun pause() {
            resumed = false
            listeners.toList().forEach { it() }
        }

        override fun observe(onPaused: () -> Unit, onResumed: () -> Unit): Cancellable {
            listeners += onPaused
            return Cancellable { listeners -= onPaused }
        }
    }

    private class Harness(
        val primer: FakePrimer = FakePrimer(),
        shared: PrimerGooglePay = primer,
        orderId: String = "order-1",
        onCancel: () -> Unit = {},
    ) {
        val clock = VirtualClock()
        val foreground = FakeForeground()
        val events = mutableListOf<String>()
        val errors = mutableListOf<MeldError>()
        var ended = 0
        val handlers = MeldEventHandlers(
            onReady = { events += "ready" },
            onPaymentSubmitted = { events += "submitted" },
            onCancel = { events += "cancel"; onCancel() },
            onError = { errors += it; events += "error:${it.code}" },
        ).also { it.sessionEnded = { events += "ended" } }
        val session = BanxaGooglePaySession(
            orderId = orderId,
            handlers = handlers,
            primer = shared,
            deadline = PresentationDeadline(BanxaGooglePayAdapter.PRESENTATION_DEADLINE_MS, clock, foreground),
            onEnd = { ended++ },
        )

        fun start() = session.start(ContextWrapper(null), "primer-token")
    }

    @Test
    fun google_pay_offered_opens_the_sheet_and_completion_is_submitted_not_settled() {
        val h = Harness()
        h.start()
        h.session.onMethodsLoaded(listOf("PAYMENT_CARD", "GOOGLE_PAY"))
        h.session.onShown()
        h.session.onCompleted()

        assertEquals(listOf("start:primer-token", "show", "cleanup"), h.primer.calls)
        assertEquals(listOf("ready", "submitted", "ended"), h.events)
        assertEquals(1, h.ended)
    }

    @Test
    fun google_pay_missing_from_the_session_is_unavailable_and_nothing_is_shown() {
        val h = Harness()
        h.start()
        h.session.onMethodsLoaded(listOf("PAYMENT_CARD", "APPLE_PAY"))

        assertEquals(listOf("start:primer-token", "cleanup"), h.primer.calls)
        assertEquals(listOf("error:PAYMENT_METHOD_UNAVAILABLE", "ended"), h.events)
        assertEquals(false, h.errors.single().attemptMayExist)
    }

    @Test
    fun a_dismissed_sheet_is_a_cancel_not_an_error() {
        val h = Harness()
        h.start()
        h.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        h.session.onShown()
        h.session.onFailed("payment-cancelled", "cancelled", null)

        assertEquals(listOf("ready", "cancel", "ended"), h.events)
    }

    @Test
    fun failures_map_by_whether_a_payment_may_exist() {
        fun outcome(shown: Boolean, errorId: String, status: String?): String {
            val h = Harness()
            h.start()
            h.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
            if (shown) h.session.onShown()
            h.session.onFailed(errorId, "primer says no", status)
            return h.errors.single().code
        }
        assertEquals("PAYMENT_REJECTED", outcome(shown = true, "payment-failed", "FAILED"))
        assertEquals("PAYMENT_OUTCOME_UNKNOWN", outcome(shown = true, "payment-failed", "PENDING"))
        assertEquals("PAYMENT_OUTCOME_UNKNOWN", outcome(shown = true, "failed-to-create-payment", null))
        assertEquals("PRESENTATION_FAILED", outcome(shown = false, "google-pay-internal", null))
    }

    @Test
    fun a_sheet_that_never_appears_fails_at_the_deadline_unless_the_host_paused_for_it() {
        val expired = Harness()
        expired.start()
        expired.clock.advance(BanxaGooglePayAdapter.PRESENTATION_DEADLINE_MS)
        assertEquals(listOf("error:PRESENTATION_FAILED", "ended"), expired.events)
        assertEquals("banxa_google_pay_failed:presentation_deadline", expired.errors.single().detail)

        val paused = Harness()
        paused.start()
        paused.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        paused.foreground.pause()
        paused.clock.advance(BanxaGooglePayAdapter.PRESENTATION_DEADLINE_MS)
        assertEquals(emptyList<String>(), paused.events)
    }

    @Test
    fun primer_throwing_on_start_or_show_is_a_presentation_failure() {
        val start = Harness().apply { primer.startError = IllegalStateException("bad token") }
        start.start()
        assertEquals(listOf("error:PRESENTATION_FAILED", "ended"), start.events)

        val show = Harness().apply { primer.showError = IllegalStateException("no activity") }
        show.start()
        show.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        assertEquals(listOf("error:PRESENTATION_FAILED", "ended"), show.events)
    }

    @Test
    fun unmount_cleans_up_once_and_silences_later_callbacks() {
        val h = Harness()
        h.start()
        h.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        h.session.unmount()
        h.session.unmount()
        h.session.onShown()
        h.session.onCompleted()
        h.clock.advance(BanxaGooglePayAdapter.PRESENTATION_DEADLINE_MS)

        assertEquals(listOf("start:primer-token", "show", "cleanup"), h.primer.calls)
        assertEquals(emptyList<String>(), h.events)
        assertEquals(1, h.ended)
    }

    @Test
    fun error_detail_names_the_primer_error() {
        val h = Harness()
        h.start()
        h.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        h.session.onShown()
        h.session.onFailed("failed-to-create-payment", "server said no", null)
        val error = h.errors.single()
        assertEquals("banxa_google_pay_failed:failed-to-create-payment", error.detail)
        assertEquals(MeldErrorCode.PAYMENT_OUTCOME_UNKNOWN.raw, error.code)
        assertTrue(error.attemptMayExist)
    }

    @Test
    fun the_host_going_before_the_sheet_is_requested_is_a_presentation_failure() {
        val h = Harness()
        h.start()
        h.session.hostGone()
        h.session.hostGone()

        assertEquals(listOf("error:PRESENTATION_FAILED", "ended"), h.events)
        assertEquals("banxa_google_pay_failed:host_detached", h.errors.single().detail)
        assertEquals(false, h.errors.single().attemptMayExist)
        assertEquals(listOf("start:primer-token", "cleanup"), h.primer.calls)
        assertEquals(1, h.ended)
    }

    @Test
    fun the_host_going_once_the_sheet_is_requested_ends_without_an_outcome() {
        fun run(shown: Boolean): Harness = Harness().apply {
            start()
            session.onMethodsLoaded(listOf("GOOGLE_PAY"))
            if (shown) session.onShown()
            session.hostGone()
            session.onCompleted()
        }
        val requested = run(shown = false)
        assertEquals(listOf("ended"), requested.events)
        assertEquals(listOf("start:primer-token", "show", "cleanup"), requested.primer.calls)

        val shown = run(shown = true)
        assertEquals(listOf("ready", "ended"), shown.events)
        assertEquals(1, shown.ended)
    }

    @Test
    fun unmounting_an_older_session_leaves_the_newer_payment_alone() {
        val sdk = FakePrimer()
        val shared = LatestSessionPrimer(sdk)
        val a = Harness(sdk, shared, orderId = "order-a")
        val b = Harness(sdk, shared, orderId = "order-b")
        a.start()
        b.start()
        b.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        b.session.onShown()
        a.session.unmount()
        a.clock.advance(BanxaGooglePayAdapter.PRESENTATION_DEADLINE_MS)
        b.session.onCompleted()

        assertEquals(listOf("start:primer-token", "start:primer-token", "show", "cleanup"), sdk.calls)
        assertEquals(emptyList<String>(), a.events)
        assertEquals(listOf("ready", "submitted", "ended"), b.events)
    }

    @Test
    fun mounting_again_from_on_cancel_starts_after_the_old_checkout_is_released() {
        val sdk = FakePrimer()
        val shared = LatestSessionPrimer(sdk)
        lateinit var b: Harness
        val a = Harness(sdk, shared, orderId = "order-a", onCancel = {
            b = Harness(sdk, shared, orderId = "order-b")
            b.start()
        })
        a.start()
        a.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        a.session.onShown()
        a.session.onFailed("payment-cancelled", "cancelled", null)
        b.session.onMethodsLoaded(listOf("GOOGLE_PAY"))
        b.session.onShown()

        assertEquals(listOf("start:primer-token", "show", "cleanup", "start:primer-token", "show"), sdk.calls)
        assertEquals(listOf("ready", "cancel", "ended"), a.events)
        assertEquals(listOf("ready"), b.events)
    }
}
