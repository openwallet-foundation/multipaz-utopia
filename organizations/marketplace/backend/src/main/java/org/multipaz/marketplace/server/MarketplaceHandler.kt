package org.multipaz.marketplace.server

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.coroutines.withContext
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.multipaz.cbor.Tstr
import org.multipaz.claim.MdocClaim
import org.multipaz.documenttype.knowntypes.PaymentTransaction
import org.multipaz.rpc.backend.BackendEnvironment
import org.multipaz.rpc.backend.Configuration
import org.multipaz.rpc.client.RpcAuthorizedServerClient
import org.multipaz.rpc.handler.InvalidRequestException
import org.multipaz.rpc.handler.RpcAuthClientSession
import org.multipaz.rpc.handler.RpcExceptionMap
import org.multipaz.rpc.handler.RpcNotifier
import org.multipaz.server.common.enrollmentServerUrl
import org.multipaz.server.common.getBaseUrl
import org.multipaz.server.enrollment.ServerIdentity
import org.multipaz.server.enrollment.getServerIdentity
import org.multipaz.server.payment.PaymentProcessor
import org.multipaz.server.payment.PaymentProcessorStub
import org.multipaz.server.payment.PaymentTransactionRequest
import org.multipaz.util.Logger
import org.multipaz.util.toBase64Url
import org.multipaz.verification.MdocVerifiedPresentation
import org.multipaz.verifier.customization.VerifierAssistant
import org.multipaz.verifier.customization.VerifierPresentment
import java.lang.IllegalStateException
import kotlin.time.Clock

private const val TAG = "MarketplaceHandler"

// ---------------------------------------------------------------------------
// /marketplace/checkout handler
// ---------------------------------------------------------------------------

/**
 * Receives `{productId}` and returns `{dcql, transaction_data}` for the browser to pass directly
 * to `multipazVerifyCredentials()`.
 *
 * The product's name, price, and age-restricted flag are looked up from the server-side catalog by
 * id — never trusted from the request body. This is what keeps checkout authoritative: the client
 * cannot flip `ageRestricted` to skip the age check, nor send a cheaper `price` for a real payment.
 * `ageRestricted` selects the DCQL: age-restricted items (the alcohol aisle) request an
 * identity/age credential alongside payment; everything else requests payment only.
 */
suspend fun marketplaceCheckout(call: ApplicationCall) {
    val body = Json.parseToJsonElement(call.receiveText()).jsonObject
    val productId = body["productId"]?.jsonPrimitive?.intOrNull
        ?: throw InvalidRequestException("'productId' is missing or not an integer")
    val product = findCatalogProduct(productId)
        ?: throw InvalidRequestException("Unknown productId: $productId")

    val productName = product.name
    val ageRestricted = product.ageRestricted
    val amount = product.price.toDouble()

    val configuration = BackendEnvironment.getInterface(Configuration::class)!!
    val payeeAccount = configuration.getValue("payee_account")
        ?: throw IllegalStateException("'payee_account' is not configured")
    val serviceUrl = configuration.enrollmentServerUrl!!
    val paymentProcessor = getPaymentProcessor(serviceUrl)
    val paymentTransactionData = withContext(RpcAuthClientSession()) {
        paymentProcessor.createTransaction(PaymentTransactionRequest(
            payeeAccount = payeeAccount,
            description = productName,
            amount = amount,
            currency = "USD",
        ))
    }

    val transactionData = buildJsonArray {
        add(buildJsonObject {
            put("type", PaymentTransaction.identifier)
            put("credential_ids", buildJsonArray { add(JsonPrimitive("payment")) })
            put("payload", buildJsonObject {
                put("transaction_id", paymentTransactionData.transactionId)
                put("payee", buildJsonObject {
                    put("name", paymentTransactionData.payeeName)
                    put("id", payeeAccount)
                })
                put("amount", amount)
                put("currency", "USD")
            })
        })
    }
    Logger.i(TAG, "Checkout for '$productName' at $amount USD (ageRestricted=$ageRestricted)")

    val responsePayload = buildJsonObject {
        put("dcql", if (ageRestricted) MARKETPLACE_DCQL_QUERY else PAYMENT_ONLY_DCQL_QUERY)
        put("transaction_data", transactionData)
        put("nonce", paymentTransactionData.nonce.toByteArray().toBase64Url())
    }
    call.respondText(responsePayload.toString(), ContentType.Application.Json)
}

// ---------------------------------------------------------------------------
// DCQL query — static; parsed once.
// ---------------------------------------------------------------------------
//
// Per credential:
//   - id: stable key used to look the credential up in the response.
//   - format/meta: pin to the mdoc doctype.
//   - claims: every age-related field the credential might carry, each with an id used by
//     claim_sets to express "any of these is sufficient".
//   - claim_sets: ordered preferences. age_over_18 first (the definitive 18+ flag),
//     then age_over_21 (positive signal only — false does not imply <18, see CheckAgeTest),
//     then age_in_years, then birth_date as the last-resort fallback.
// The "payment" credential has no claim_sets — all four fields are required for the DPC check.

// The payment credential descriptor and its credential_set are identical in both DCQL queries, so
// they're defined once here and interpolated below. (JSON is whitespace-insensitive, so the extra
// indentation the interpolation introduces doesn't matter.)
private const val PAYMENT_CREDENTIAL = """
    {
      "id": "payment",
      "format": "mso_mdoc",
      "meta": { "doctype_value": "org.multipaz.payment.sca.1" },
      "claims": [
        { "path": ["org.multipaz.payment.sca.1", "issuer_name"] },
        { "path": ["org.multipaz.payment.sca.1", "masked_account_reference"] },
        { "path": ["org.multipaz.payment.sca.1", "payment_instrument_id"] },
        { "path": ["org.multipaz.payment.sca.1", "holder_name"] },
        { "path": ["org.multipaz.payment.sca.1", "expiry_date"] }
      ]
    }
"""

private const val PAYMENT_CREDENTIAL_SET = """
    {
      "purpose": "Payment",
      "options": [ ["payment"] ]
    }
"""

private val MARKETPLACE_DCQL_QUERY: JsonObject = Json.parseToJsonElement("""
{
  "credentials": [
    {
      "id": "photoid",
      "format": "mso_mdoc",
      "meta": { "doctype_value": "org.iso.23220.photoid.1" },
      "claims": [
        { "id": "given_name",   "path": ["org.iso.23220.1",         "given_name"] },
        { "id": "family_name",  "path": ["org.iso.23220.1",         "family_name"] },
        { "id": "birth_date",   "path": ["org.iso.23220.1",         "birth_date"] },
        { "id": "age_in_years", "path": ["org.iso.23220.1",         "age_in_years"] },
        { "id": "age_over_18",  "path": ["org.iso.23220.photoid.1", "age_over_18"] }
      ],
      "claim_sets": [
        ["age_over_18"],
        ["age_in_years"],
        ["birth_date"]
      ]
    },
    {
      "id": "mdl",
      "format": "mso_mdoc",
      "meta": { "doctype_value": "org.iso.18013.5.1.mDL" },
      "claims": [
        { "id": "given_name",   "path": ["org.iso.18013.5.1", "given_name"] },
        { "id": "family_name",  "path": ["org.iso.18013.5.1", "family_name"] },
        { "id": "birth_date",   "path": ["org.iso.18013.5.1", "birth_date"] },
        { "id": "age_in_years", "path": ["org.iso.18013.5.1", "age_in_years"] },
        { "id": "age_over_21",  "path": ["org.iso.18013.5.1", "age_over_21"] },
        { "id": "age_over_18",  "path": ["org.iso.18013.5.1", "age_over_18"] }
      ],
      "claim_sets": [
        ["age_over_18"],
        ["age_over_21"],
        ["age_in_years"],
        ["birth_date"]
      ]
    },
    {
      "id": "eupid",
      "format": "mso_mdoc",
      "meta": { "doctype_value": "eu.europa.ec.eudi.pid.1" },
      "claims": [
        { "id": "given_name",   "path": ["eu.europa.ec.eudi.pid.1", "given_name"] },
        { "id": "family_name",  "path": ["eu.europa.ec.eudi.pid.1", "family_name"] },
        { "id": "birth_date",   "path": ["eu.europa.ec.eudi.pid.1", "birth_date"] },
        { "id": "age_in_years", "path": ["eu.europa.ec.eudi.pid.1", "age_in_years"] },
        { "id": "age_over_21",  "path": ["eu.europa.ec.eudi.pid.1", "age_over_21"] },
        { "id": "age_over_18",  "path": ["eu.europa.ec.eudi.pid.1", "age_over_18"] }
      ],
      "claim_sets": [
        ["age_over_18"],
        ["age_over_21"],
        ["age_in_years"],
        ["birth_date"]
      ]
    },
    {
      "id": "aadhaar",
      "format": "mso_mdoc",
      "meta": { "doctype_value": "in.gov.uidai.aadhaar.1" },
      "claims": [
        { "id": "resident_name", "path": ["in.gov.uidai.aadhaar.1", "resident_name"] },
        { "id": "age_above18",   "path": ["in.gov.uidai.aadhaar.1", "age_above18"] },
        { "id": "birth_date",    "path": ["in.gov.uidai.aadhaar.1", "birth_date"] }
      ],
      "claim_sets": [
        ["age_above18"],
        ["birth_date"]
      ]
    },
    $PAYMENT_CREDENTIAL
  ],
  "credential_sets": [
    {
      "purpose": "Age verification for alcohol purchase",
      "options": [
        ["photoid"],
        ["mdl"],
        ["eupid"],
        ["aadhaar"]
      ]
    },
    $PAYMENT_CREDENTIAL_SET
  ]
}
""".trimIndent()).jsonObject

// ---------------------------------------------------------------------------
// Payment-only DCQL — used for non-age-restricted items (groceries). Requests
// just the "payment" credential; no identity/age claims are asked for.
// ---------------------------------------------------------------------------

private val PAYMENT_ONLY_DCQL_QUERY: JsonObject = Json.parseToJsonElement("""
{
  "credentials": [ $PAYMENT_CREDENTIAL ],
  "credential_sets": [ $PAYMENT_CREDENTIAL_SET ]
}
""".trimIndent()).jsonObject

// Identity/age credential ids that appear in the age-restricted DCQL. Their presence in a
// request's DCQL is what tells the assistant an age check is required.
private val AGE_CREDENTIAL_IDS = setOf("photoid", "mdl", "eupid", "aadhaar")

/**
 * Returns true if [dcql] asks for any identity/age credential — i.e. this was an age-restricted
 * checkout. Keyed off the request the backend actually built, so the age check can never be
 * skipped for an item that was sent through the age-restricted flow.
 */
fun dcqlRequestsAge(dcql: JsonObject): Boolean {
    val credentials = dcql["credentials"]?.jsonArray ?: return false
    return credentials.any { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull in AGE_CREDENTIAL_IDS }
}

/** Returns true if [dcql] asks for the payment credential (a checkout step, not an age-only step). */
fun dcqlRequestsPayment(dcql: JsonObject): Boolean {
    val credentials = dcql["credentials"]?.jsonArray ?: return false
    return credentials.any { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull == "payment" }
}

// ---------------------------------------------------------------------------
// VerifierAssistant — runs business logic after credential verification
// ---------------------------------------------------------------------------

class MarketplaceVerifierAssistant : VerifierAssistant {
    /** Accept all requests unchanged. */
    override suspend fun processRequest(request: JsonObject): JsonObject? = null

    /**
     * After credential verification succeeds, check age (only for age-restricted items) and DPC
     * validity. Returns a custom JsonObject with `approved`, `holderName`, `issuerName`, and
     * optionally `error`.
     */
    override suspend fun processResponse(presentment: VerifierPresentment): JsonObject {
        val response = presentment.response
        Logger.i(TAG, "Credential response keys: ${response.keys}")
        Logger.i(TAG, "Credential response: $response")

        // Age verification runs only when the request's DCQL asked for an identity/age credential
        // (i.e. an age-restricted item). Groceries skip this step and need payment only.
        if (dcqlRequestsAge(presentment.dcql)) {
            val idClaims = findIdClaims(response)
                ?: return buildJsonObject {
                    put("approved", false)
                    put("error", "No recognized identity credential was presented")
                }
            if (!checkAge(idClaims.second)) {
                Logger.i(TAG, "Age check failed for credential '${idClaims.first}'")
                return buildJsonObject {
                    put("approved", false)
                    put("error", "Age verification failed: must be 18 or older to purchase this item")
                }
            }
        }

        // Age-only presentation (progressive-disclosure step 1): no payment was requested, so there
        // is nothing to charge — report success once age passed. The payment (DPC) is a later step.
        if (!dcqlRequestsPayment(presentment.dcql)) {
            return buildJsonObject { put("approved", true) }
        }

        // DPC verification — credential_sets requires a "payment" entry, so its absence is a
        // contract violation, not a user-facing error.
        check(response["payment"] != null) { "DCQL guaranteed a 'payment' entry but none was returned" }

        // `response` is a protocol convenience projection and may omit the nested `claims`
        // object even though the wallet supplied the claims in its verified mdoc. Read receipt
        // fields from that issuer-signed presentation instead, just as UPay does for settlement.
        val payment = presentment.presentations.filterIsInstance<MdocVerifiedPresentation>()
            .find { it.docType == "org.multipaz.payment.sca.1" }
        val holderName = payment?.signedStringClaim("holder_name")
        val issuerName = payment?.signedStringClaim("issuer_name")

        if (holderName.isNullOrBlank() || issuerName.isNullOrBlank()) {
            Logger.i(TAG, "DPC check failed: holder_name='$holderName' issuer_name='$issuerName'")
            return buildJsonObject {
                put("approved", false)
                put("error", "Payment credential is missing required fields (holder_name or issuer_name).")
            }
        }

        // Process the transaction using payment service
        val configuration = BackendEnvironment.getInterface(Configuration::class)!!
        val serviceUrl = configuration.enrollmentServerUrl!!
        val paymentProcessor = getPaymentProcessor(serviceUrl)
        withContext(RpcAuthClientSession()) {
            paymentProcessor.commitTransaction(presentment.presentmentRecord)
        }

        Logger.i(TAG, "Purchase approved for $holderName via $issuerName")
        return buildJsonObject {
            put("approved", true)
            put("holderName", holderName)
            put("issuerName", issuerName)
        }
    }
}

internal suspend fun getPaymentProcessor(serviceUrl: String): PaymentProcessor {
    val exceptionMap = RpcExceptionMap.Builder().build()
    val dispatcher = RpcAuthorizedServerClient.connect(
        exceptionMap = exceptionMap,
        rpcEndpointUrl = "$serviceUrl/rpc",
        callingServerUrl = BackendEnvironment.getBaseUrl(),
        signingKey = getServerIdentity(ServerIdentity.PAYMENT_PROCESSOR)
    )
    return PaymentProcessorStub("payment", dispatcher, RpcNotifier.SILENT)
}


// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/**
 * Reads a text claim from the issuer-signed payment-card namespace, or null if absent or not text.
 * Device-signed claims are intentionally ignored.
 */
private fun MdocVerifiedPresentation.signedStringClaim(dataElementName: String): String? {
    val claim = issuerSignedClaims.filterIsInstance<MdocClaim>().find {
        it.namespaceName == "org.multipaz.payment.sca.1" && it.dataElementName == dataElementName
    }
    return (claim?.value as? Tstr)?.asTstr
}

/**
 * Returns the first recognized ID credential's key and its claims object,
 * or null if none is found.
 */
private fun findIdClaims(response: JsonObject): Pair<String, JsonObject>? {
    for (id in listOf("photoid", "mdl", "eupid", "aadhaar")) {
        val claims = response[id]?.jsonObject?.get("claims")?.jsonObject
        if (claims != null) return id to claims
    }
    return null
}

/**
 * Returns true if the age claims indicate the holder is 18 or older.
 *
 * Priority:
 * 1. age_over_18 / age_above18 (Boolean) — definitive 18+ check
 * 2. age_over_21 (Boolean) — true implies 18+; false does NOT mean under 18, so only used as a
 *    positive signal when no age_over_18 claim is present
 * 3. age_in_years (Integer >= 18)
 * 4. birth_date (ISO date string)
 */
fun checkAge(claims: JsonObject): Boolean {
    // Definitive 18+ flags — check these first per the verification flow spec
    claims["age_over_18"]?.jsonPrimitive?.booleanOrNull?.let { return it }
    claims["age_above18"]?.jsonPrimitive?.booleanOrNull?.let { return it }

    // age_over_21 = true implies 18+, but age_over_21 = false does NOT mean under 18
    // (e.g. a 20-year-old has age_over_21=false yet is still over 18)
    claims["age_over_21"]?.jsonPrimitive?.booleanOrNull?.let { if (it) return true }

    // Integer age
    claims["age_in_years"]?.jsonPrimitive?.intOrNull?.let { return it >= 18 }

    // Birth date fallback
    claims["birth_date"]?.jsonPrimitive?.contentOrNull?.let { dateStr ->
        return try {
            val birthDate = LocalDate.parse(dateStr)
            val today = Clock.System.now().toLocalDateTime(TimeZone.UTC).date
            val age = today.year - birthDate.year -
                if (today.month < birthDate.month ||
                    (today.month == birthDate.month && today.day < birthDate.day)
                ) 1 else 0
            age >= 18
        } catch (e: Exception) {
            Logger.e(TAG, "Could not parse birth_date '$dateStr'", e)
            false
        }
    }

    // No usable age claim found
    return false
}
