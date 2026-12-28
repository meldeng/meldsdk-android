package io.meld.demo

import io.meld.sdk.MeldEnvironment
import io.meld.sdk.MeldHeadlessPresentation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

// ⚠️ POC ONLY — DO NOT SHIP.
// This file talks to the Meld API directly, which puts your API key in the app binary. In a real
// app, quote/order creation happens on YOUR backend (the key never reaches the client); the app
// just receives the order JSON and hands it to MeldSDK. The SDK itself is frontend-only and never
// sees the key.

object DemoConfig {
    // Credentials come from local.properties (via BuildConfig) or an env var of the same name.
    val meldApiKey: String get() = BuildConfig.MELD_API_KEY
    val meldCustomerId: String get() = BuildConfig.MELD_CUSTOMER_ID

    /** API host. Defaults to sandbox; set MELD_API_HOST (e.g. `api-qa.meld.io`) for another env. */
    val apiBase: String
        get() = "https://" + BuildConfig.MELD_API_HOST.ifEmpty { "api-sb.meld.io" }

    /** The SDK environment matching [apiBase]: configure the backend that creates the order. */
    val environment: MeldEnvironment
        get() = when (BuildConfig.MELD_API_HOST) {
            "api-qa.meld.io" -> MeldEnvironment.QA
            "api.meld.io" -> MeldEnvironment.PRODUCTION
            else -> MeldEnvironment.SANDBOX
        }

    const val VERSION = "2026-05-01"

    // Fixed corridor for the demo: 15 USD -> USDC, US, Uphold card. MELD_AMOUNT overrides the amount.
    val SOURCE_AMOUNT: String = BuildConfig.MELD_AMOUNT.ifEmpty { "15" }

    /** demo-only: providers to ask for quotes (`MELD_PROVIDERS=BANXA`). Empty asks every headless provider. */
    val PROVIDERS: List<String> =
        BuildConfig.MELD_PROVIDERS.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
    const val SOURCE_CURRENCY = "USD"
    const val DESTINATION_CURRENCY = "USDC"
    const val COUNTRY = "US"
    const val DEFAULT_WALLET = "0x4838B106FCe9647Bdf1E7877BF73cE8B0BAD5f97"
}

data class DemoQuote(
    val serviceProvider: String,
    val destinationAmount: Double?,
    val totalFee: Double?,
    val exchangeRate: Double?,
    val kycMode: String?,
    val headlessPresentation: MeldHeadlessPresentation?,
)

class DemoException(message: String) : Exception(message)

/** Backend calls — in a real app, these live on your server. */
class OrderService {

    /**
     * The order's `clientIpAddress` must match the IP the WebView egresses on — Mercuryo binds the
     * widget signature to it — so discover the device's public IP and pass it on the order.
     */
    suspend fun publicIP(): String? = withContext(Dispatchers.IO) {
        for (host in listOf("https://api64.ipify.org?format=json", "https://api.ipify.org?format=json")) {
            try {
                val ip = JSONObject(URL(host).readText()).optString("ip")
                if (ip.isNotEmpty()) return@withContext ip
            } catch (e: Exception) {
                // try next host
            }
        }
        null
    }

    /**
     * `POST /payments/crypto/quote?integrationMode=HEADLESS` — one quote per headless-capable provider for
     * the corridor (no `serviceProviders` filter), so the user can pick which provider to use.
     */
    suspend fun quotes(paymentMethodType: String): List<DemoQuote> = withContext(Dispatchers.IO) {
        // Headless providers that quote on-behalf-of a customer (e.g. Uphold) require the customer id
        // on the quote itself, so the provider can resolve that customer's service-provider identity.
        val body = JSONObject(
            mapOf(
                "countryCode" to DemoConfig.COUNTRY,
                "sourceAmount" to DemoConfig.SOURCE_AMOUNT,
                "sourceCurrencyCode" to DemoConfig.SOURCE_CURRENCY,
                "destinationCurrencyCode" to DemoConfig.DESTINATION_CURRENCY,
                "paymentMethodType" to paymentMethodType,
            ),
        )
        if (DemoConfig.meldCustomerId.isNotEmpty()) body.put("customerId", DemoConfig.meldCustomerId)
        if (DemoConfig.PROVIDERS.isNotEmpty()) body.put("serviceProviders", JSONArray(DemoConfig.PROVIDERS))
        val (status, data) = post("/payments/crypto/quote?integrationMode=HEADLESS", body)
        val json = JSONObject(data)
        val quotes = json.optJSONArray("quotes")
        if (status !in 200..299 || quotes == null || quotes.length() == 0) {
            throw DemoException(json.optString("message").ifEmpty { "no quotes returned" })
        }
        buildList {
            for (i in 0 until quotes.length()) {
                val q = quotes.getJSONObject(i)
                val provider = q.optString("serviceProvider").ifEmpty { null } ?: continue
                add(
                    DemoQuote(
                        serviceProvider = provider,
                        destinationAmount = q.optDoubleOrNull("destinationAmount"),
                        totalFee = q.optDoubleOrNull("totalFee"),
                        exchangeRate = q.optDoubleOrNull("exchangeRate"),
                        kycMode = q.optString("kycMode").ifEmpty { null },
                        headlessPresentation = q.optJSONObject("headlessPresentation")?.toPresentation(),
                    ),
                )
            }
        }
    }

    /**
     * `POST /crypto/order/headless/onramp` — returns the raw order JSON to hand to `MeldOrder.fromJson`.
     * `serviceProvider` is whichever quote the user selected.
     */
    suspend fun createOrder(
        serviceProvider: String,
        paymentMethodType: String,
        customerId: String,
        wallet: String,
        clientIP: String?,
    ): String =
        withContext(Dispatchers.IO) {
            val body = JSONObject(
                buildMap<String, Any?> {
                    put("customerId", customerId)
                    put("externalOrderId", "android-demo-${System.currentTimeMillis()}")
                    put("serviceProvider", serviceProvider)
                    put("paymentMethodType", paymentMethodType)
                    put("sourceCurrencyCode", DemoConfig.SOURCE_CURRENCY)
                    put("sourceAmount", DemoConfig.SOURCE_AMOUNT)
                    put("destinationCurrencyCode", DemoConfig.DESTINATION_CURRENCY)
                    put("destinationWalletAddress", wallet)
                    put("countryCode", DemoConfig.COUNTRY)
                    if (clientIP != null) put("clientIpAddress", clientIP)
                    // demo-only: Banxa requires the customer's acceptance of its agreements on the order.
                    // A real app sends the moment its user actually accepted them.
                    if (BuildConfig.MELD_ACCEPT_TERMS) {
                        val now = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                            .apply { timeZone = TimeZone.getTimeZone("UTC") }
                            .format(Date())
                        put("verification", JSONObject(mapOf("agreementAcceptedAt" to now)))
                    }
                },
            )
            val (status, data) = post("/crypto/order/headless/onramp", body)
            if (status !in 200..299) { // headless order returns 201 Created
                val info = runCatching { JSONObject(data) }.getOrNull()
                val code = info?.optString("code")?.ifEmpty { null } ?: status.toString()
                val message = info?.optString("message")?.ifEmpty { null } ?: "order creation failed"
                throw DemoException("$code — $message")
            }
            data
        }

    /**
     * `POST /crypto/onramp/requirements-sessions` — returns the raw session JSON to hand to
     * `MeldRequirementsSession.fromJson`. The session is unversioned, so no `Meld-Version` is sent.
     */
    suspend fun mintRequirementsSession(serviceProvider: String, paymentMethodType: String, customerId: String): String =
        withContext(Dispatchers.IO) {
            val body = JSONObject(
                mapOf(
                    "customerId" to customerId,
                    "serviceProviders" to listOf(serviceProvider),
                    "order" to mapOf(
                        "paymentMethodType" to paymentMethodType,
                        "sourceCurrencyCode" to DemoConfig.SOURCE_CURRENCY,
                        "sourceAmount" to DemoConfig.SOURCE_AMOUNT.toBigDecimal(),
                        "destinationCurrencyCode" to DemoConfig.DESTINATION_CURRENCY,
                        "countryCode" to DemoConfig.COUNTRY,
                    ),
                ),
            )
            val (status, data) = post("/crypto/onramp/requirements-sessions", body, version = null)
            if (status !in 200..299) {
                val info = runCatching { JSONObject(data) }.getOrNull()
                val code = info?.optString("code")?.ifEmpty { null } ?: status.toString()
                throw DemoException("$code — requirements session failed")
            }
            data
        }

    private fun post(path: String, body: JSONObject, version: String? = DemoConfig.VERSION): Pair<Int, String> {
        val conn = (URL(DemoConfig.apiBase + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Authorization", "BASIC ${DemoConfig.meldApiKey}")
            if (version != null) setRequestProperty("Meld-Version", version)
            setRequestProperty("X-Idempotency-Key", UUID.randomUUID().toString())
            setRequestProperty("Content-Type", "application/json")
            doOutput = true
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            status to text
        } finally {
            conn.disconnect()
        }
    }
}

private fun JSONObject.toPresentation(): MeldHeadlessPresentation? {
    val surface = optString("surface").ifEmpty { return null }
    val protocol = optString("protocol").ifEmpty { return null }
    val version = optInt("version").takeIf { it > 0 } ?: return null
    return MeldHeadlessPresentation(surface, protocol, version)
}

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (has(key) && !isNull(key)) optDouble(key) else null
