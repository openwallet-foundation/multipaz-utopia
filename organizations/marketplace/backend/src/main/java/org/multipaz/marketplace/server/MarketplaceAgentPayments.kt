package org.multipaz.marketplace.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.multipaz.rpc.backend.BackendEnvironment
import org.multipaz.rpc.backend.Configuration
import org.multipaz.rpc.handler.InvalidRequestException
import org.multipaz.rpc.handler.RpcAuthClientSession
import org.multipaz.server.common.enrollmentServerUrl
import org.multipaz.server.payment.MandatePaymentRequest
import org.multipaz.server.payment.PaymentProcessor
import java.security.MessageDigest
import kotlinx.coroutines.withContext

// Settlement of agent (away) purchases, for the MCP server only:
//   POST /agent-payments/reserve  {checkout, payment, nonce, audience}  -> {reservationId}
//   POST /agent-payments/capture  {reservationId}                       -> {transactionId}
//   POST /agent-payments/release  {reservationId}                       -> {released}
// nginx exposes every route of this server, so all three need the shared token. Without
// `agent_settlement_token` and `agent_settlement_merchant_id` configured they do not exist.

/** Whether [header] is `Bearer <token>`, compared in constant time. */
internal fun hasBearerToken(header: String?, token: String): Boolean =
    header != null && MessageDigest.isEqual(header.toByteArray(), "Bearer $token".toByteArray())

suspend fun marketplaceAgentPayment(call: ApplicationCall, step: String) {
    val configuration = BackendEnvironment.getInterface(Configuration::class)!!
    val token = configuration.getValue("agent_settlement_token")
    val merchantId = configuration.getValue("agent_settlement_merchant_id")
    if (token.isNullOrEmpty() || merchantId.isNullOrEmpty()) {
        call.respondJson(HttpStatusCode.NotFound, buildJsonObject { put("error", "settlement is off") })
        return
    }
    if (!hasBearerToken(call.request.header("Authorization"), token)) {
        call.respondJson(HttpStatusCode.Unauthorized, buildJsonObject { put("error", "unauthorized") })
        return
    }
    val body = Json.parseToJsonElement(call.receiveText()).jsonObject
    fun text(name: String) = body[name]?.jsonPrimitive?.content
        ?: throw InvalidRequestException("'$name' is missing")
    try {
        val processor = getPaymentProcessor(configuration.enrollmentServerUrl!!)
        val (name, value) = withContext(RpcAuthClientSession()) {
            when (step) {
                "reserve" -> "reservationId" to processor.reserveMandatePayment(
                    MandatePaymentRequest(
                        checkout = text("checkout"),
                        payment = text("payment"),
                        nonce = text("nonce"),
                        audience = text("audience"),
                        merchantId = merchantId,
                        payeeAccount = configuration.getValue("payee_account")
                            ?: throw IllegalStateException("'payee_account' is not configured")
                    )
                )
                "capture" -> "transactionId" to processor.captureReservation(text("reservationId"))
                else -> "released" to processor.releaseReservation(text("reservationId"))
            }
        }
        call.respondJson(HttpStatusCode.OK, buildJsonObject { put(name, value) })
    } catch (err: InvalidRequestException) {
        // A refusal is an answer; anything else fails the request so that the caller retries.
        call.respondJson(HttpStatusCode.Conflict, buildJsonObject { put("error", err.message) })
    }
}

private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: JsonObject) =
    respondText(body.toString(), ContentType.Application.Json, status)
