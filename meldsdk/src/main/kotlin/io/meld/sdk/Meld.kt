package io.meld.sdk

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.util.Log
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import io.meld.sdk.banxa.BanxaGooglePayAdapter
import io.meld.sdk.coinme.CoinmeCardAdapter
import io.meld.sdk.hosted.HostedWalletLinkAdapter
import io.meld.sdk.hosted.MainScheduler
import io.meld.sdk.requirements.BrowserPresenter
import io.meld.sdk.requirements.MeldReadyHandle
import io.meld.sdk.requirements.MeldReadyHandlers
import io.meld.sdk.requirements.MeldReadyOptions
import io.meld.sdk.requirements.MeldReadyResult
import io.meld.sdk.requirements.MeldRequirementsSession
import io.meld.sdk.requirements.RequirementsLoop
import io.meld.sdk.requirements.isHttpsPage
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// Public surface of the SDK. The same shape as the web SDK (@meldcrypto/sdk) and the iOS SDK:
//   Meld.configure(environment)
//   Meld.capabilities(order)
//   Meld.mount(order, host, handlers)   or   Meld.mount(order, activity, handlers)
//   handle.unmount()
//   Meld.ensureReady(activity, session, handlers) { result -> }   before the order exists
// The order's declared protocol selects its adapter; legacy hints apply only if absent, so
// supporting a new provider does not change this API. Supported today: Mercuryo card.

/** The Meld backend that created the order. Configure the same one your server called. */
enum class MeldEnvironment(val raw: String) {
    SANDBOX("sandbox"),

    /** Meld's QA backend. The SDK checks its orders' provider hosts as it checks [SANDBOX] ones. */
    QA("qa"),
    PRODUCTION("production"),
}

/** The provider environment the SDK checks this backend's orders against. QA is checked as SANDBOX. */
internal val MeldEnvironment.providerEnvironment: MeldEnvironment
    get() = when (this) {
        MeldEnvironment.SANDBOX, MeldEnvironment.QA -> MeldEnvironment.SANDBOX
        MeldEnvironment.PRODUCTION -> MeldEnvironment.PRODUCTION
    }

/**
 * The HeadlessOrderResponse from `POST /crypto/order/headless`, passed verbatim. The fields the
 * SDK reads are exposed directly; the whole `paymentMethodResponseDetails` is also kept as [raw]
 * so provider-specific fields (a session token, etc.) stay available without modeling each one.
 * The whole response is retained internally to resolve server-declared action credentials.
 */
class MeldOrder private constructor(
    val id: String?,
    val paymentMethodType: String?,
    /**
     * `payload.serviceProvider` from the headless order response — the provider that will process this
     * order (e.g. "BANXA", "MERCURYO"). Adapters are per-provider, so this is what the registry
     * uses only for legacy token-backed responses without a protocol descriptor. Declared
     * presentation dispatch does not depend on this identity.
     */
    val serviceProvider: String?,
    val paymentMethodResponseDetails: Details?,
    /** The order as decoded, so a server-declared pointer resolves against the whole response. */
    internal val raw: Map<String, Any?>,
    internal val presentationDeclaration: PresentationDeclaration,
) {
    val headlessPresentation: MeldHeadlessPresentation?
        get() = (presentationDeclaration as? PresentationDeclaration.Declared)?.value

    class Details(
        val serviceProviderWidgetUrl: String?,
        val renderMode: String?,
        /** Every detail field as returned, including provider-specific ones not modeled above. */
        val raw: Map<String, Any?>,
    ) {
        /** Convenience access to a raw detail field (e.g. a provider session token). */
        operator fun get(key: String): Any? = raw[key]
    }

    companion object {
        /** Decode the order your backend returns (pass it through untouched). */
        @JvmStatic
        @Throws(MeldOrderException::class)
        fun fromJson(json: String): MeldOrder {
            val dict = try {
                JSONObject(json)
            } catch (e: JSONException) {
                throw MeldOrderException.Malformed
            }
            return fromMap(dict.toMap())
        }

        /** Decode an order already parsed into a map (e.g. from the React Native bridge). */
        @JvmStatic
        fun fromMap(dict: Map<String, Any?>): MeldOrder {
            @Suppress("UNCHECKED_CAST")
            val detailsMap = dict["paymentMethodResponseDetails"] as? Map<String, Any?>
            val details = detailsMap?.let {
                Details(
                    serviceProviderWidgetUrl = it["serviceProviderWidgetUrl"] as? String,
                    renderMode = it["renderMode"] as? String,
                    raw = it,
                )
            }
            // The provider is echoed under `payload` on the headless create response. It is required
            // on the request, so it is always present there — but read defensively, since the mid-flow
            // authorize-session response (Uphold) is a different shape that carries no payload.
            @Suppress("UNCHECKED_CAST")
            val payload = dict["payload"] as? Map<String, Any?>
            return MeldOrder(
                id = dict["id"] as? String,
                paymentMethodType = dict["paymentMethodType"] as? String,
                serviceProvider = payload?.get("serviceProvider") as? String,
                paymentMethodResponseDetails = details,
                raw = dict,
                presentationDeclaration = PresentationDeclaration.decode(dict),
            )
        }
    }
}

sealed class MeldOrderException(message: String) : Exception(message) {
    /** The JSON was not a JSON object. */
    object Malformed : MeldOrderException("Order JSON is not a JSON object.")
}

/** Normalized order status, consistent across providers. */
enum class MeldStatus(val raw: String) {
    PENDING("pending"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled"),
}

data class MeldStatusChange(
    val orderId: String?,
    val status: MeldStatus,
    val providerStatus: String?,
    val raw: Any?,
)

data class MeldError(
    val orderId: String?,
    val code: String,
    val message: String,
    /** Extra diagnostic detail when the SDK has it (e.g. a load-failure probe). May be null. */
    val detail: String? = null,
    val recoverable: Boolean,
    /** The mounted order's `paymentMethodType`, such as `GOOGLE_PAY`, for copy that names the method. Null if it has none. */
    val paymentMethodType: String? = null,
) {
    /** Whether a payment attempt may exist for this order. See [MeldErrorCode.attemptMayExist]. */
    val attemptMayExist: Boolean get() = MeldErrorCode.attemptMayExist(code)
}

/**
 * Lifecycle callbacks. Each callback receives the id of the order it relates to, so an app
 * handling several orders at once can tell them apart. Always invoked on the main thread.
 */
class MeldEventHandlers(
    val onReady: ((orderId: String?) -> Unit)? = null,
    val onPaymentSubmitted: ((orderId: String?) -> Unit)? = null,
    val onStatusChange: ((MeldStatusChange) -> Unit)? = null,
    val onCancel: ((orderId: String?) -> Unit)? = null,
    val onError: ((MeldError) -> Unit)? = null,
) {
    /** Set by the terminal gate; an adapter calls it when its session ends without a terminal callback. */
    internal var sessionEnded: ((orderId: String?) -> Unit)? = null
}

/** The handlers a mount hands its adapter: every error carries [order]'s method, behind [gate]. */
internal fun MeldEventHandlers.forMount(order: MeldOrder, gate: TerminalGate): MeldEventHandlers {
    val onError = onError ?: return gated(gate)
    return MeldEventHandlers(onReady, onPaymentSubmitted, onStatusChange, onCancel) { error ->
        onError(error.copy(paymentMethodType = order.paymentMethodType))
    }.gated(gate)
}

data class MeldCapabilities(
    val embeddable: Boolean,
    val surface: String,
    val requiresUserGesture: Boolean,
)

sealed class MeldMountException(message: String) : Exception(message) {
    /** No adapter handles the order. The detail lists whatever providers are supported. */
    class Unsupported(detail: String) : MeldMountException(detail)
    object MissingWidgetUrl :
        MeldMountException("Order has no paymentMethodResponseDetails.serviceProviderWidgetUrl to load.")

    /** This order's surface renders into a view, but it was mounted with an Activity instead of a host. */
    class MissingHost(label: String) :
        MeldMountException("$label renders into a view. Call Meld.mount(order, host, handlers) with a host ViewGroup.")

    /** The SDK presents this order's payment UI itself, but the host is not in an Activity on screen. */
    object PresentationUnavailable : MeldMountException(
        "No Activity on screen can present this payment. Mount on the main thread from a visible screen.",
    )
}

/**
 * Handle returned by [Meld.mount] — call [unmount] on teardown (navigation, dismissal).
 *
 * The handle STRONGLY owns the provider session: it is the mounted widget's lifecycle owner, so the
 * session must live exactly as long as the integrator keeps the handle. A weak reference would let a
 * session that isn't itself retained by the view tree be garbage-collected right after [Meld.mount]
 * returns — fatal for multi-step providers (e.g. Uphold), whose orchestrating session object owns the
 * WebView(s) rather than being one. No leak: retain this handle until you [unmount]; calling [unmount]
 * after teardown is a no-op.
 */
class MeldWidgetHandle internal constructor(
    val mode: String,
    private val session: MeldProviderSession,
    private val gate: TerminalGate,
) {
    fun unmount() {
        gate.release()
        session.unmount()
    }
}

object Meld {
    private const val TAG = "MeldSDK"
    private const val READINESS_TIMEOUT_MS = 5_000L

    @Volatile
    var environment: MeldEnvironment = MeldEnvironment.SANDBOX
        private set

    // Adapter registry — the only place provider knowledge lives. Dispatch is on
    // declared method/surface/protocol/version; only absent declarations use legacy matches. A new
    // entry here, never a change to the public API or the generic widget host.
    internal val adapters: List<MeldAdapter> = listOf(
        // Legacy IFRAME adapters each require a recognized widget origin.
        UpholdCardAdapter(),
        // Banxa carries no widget URL; its legacy signature uses the provider identity.
        BanxaCardAdapter(),
        BanxaGooglePayAdapter(),
        MercuryoCardAdapter(),
        HostedWalletLinkAdapter(),
        CoinmeCardAdapter(),
    )

    private val registry = MeldAdapterRegistry(adapters)
    private val deviceReadiness = DeviceReadiness()

    @JvmStatic
    fun configure(environment: MeldEnvironment) {
        if (this.environment != environment) {
            Log.i(TAG, "environment set to '${environment.raw}'.")
        }
        this.environment = environment
    }

    @JvmStatic
    fun capabilities(order: MeldOrder): MeldCapabilities =
        adapterFor(order)?.capabilities
            ?: MeldCapabilities(embeddable = false, surface = "unsupported", requiresUserGesture = false)

    /** Advisory pre-create discovery; eligibility and actual order validation still apply. */
    @JvmStatic
    fun presentationCapabilities(presentation: MeldHeadlessPresentation, paymentMethodType: String): MeldCapabilities =
        registry.adapter(presentation, paymentMethodType)?.capabilities
            ?: MeldCapabilities(embeddable = false, surface = "unsupported", requiresUserGesture = false)

    /**
     * Whether this device can pay with [paymentMethodType] at all, asked before you quote. `GOOGLE_PAY` asks
     * Google Pay for any card, `APPLE_PAY` is [MeldReadiness.Unavailable], and a method with no device
     * precondition, such as a card, is [MeldReadiness.Unknown]. [onResult] runs once, on the main thread.
     */
    @JvmStatic
    fun paymentMethodReadiness(context: Context, paymentMethodType: String, onResult: (MeldReadiness) -> Unit) {
        deviceReadiness.ask(context, paymentMethodType, MainScheduler, READINESS_TIMEOUT_MS, onResult)
    }

    /**
     * Whether this device can pay with a quote row's method, asked before you create the order. Pass the
     * row's `headlessPresentation` and `paymentMethodType`. [onResult] runs once, on the main thread.
     */
    @JvmStatic
    fun presentationReadiness(
        context: Context,
        presentation: MeldHeadlessPresentation,
        paymentMethodType: String,
        onResult: (MeldReadiness) -> Unit,
    ) {
        val query = ReadinessQuery(context, presentation, paymentMethodType)
        askReadiness(registry.adapter(presentation, paymentMethodType), query, MainScheduler, READINESS_TIMEOUT_MS, onResult)
    }

    /**
     * Mount the provider widget into a host [ViewGroup] you own. Returns a handle; call
     * `handle.unmount()` to tear down.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(MeldMountException::class)
    fun mount(
        order: MeldOrder,
        host: ViewGroup,
        handlers: MeldEventHandlers = MeldEventHandlers(),
    ): MeldWidgetHandle = mountWith(order, handlers) { adapter, gated -> adapter.mount(order, host, gated) }

    /**
     * [mount] into a host [ViewGroup], with a [theme] for the payment form: colours, corner radius and
     * font. Applied by a form that supports it, today the Banxa card form; other surfaces ignore it.
     * A value the form cannot use is dropped on its own, so a theme never makes this throw, and a null
     * theme is the same as the three-argument call.
     */
    @JvmStatic
    @Throws(MeldMountException::class)
    fun mount(
        order: MeldOrder,
        host: ViewGroup,
        handlers: MeldEventHandlers,
        theme: MeldTheme?,
    ): MeldWidgetHandle = mountWith(order, handlers) { adapter, gated -> adapter.mount(order, host, gated, theme) }

    /**
     * Mount an order whose surface draws into no view of yours (`capabilities.embeddable == false`) for
     * the life of [activity]. The payment ends only when [activity] is destroyed or you call
     * `handle.unmount()`, not when one of your views leaves its window. An embeddable order throws
     * [MeldMountException.MissingHost]. Call on the main thread.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(MeldMountException::class)
    fun mount(
        order: MeldOrder,
        activity: Activity,
        handlers: MeldEventHandlers = MeldEventHandlers(),
    ): MeldWidgetHandle = mountWith(order, handlers) { adapter, gated -> adapter.mount(order, activity, gated) }

    private inline fun mountWith(
        order: MeldOrder,
        handlers: MeldEventHandlers,
        present: (MeldAdapter, MeldEventHandlers) -> MeldProviderSession,
    ): MeldWidgetHandle {
        val adapter = adapterFor(order) ?: run {
            val type = order.paymentMethodType ?: "null"
            val mode = order.paymentMethodResponseDetails?.renderMode ?: "null"
            val supported = adapters.joinToString(", ") { it.label }
            throw MeldMountException.Unsupported(
                "No embeddable adapter for paymentMethodType=$type renderMode=$mode. " +
                    "This SDK supports: $supported. " +
                    "Guard with Meld.capabilities(order).surface != \"unsupported\" before mount.",
            )
        }
        // The adapter owns how its widget is rendered (URL in a WebView, provider SDK, …).
        // Gate here rather than in a host's dispatch so it also covers adapters that invoke a
        // handler directly — see TerminalGate.
        val gate = TerminalGate()
        val session = present(adapter, handlers.forMount(order, gate))
        return MeldWidgetHandle(adapter.capabilities.surface, session, gate)
    }

    /**
     * Run the customer's requirements session before you create the order: Meld plans each step, and the SDK
     * runs the ones it can, asking [handlers] for what only your app can supply. Hosted pages open in a Custom
     * Tab. [onResult] runs once, on the main thread; destroying [activity] cancels the run. Call on the main
     * thread. The session runs against the environment set with [configure]; one minted in another environment
     * is refused with 401 and ends `EXPIRED` after the one [MeldReadyHandlers.renewSession].
     */
    @JvmStatic
    @JvmOverloads
    fun ensureReady(
        activity: ComponentActivity,
        session: MeldRequirementsSession,
        handlers: MeldReadyHandlers,
        options: MeldReadyOptions = MeldReadyOptions(),
        onResult: (MeldReadyResult) -> Unit,
    ): MeldReadyHandle {
        val loop = RequirementsLoop(environment, handlers, options, BrowserPresenter(activity), onResult)
        loop.bind(activity.lifecycle)
        loop.start(session)
        return loop
    }

    /**
     * Open the hosted verification page a create refusal carried (`serviceProviderDetails.hostedVerificationUrl`),
     * then create again with a new `externalOrderId`. [onClose] runs on the main thread once the customer is back.
     * Throws [IllegalArgumentException] for a page that is not https, and [ActivityNotFoundException] when no
     * app on the device can open it. Call on the main thread.
     */
    @JvmStatic
    @Throws(ActivityNotFoundException::class)
    fun openHostedVerification(activity: ComponentActivity, url: String, onClose: () -> Unit) {
        require(isHttpsPage(url)) { "openHostedVerification opens https pages only." }
        BrowserPresenter(activity).present(url, onClose)
            ?: throw ActivityNotFoundException("No app on this device can open the verification page.")
    }

    /** First registered adapter that handles the order, or null if none do. */
    internal fun adapterFor(order: MeldOrder): MeldAdapter? {
        return registry.adapter(order)
    }
}

// MARK: - org.json -> Kotlin collections

internal fun JSONObject.toMap(): Map<String, Any?> {
    val map = LinkedHashMap<String, Any?>(length())
    for (key in keys()) {
        map[key] = unwrap(get(key))
    }
    return map
}

internal fun JSONArray.toList(): List<Any?> {
    val list = ArrayList<Any?>(length())
    for (i in 0 until length()) {
        list.add(unwrap(get(i)))
    }
    return list
}

private fun unwrap(value: Any?): Any? = when (value) {
    JSONObject.NULL -> null
    is JSONObject -> value.toMap()
    is JSONArray -> value.toList()
    else -> value
}
