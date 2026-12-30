package org.multipaz.records.payment

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.multipaz.sdjwt.DelegatedSdJwt
import kotlin.time.Instant

/** The fixtures are chains signed by CredentAgent 0.7.0 with its simulated wallet. */
class AgentMandateTest {
    private fun fixture(name: String): JsonObject = Json.parseToJsonElement(
        javaClass.getResource("/ap2/chain-$name.json")!!.readText()
    ).jsonObject

    private fun JsonObject.str(key: String) = this[key]!!.jsonPrimitive.content

    private suspend fun signedAt(chain: String): Instant = Instant.fromEpochSeconds(
        DelegatedSdJwt.fromCompactSerialization(chain).rootSdJwt.jwtBody["iat"]!!.jsonPrimitive.long + 1
    )

    private suspend fun verify(
        f: JsonObject,
        checkout: String = f.str("checkout"),
        payment: String = f.str("payment"),
        nonce: String = f.str("nonce"),
        now: Instant? = null,
        trusted: Boolean = true,
        merchantId: String? = null,
    ) = verifyAgentMandate(
        checkout = checkout,
        payment = payment,
        nonce = nonce,
        audience = f.str("audience"),
        merchantId = merchantId ?: f.str("audience").substringAfter("//").trimEnd('/'),
        now = now ?: signedAt(f.str("payment")),
        isTrustedIssuer = { trusted },
    )

    @Test
    fun acceptsBothWalletLayouts() = runTest {
        for (name in listOf("plain", "delegated")) {
            val verified = verify(fixture(name))
            assertEquals(8900L, verified.amountCents)
            assertEquals("USD", verified.currency)
            assertEquals(10000L, verified.perPurchaseCents)
            assertEquals(10000L, verified.totalCents)
            assertEquals("demo-instrument-0001", verified.payerAccount)
        }
    }

    private fun refused(block: suspend () -> Unit) {
        assertThrows(MandateRefused::class.java) { runTest { block() } }
    }

    @Test
    fun refusesWhatWasNotSigned() {
        val f = fixture("plain")
        val other = fixture("delegated")
        refused { verify(f, nonce = "other") }
        refused { verify(f, trusted = false) }
        refused { verify(f, checkout = other.str("checkout")) }
        refused { verify(f, payment = f.str("payment").dropLast(8) + "AAAAAAA~") }
        refused { verify(f, merchantId = "shop.example") }
        refused { verify(f, now = signedAt(f.str("payment")) + kotlin.time.Duration.parse("2h")) }
    }

    @Test
    fun refusesLimitsItCannotEnforce() = runTest {
        val f = fixture("plain")
        val chain = DelegatedSdJwt.fromCompactSerialization(f.str("payment"))
        val open = chain.delegations.let { _ ->
            verify(f).openPayment
        }
        assertEquals(10000L to 10000L, spendingLimits(open))
        val constraints = open["constraints"]!!.jsonArray
        fun with(list: List<kotlinx.serialization.json.JsonElement>) =
            JsonObject(open + ("constraints" to kotlinx.serialization.json.JsonArray(list)))
        val unknown = Json.parseToJsonElement("""{"type":"payment.execution_date"}""")
        assertThrows(MandateRefused::class.java) { spendingLimits(with(constraints + unknown)) }
        assertThrows(MandateRefused::class.java) {
            spendingLimits(with(constraints.filter { it.jsonObject.str("type") != "payment.budget" }))
        }
    }
}
