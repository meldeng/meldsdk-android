package io.meld.sdk

import android.app.Activity
import android.view.ViewGroup

/**
 * A normalized event the SDK relays to the integrator's [MeldEventHandlers]. A provider adapter
 * produces these from its widget; the host that renders the widget dispatches them.
 */
sealed class MeldEvent {
    object Ready : MeldEvent()
    object PaymentSubmitted : MeldEvent()
    data class StatusChange(val change: MeldStatusChange) : MeldEvent()
    object Cancel : MeldEvent()
    data class Error(val error: MeldError) : MeldEvent()
}

/** A live provider widget mounted into a host view. Call [unmount] to tear it down. */
interface MeldProviderSession {
    fun unmount()
}

/**
 * A provider/render-mode adapter. The SDK is a container manager and event relay; everything
 * provider-specific — which orders it embeds, how its widget is rendered, and how the widget's
 * events map to Meld events — lives behind this interface. Supporting a new provider is a new
 * adapter in the registry, never a change to the public API.
 *
 * A provider that renders by loading a signed URL in a WebView (e.g. Mercuryo) can build on the
 * generic [WebViewHost]; one that renders via its own SDK into a container would mount that
 * instead — the SDK doesn't care which, it just calls [mount].
 */
internal interface MeldAdapter {
    /**
     * Human-readable "(paymentMethodType / renderMode)" this adapter handles. Used to build the
     * "unsupported order" error so it stays truthful as adapters are added.
     */
    val label: String

    /** Authoritative declarations; legacy matches apply only when no descriptor is present. */
    val presentations: List<AdapterPresentation> get() = emptyList()

    /** What this adapter can do with a matching order. */
    val capabilities: MeldCapabilities

    /**
     * Whether a declared order carries the payload and transport its protocol needs. Checked before the
     * registry reports this adapter, so [Meld.capabilities] never promises an order that [mount] refuses.
     */
    fun acceptsDeclaredOrder(order: MeldOrder): Boolean = true

    /** Whether this device can pay [query]'s method before an order exists. Answer once, from any thread. */
    fun readiness(query: ReadinessQuery, onResult: (MeldReadiness) -> Unit) = onResult(capabilityReadiness(capabilities))

    /**
     * Whether this adapter handles the given order discriminators. [widgetUrl] lets an adapter
     * distinguish providers that share a (paymentMethodType, renderMode) — e.g. two `IFRAME` card
     * providers — by widget host.
     */
    fun matches(paymentMethodType: String?, renderMode: String?, widgetUrl: String?): Boolean

    /**
     * Order-level match — what the registry dispatches on. Defaults to the three-discriminator
     * [matches], so adapters identified by widget host (Mercuryo, Uphold) need not implement it.
     * Adapters for providers that carry no widget URL — where the discriminator is a detail field
     * such as `sdkSessionFlow` — override this instead of trying to infer the provider from a null URL.
     */
    fun matches(order: MeldOrder): Boolean = matches(
        order.paymentMethodType,
        order.paymentMethodResponseDetails?.renderMode,
        order.paymentMethodResponseDetails?.serviceProviderWidgetUrl,
    )

    /**
     * Render the order's widget into the host view, wiring its lifecycle to [handlers], and
     * return a session to tear it down. Throws if the order lacks what this adapter needs.
     */
    @Throws(MeldMountException::class)
    fun mount(order: MeldOrder, host: ViewGroup, handlers: MeldEventHandlers): MeldProviderSession

    /**
     * [mount] with the integrator's theme. Only an adapter whose surface can be themed overrides it;
     * every other adapter mounts as it always has and the theme is ignored.
     */
    @Throws(MeldMountException::class)
    fun mount(order: MeldOrder, host: ViewGroup, handlers: MeldEventHandlers, theme: MeldTheme?): MeldProviderSession =
        mount(order, host, handlers)

    /** Present the order for the life of [activity], with no host view. Only an adapter that draws into none supports it. */
    @Throws(MeldMountException::class)
    fun mount(order: MeldOrder, activity: Activity, handlers: MeldEventHandlers): MeldProviderSession =
        throw MeldMountException.MissingHost(label)
}
