package org.multipaz.records.payment

import kotlinx.coroutines.CancellationException
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.multipaz.crypto.Algorithm
import org.multipaz.crypto.Crypto
import org.multipaz.crypto.X509CertChain
import org.multipaz.sdjwt.DelegatedSdJwt
import org.multipaz.sdjwt.VerifiedDelegatedSdJwt
import org.multipaz.util.fromBase64Url
import org.multipaz.util.toBase64Url
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** A mandate, or a purchase made under it, that must not be paid. */
class MandateRefused(message: String) : Exception(message)

/** An agent purchase whose signatures and terms were checked. Amounts are in cents. */
data class VerifiedAgentPayment(
    /** Identifies what the wallet signed, without the signature: the key to what was spent under it. */
    val mandateKey: String,
    /** Identifies what the agent signed: the same purchase always has the same key. */
    val purchaseKey: String,
    val payerAccount: String,
    val payerName: String,
    val amountCents: Long,
    val currency: String,
    val perPurchaseCents: Long,
    val totalCents: Long,
    val openPayment: JsonObject
)

private val CLOCK_SKEW = 1.minutes

private fun refuse(message: String): Nothing = throw MandateRefused(message)

/**
 * Verifies the two chains of an agent purchase (AP2 checkout and payment mandates).
 *
 * Multipaz checks the signatures, bindings, nonce and audience; everything about what was
 * agreed is checked here. It is deliberately stricter than the store: one product per purchase,
 * and any limit it cannot enforce is a refusal.
 *
 * @param merchantId the id the store puts in its checkouts; the mandate must allow it.
 * @param isTrustedIssuer whether the card's certificate chain is one this processor trusts.
 */
suspend fun verifyAgentMandate(
    checkout: String,
    payment: String,
    nonce: String,
    audience: String,
    merchantId: String,
    now: Instant,
    isTrustedIssuer: suspend (X509CertChain) -> Boolean
): VerifiedAgentPayment = try {
    val checkoutChain = DelegatedSdJwt.fromCompactSerialization(checkout)
    val paymentChain = DelegatedSdJwt.fromCompactSerialization(payment)
    val certChain = paymentChain.rootSdJwt.x5c ?: refuse("The card names no issuer certificate")
    if (!isTrustedIssuer(certChain)) {
        refuse("The payment card is not from a trusted issuer")
    }
    val issuerKey = certChain.certificates.first().ecPublicKey

    suspend fun check(chain: DelegatedSdJwt): VerifiedDelegatedSdJwt {
        val verified = chain.verify(
            issuerKey = issuerKey,
            checkNonce = { it == nonce },
            checkAudience = { it == audience },
            checkCreationTime = { it <= now + CLOCK_SKEW }
        )
        if (verified.delegations.size != 2) refuse("Expected the wallet's hop and the agent's hop")
        return verified
    }

    val checkoutResult = check(checkoutChain)
    val paymentResult = check(paymentChain)
    fun jwtOf(serialization: String) = serialization.substringBefore('~')
    fun walletJwt(chain: DelegatedSdJwt) = jwtOf(chain.delegations[0].compactSerialization)
    if (jwtOf(checkoutChain.rootSdJwt.compactSerialization) !=
        jwtOf(paymentChain.rootSdJwt.compactSerialization) ||
        walletJwt(checkoutChain) != walletJwt(paymentChain)
    ) {
        refuse("The checkout and payment permissions were not signed together")
    }

    val root = paymentResult.rootPayload
    val nowSeconds = now.epochSeconds
    root.number("exp")?.let { if (nowSeconds >= it) refuse("The payment card has expired") }
    root.number("nbf")?.let { if (nowSeconds + 60 < it) refuse("The payment card is not valid yet") }
    val account = root.text("payment_instrument_id")
        ?: refuse("The card does not disclose a payment account")

    fun mandates(result: VerifiedDelegatedSdJwt, open: String, closed: String): Pair<JsonObject, JsonObject> {
        val pair = result.delegations.map { it.delegatePayloads.single() }
        if (pair[0].text("vct") != open || pair[1].text("vct") != closed) refuse("Unexpected mandate type")
        for (mandate in pair) {
            val expires = mandate.number("exp") ?: refuse("A mandate has no expiry")
            if (nowSeconds >= expires) refuse("The mandate has expired")
        }
        return pair[0] to pair[1]
    }

    val (openCheckout, closedCheckout) =
        mandates(checkoutResult, "mandate.checkout.open.1", "mandate.checkout.1")
    val (openPayment, closedPayment) =
        mandates(paymentResult, "mandate.payment.open.1", "mandate.payment.1")

    val checkoutJwt = closedCheckout.text("checkout_jwt") ?: refuse("No checkout")
    val checkoutHash = digest(checkoutJwt)
    if (closedCheckout.text("checkout_hash") != checkoutHash ||
        closedPayment.text("transaction_id") != checkoutHash
    ) {
        refuse("The payment does not pay this checkout")
    }
    // The store's own signature protects the store, which is the caller; what matters to the
    // payer is what the agent signed, so the cart is only read.
    val cart = Json.parseToJsonElement(
        checkoutJwt.split(".")[1].fromBase64Url().decodeToString()
    ).jsonObject

    val (perPurchase, total) = spendingLimits(openPayment)
    checkPayee(openCheckout, openPayment, closedPayment, cart, merchantId)
    val reference = openPayment.constraint("payment.reference")?.text("conditional_transaction_id")
    if (reference != digest(canonical(openCheckout))) {
        refuse("The payment permission belongs to another checkout permission")
    }
    checkItems(openCheckout, cart)

    val amount = closedPayment["payment_amount"]?.jsonObject ?: refuse("No payment amount")
    val cents = amount.number("amount") ?: refuse("The amount is not a number of cents")
    val currency = amount.text("currency")
    val cartTotal = cart["totals"]?.jsonArray?.map { it.jsonObject }
        ?.singleOrNull { it.text("type") == "total" }?.number("amount")
    if (cents <= 0 || cents != cartTotal || currency != cart.text("currency")) {
        refuse("The payment is not the checkout's total")
    }
    if (currency != "USD") refuse("Only USD is supported")
    if (cents > perPurchase) refuse("The amount is over the per-purchase limit")

    val walletHop = walletJwt(paymentChain)
    val agentHop = jwtOf(paymentChain.delegations[1].compactSerialization)
    VerifiedAgentPayment(
        mandateKey = digest(walletHop.substringBeforeLast('.')),
        purchaseKey = digest(agentHop.substringBeforeLast('.')),
        payerAccount = account,
        payerName = root.text("holder_name") ?: "Card holder",
        amountCents = cents,
        currency = currency,
        perPurchaseCents = perPurchase,
        totalCents = total,
        openPayment = openPayment
    )
} catch (err: CancellationException) {
    throw err
} catch (err: MandateRefused) {
    throw err
} catch (err: Exception) {
    refuse("The signed mandate could not be verified: ${err.message}")
}

/** The per-purchase and total limits of an open payment mandate, both required, in cents. */
fun spendingLimits(openPayment: JsonObject): Pair<Long, Long> {
    val known = setOf("payment.reference", "payment.allowed_payees", "payment.amount_range", "payment.budget")
    val constraints = openPayment["constraints"]?.jsonArray?.map { it.jsonObject }
        ?: refuse("The mandate sets no limits")
    constraints.firstOrNull { it.text("type") !in known }?.let {
        refuse("The mandate has a limit this processor cannot enforce: ${it.text("type")}")
    }
    // Every copy of a limit applies, so the tightest one is the limit.
    fun limit(type: String): Long = constraints.filter { it.text("type") == type }.map {
        if (it.text("currency") != "USD" || it.containsKey("min")) refuse("Unsupported $type")
        it.number("max") ?: refuse("$type has no maximum")
    }.minOrNull() ?: refuse("The mandate has no $type")
    return limit("payment.amount_range") to limit("payment.budget")
}

private fun checkPayee(
    openCheckout: JsonObject,
    openPayment: JsonObject,
    closedPayment: JsonObject,
    cart: JsonObject,
    merchantId: String
) {
    fun id(element: JsonElement?) = (element as? JsonObject)?.text("id")
    if (id(closedPayment["payee"]) != merchantId || id(cart["merchant"]) != merchantId) {
        refuse("The payment is not to this store")
    }
    fun allows(mandate: JsonObject, type: String) = mandate.constraint(type)
        ?.get("allowed")?.jsonArray?.any { id(it) == merchantId } == true
    if (!allows(openPayment, "payment.allowed_payees") ||
        !allows(openCheckout, "checkout.allowed_merchants")
    ) {
        refuse("The mandate does not allow this store")
    }
    openPayment["payee"]?.let { if (id(it) != merchantId) refuse("The mandate names another payee") }
}

private fun checkItems(openCheckout: JsonObject, cart: JsonObject) {
    val constraints = openCheckout["constraints"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
    val known = setOf("checkout.allowed_merchants", "checkout.line_items")
    if (constraints.any { it.text("type") !in known }) refuse("Unsupported checkout limit")
    val line = cart["line_items"]?.jsonArray?.singleOrNull()?.jsonObject
        ?: refuse("Only one product per purchase is supported")
    val sku = line["item"]?.jsonObject?.text("id") ?: refuse("The checkout names no product")
    val quantity = line.number("quantity") ?: refuse("The checkout names no quantity")
    val requirements = openCheckout.constraint("checkout.line_items")?.get("items")?.jsonArray
        ?: refuse("The mandate names no products")
    val allowed = requirements.map { it.jsonObject }.any { requirement ->
        val accepted = requirement["acceptable_items"]?.jsonArray?.map { it.jsonObject.text("id") }
        accepted != null && (accepted.isEmpty() || sku in accepted) &&
            quantity in 1..(requirement.number("quantity") ?: 0)
    }
    if (!allowed) refuse("The mandate does not allow this product")
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.number(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()

private fun JsonObject.constraint(type: String): JsonObject? =
    this["constraints"]?.jsonArray?.map { it.jsonObject }?.firstOrNull { it.text("type") == type }

private suspend fun digest(text: String): String =
    ByteString(Crypto.digest(Algorithm.SHA256, text.encodeToByteArray())).toByteArray().toBase64Url()

/** JSON with sorted keys and no spaces: what CredentAgent hashes to name a mandate's content. */
private fun canonical(value: JsonElement): String = when (value) {
    is JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
    is JsonObject -> value.keys.sorted().joinToString(",", "{", "}") {
        JsonPrimitive(it).toString() + ":" + canonical(value.getValue(it))
    }
    else -> value.toString()
}
