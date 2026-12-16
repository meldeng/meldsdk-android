package io.meld.sdk.banxa

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import io.meld.sdk.AdapterPresentation
import io.meld.sdk.BanxaCardAdapter
import io.meld.sdk.MeldAdapter
import io.meld.sdk.MeldCapabilities
import io.meld.sdk.MeldError
import io.meld.sdk.MeldErrorCode
import io.meld.sdk.MeldErrorMessage
import io.meld.sdk.MeldEventHandlers
import io.meld.sdk.MeldHeadlessPresentation
import io.meld.sdk.MeldMountException
import io.meld.sdk.MeldOrder
import io.meld.sdk.MeldProviderSession
import io.meld.sdk.MeldReadiness
import io.meld.sdk.ReadinessQuery
import io.meld.sdk.googlepay.GooglePayReadiness
import io.meld.sdk.googlepay.GooglePayReadinessSpec
import io.meld.sdk.hosted.ActivityForeground
import io.meld.sdk.hosted.MainScheduler
import io.meld.sdk.hosted.PresentationDeadline
import io.meld.sdk.hosted.Scheduler
import io.meld.sdk.hosted.findActivity
import io.primer.android.PrimerSessionIntent
import io.primer.android.components.PrimerHeadlessUniversalCheckout
import io.primer.android.components.PrimerHeadlessUniversalCheckoutListener
import io.primer.android.components.PrimerHeadlessUniversalCheckoutUiListener
import io.primer.android.components.domain.core.models.PrimerHeadlessUniversalCheckoutPaymentMethod
import io.primer.android.components.manager.nativeUi.PrimerHeadlessUniversalCheckoutNativeUiManager
import io.primer.android.components.manager.nativeUi.PrimerHeadlessUniversalCheckoutNativeUiManagerInterface
import io.primer.android.data.settings.PrimerSettings
import io.primer.android.domain.PrimerCheckoutData
import io.primer.android.domain.error.models.PrimerError

/** Banxa Google Pay: Primer presents the Google Pay sheet from the order's Primer client token. */
internal class BanxaGooglePayAdapter(
    private val primer: () -> PrimerGooglePay = { PrimerHeadlessGooglePay },
    private val googlePay: GooglePayReadiness = GooglePayReadiness(),
    private val scheduler: Scheduler = MainScheduler,
    private val walletCompatible: () -> Boolean = ::primerWalletCompatible,
) : MeldAdapter {

    override val label = "Banxa Google Pay (GOOGLE_PAY / vendor SDK)"

    override val presentations = listOf(
        AdapterPresentation(GOOGLE_PAY, MeldHeadlessPresentation("VENDOR_SDK", "BANXA_CHECKOUT", 1)),
    )

    override val capabilities = MeldCapabilities(embeddable = false, surface = "native-googlepay", requiresUserGesture = true)

    override fun readiness(query: ReadinessQuery, onResult: (MeldReadiness) -> Unit) {
        if (!walletCompatible()) return onResult(MeldReadiness.Unavailable(MeldErrorCode.PAYMENT_METHOD_UNAVAILABLE, WALLET_INCOMPATIBLE))
        googlePay.check(query.context, PRIMER_CARDS, onResult)
    }

    override fun matches(paymentMethodType: String?, renderMode: String?, widgetUrl: String?): Boolean = false

    override fun matches(order: MeldOrder): Boolean =
        order.serviceProvider == BanxaCardAdapter.SERVICE_PROVIDER && order.paymentMethodType == GOOGLE_PAY

    /** The view only locates the Activity; the payment ends when the view leaves its window. */
    override fun mount(order: MeldOrder, host: ViewGroup, handlers: MeldEventHandlers): MeldProviderSession =
        mount(order, findActivity(host.context) ?: throw MeldMountException.PresentationUnavailable, handlers, host)

    /** The payment ends when [activity] is destroyed. */
    override fun mount(order: MeldOrder, activity: Activity, handlers: MeldEventHandlers): MeldProviderSession =
        mount(order, activity, handlers, host = null)

    private fun mount(order: MeldOrder, activity: Activity, handlers: MeldEventHandlers, host: View?): MeldProviderSession {
        val token = clientToken(order) ?: throw MeldMountException.Unsupported(
            "Banxa Google Pay order is missing sdkSessionToken, the Primer client token the sheet is presented from.",
        )
        if (!walletCompatible()) throw MeldMountException.Unsupported(WALLET_INCOMPATIBLE)
        val foreground = ActivityForeground(activity)
        var detach: View.OnAttachStateChangeListener? = null
        val session = BanxaGooglePaySession(
            orderId = order.id,
            handlers = handlers,
            primer = primer(),
            deadline = PresentationDeadline(PRESENTATION_DEADLINE_MS, scheduler, foreground),
            onEnd = {
                host?.removeOnAttachStateChangeListener(detach)
                foreground.close()
            },
        )
        if (host == null) {
            foreground.onDestroyed = session::hostGone
        } else {
            detach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) = Unit

                override fun onViewDetachedFromWindow(view: View) = session.hostGone()
            }.also(host::addOnAttachStateChangeListener)
        }
        return session.also { it.start(activity, token) }
    }

    private fun clientToken(order: MeldOrder): String? =
        (order.paymentMethodResponseDetails?.get("sdkSessionToken") as? String)?.takeIf { it.isNotBlank() }

    internal companion object {
        const val GOOGLE_PAY = "GOOGLE_PAY"

        /** Primer fetches its configuration before the sheet can open. */
        const val PRESENTATION_DEADLINE_MS = 20_000L

        const val WALLET_INCOMPATIBLE =
            "Banxa Google Pay needs play-services-wallet 19.x, which Primer calls; this app resolves a Wallet without " +
                "AutoResolveHelper.resolveTask (20.0.0 or later, or none)."

        /** The card request Primer builds from Banxa's session. */
        val PRIMER_CARDS = GooglePayReadinessSpec(
            allowedAuthMethods = listOf("PAN_ONLY", "CRYPTOGRAM_3DS"),
            allowedCardNetworks = listOf("VISA", "MASTERCARD"),
            existingPaymentMethodRequired = true,
        )
    }
}

/**
 * Primer's headless checkout for one Google Pay payment, behind an interface so JVM tests can drive it.
 * [events] names the session making each call.
 */
internal interface PrimerGooglePay {
    fun start(context: Context, clientToken: String, events: Events)

    fun show(context: Context, events: Events)

    fun cleanup(events: Events)

    interface Events {
        fun onMethodsLoaded(paymentMethodTypes: List<String>)

        fun onShown()

        fun onCompleted()

        fun onFailed(errorId: String, description: String, paymentStatus: String?)
    }
}

/**
 * Primer's checkout is one per process, so the session that started last owns it: a superseded session's
 * show and cleanup do nothing, and can't tear down the newer payment. Main thread.
 */
internal class LatestSessionPrimer(private val sdk: PrimerGooglePay) : PrimerGooglePay {
    private var owner: PrimerGooglePay.Events? = null

    override fun start(context: Context, clientToken: String, events: PrimerGooglePay.Events) {
        owner = events
        sdk.start(context, clientToken, events)
    }

    override fun show(context: Context, events: PrimerGooglePay.Events) {
        if (owner === events) sdk.show(context, events)
    }

    override fun cleanup(events: PrimerGooglePay.Events) {
        if (owner !== events) return
        owner = null
        sdk.cleanup(events)
    }
}

internal val PrimerHeadlessGooglePay: PrimerGooglePay = LatestSessionPrimer(PrimerSdkGooglePay)

private object PrimerSdkGooglePay : PrimerGooglePay {
    private var manager: PrimerHeadlessUniversalCheckoutNativeUiManagerInterface? = null

    override fun start(context: Context, clientToken: String, events: PrimerGooglePay.Events) {
        val checkout = object : PrimerHeadlessUniversalCheckoutListener {
            override fun onAvailablePaymentMethodsLoaded(paymentMethods: List<PrimerHeadlessUniversalCheckoutPaymentMethod>) =
                events.onMethodsLoaded(paymentMethods.map { it.paymentMethodType })

            override fun onCheckoutCompleted(checkoutData: PrimerCheckoutData) = events.onCompleted()

            override fun onFailed(error: PrimerError, checkoutData: PrimerCheckoutData?) =
                events.onFailed(error.errorId, error.description, checkoutData?.payment?.status?.name)
        }
        val ui = object : PrimerHeadlessUniversalCheckoutUiListener {
            override fun onPaymentMethodShowed(paymentMethodType: String) = events.onShown()
        }
        PrimerHeadlessUniversalCheckout.current.start(context, clientToken, PrimerSettings(), checkout, ui)
    }

    override fun show(context: Context, events: PrimerGooglePay.Events) {
        manager = PrimerHeadlessUniversalCheckoutNativeUiManager.newInstance(BanxaGooglePayAdapter.GOOGLE_PAY)
            .also { it.showPaymentMethod(context, PrimerSessionIntent.CHECKOUT) }
    }

    override fun cleanup(events: PrimerGooglePay.Events) {
        manager?.cleanup()
        manager = null
        PrimerHeadlessUniversalCheckout.current.cleanup()
    }
}

/** Relays one Primer Google Pay checkout as Meld events. Main thread. */
internal class BanxaGooglePaySession(
    private val orderId: String?,
    private val handlers: MeldEventHandlers,
    private val primer: PrimerGooglePay,
    private val deadline: PresentationDeadline,
    private val onEnd: () -> Unit = {},
) : MeldProviderSession, PrimerGooglePay.Events {
    private var context: Context? = null
    private var finished = false
    private var requested = false
    private var shown = false

    fun start(context: Context, clientToken: String) {
        this.context = context
        deadline.arm(::presentationExpired)
        try {
            primer.start(context, clientToken, this)
        } catch (e: RuntimeException) {
            fail(MeldErrorCode.PRESENTATION_FAILED, e.message ?: "Primer did not start.", "primer_start")
        }
    }

    override fun onMethodsLoaded(paymentMethodTypes: List<String>) {
        val context = context ?: return
        if (finished) return
        if (BanxaGooglePayAdapter.GOOGLE_PAY !in paymentMethodTypes) {
            return fail(
                MeldErrorCode.PAYMENT_METHOD_UNAVAILABLE,
                "Google Pay is not available for this payment on this device.",
                "google_pay_not_offered",
            )
        }
        requested = true
        try {
            primer.show(context, this)
        } catch (e: RuntimeException) {
            fail(MeldErrorCode.PRESENTATION_FAILED, e.message ?: "The Google Pay sheet did not open.", "primer_show")
        }
    }

    override fun onShown() {
        if (finished || shown) return
        shown = true
        deadline.disarm()
        handlers.onReady?.invoke(orderId)
    }

    override fun onCompleted() {
        if (finished) return
        end { handlers.onPaymentSubmitted?.invoke(orderId) }
    }

    override fun onFailed(errorId: String, description: String, paymentStatus: String?) {
        if (finished) return
        if (errorId == CANCELLED) return end { handlers.onCancel?.invoke(orderId) }
        val code = when {
            errorId == "payment-failed" && paymentStatus == "FAILED" -> MeldErrorCode.PAYMENT_REJECTED
            !shown -> MeldErrorCode.PRESENTATION_FAILED
            else -> MeldErrorCode.PAYMENT_OUTCOME_UNKNOWN
        }
        fail(code, MeldErrorMessage.standard(code) ?: description, errorId)
    }

    override fun unmount() {
        if (finished) return
        close()
    }

    /**
     * The host Activity or view went away. Before the sheet was requested, nothing was sent; once it may be
     * up, the session ends without an outcome of its own, so the gate reports one.
     */
    fun hostGone() {
        if (finished) return
        if (!requested) {
            return fail(
                MeldErrorCode.PRESENTATION_FAILED,
                "The screen hosting the payment went away before the Google Pay sheet opened.",
                "host_detached",
            )
        }
        end()
    }

    private fun presentationExpired() {
        if (finished) return
        fail(MeldErrorCode.PRESENTATION_FAILED, "The Google Pay sheet did not appear.", "presentation_deadline")
    }

    private fun fail(code: MeldErrorCode, message: String, detail: String) = end {
        handlers.onError?.invoke(
            MeldError(orderId, code.raw, message, "banxa_google_pay_failed:$detail", recoverable = false),
        )
    }

    /** Closes before [outcome], so a handler that mounts again starts from a released checkout. */
    private fun end(outcome: () -> Unit = {}) {
        close()
        outcome()
        handlers.sessionEnded?.invoke(orderId)
    }

    private fun close() {
        finished = true
        context = null
        deadline.disarm()
        primer.cleanup(this)
        onEnd()
    }

    private companion object {
        const val CANCELLED = "payment-cancelled"
    }
}

/** Primer 2.x opens Google Pay through this Wallet 19.x method, which Wallet 20 removed: calling it there crashes the app. */
internal fun primerWalletCompatible(): Boolean = runCatching {
    Class.forName("com.google.android.gms.wallet.AutoResolveHelper").getMethod(
        "resolveTask",
        Class.forName("com.google.android.gms.tasks.Task"),
        Activity::class.java,
        Int::class.javaPrimitiveType,
    )
}.isSuccess
