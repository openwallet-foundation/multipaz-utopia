package org.multipaz.records.payment

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.multipaz.rpc.backend.BackendEnvironment
import org.multipaz.storage.Storage
import org.multipaz.storage.ephemeral.EphemeralStorage
import kotlin.reflect.KClass
import kotlin.reflect.cast
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private const val PAYER = "20000002"
private const val SHOP = "10000001"

class AgentLedgerTest {
    private val now = Instant.fromEpochSeconds(1_800_000_000)

    private class TestEnvironment(private val storage: Storage) : BackendEnvironment {
        override fun <T : Any> getInterface(clazz: KClass<T>): T? =
            if (clazz == Storage::class) clazz.cast(storage) else null
    }

    private fun bank(block: suspend () -> Unit) = runTest {
        withContext(TestEnvironment(EphemeralStorage())) {
            PaymentAccount.restore("payer", PAYER)
            PaymentAccount.restore("shop", SHOP)
            fund(PAYER, 200.0)
            block()
        }
    }

    private suspend fun fund(account: String, balance: Double) {
        BackendEnvironment.getTable(PaymentAccount.accountTableSpec).update(
            key = account,
            data = kotlinx.io.bytestring.ByteString(PaymentAccount("payer", balance).toCbor())
        )
    }

    private suspend fun BackendEnvironment.Companion.getTable(spec: org.multipaz.storage.StorageTableSpec) =
        currentStorage().getTable(spec)

    private suspend fun currentStorage(): Storage =
        kotlin.coroutines.coroutineContext[BackendEnvironment.Key]!!.getInterface(Storage::class)!!

    private fun purchase(key: String, cents: Long, mandate: String = "m1", total: Long = 10000) =
        VerifiedAgentPayment(mandate, key, PAYER, "Payer", cents, "USD", 10000, total, JsonObject(emptyMap()))

    private suspend fun reserve(payment: VerifiedAgentPayment, at: Instant = now) =
        AgentLedger.reserve(payment, SHOP, "Shop", at)

    private suspend fun balance(account: String) = PaymentAccount.get(account).balance

    private suspend fun refused(block: suspend () -> Unit) =
        assertTrue("expected a refusal", runCatching { block() }.exceptionOrNull() is MandateRefused)

    @Test
    fun capturesOnceHoweverOftenAsked() = bank {
        val id = reserve(purchase("p1", 8900))
        assertEquals(id, reserve(purchase("p1", 8900)))
        assertEquals(200.0, balance(PAYER), 0.001)
        assertEquals(AgentLedger.capture(id, now), AgentLedger.capture(id, now))
        assertEquals(id, reserve(purchase("p1", 8900)))
        assertEquals(111.0, balance(PAYER), 0.001)
        assertEquals(89.0, balance(SHOP), 0.001)
        assertEquals(1, PaymentAccount.getTransactions(PAYER).size)
        refused { AgentLedger.release(id) }
    }

    @Test
    fun holdsTheMandateToItsTotal() = bank {
        val first = reserve(purchase("p1", 6000))
        refused { reserve(purchase("p2", 4001)) }
        AgentLedger.capture(first, now)
        refused { reserve(purchase("p2", 4001)) }
        reserve(purchase("p3", 4000))
        reserve(purchase("p4", 4000, mandate = "another"))
    }

    @Test
    fun neverOverdrawsAndHeldMoneyIsNotSpendable() = bank {
        fund(PAYER, 100.0)
        val id = reserve(purchase("p1", 8900))
        refused { reserve(purchase("p2", 1200, mandate = "another")) }
        refused { AgentLedger.requireUnheld(PAYER, 1101, now) }
        AgentLedger.requireUnheld(PAYER, 1100, now)
        AgentLedger.release(id)
        AgentLedger.release(id)
        AgentLedger.requireUnheld(PAYER, 1_000_000, now)
        assertEquals(100.0, balance(PAYER), 0.001)
        refused { AgentLedger.capture(id, now) }
    }

    @Test
    fun aCaptureThatDidNotFinishIsNeverRepeated() = bank {
        val id = reserve(purchase("p1", 8900))
        // Fails inside the move: the shop's account is gone by the time it is credited.
        BackendEnvironment.getTable(PaymentAccount.accountTableSpec).delete(SHOP)
        assertTrue(runCatching { AgentLedger.capture(id, now) }.isFailure)
        PaymentAccount.restore("shop", SHOP)
        refused { AgentLedger.capture(id, now) }
        refused { AgentLedger.release(id) }
        assertEquals(200.0, balance(PAYER), 0.001)
        // It still counts against the mandate.
        refused { reserve(purchase("p2", 2000)) }
    }

    @Test
    fun anAbandonedReservationExpires() = bank {
        val id = reserve(purchase("p1", 8900))
        val later = now + 1.hours
        refused { AgentLedger.capture(id, later) }
        reserve(purchase("p2", 10000), later)
        assertEquals(200.0, balance(PAYER), 0.001)
    }

    @Test
    fun purchasesAtTheSameTimeCannotExceedTheLimit() = bank {
        kotlinx.coroutines.coroutineScope {
            val results = (1..5).map { async { runCatching { reserve(purchase("p$it", 4000)) } } }.awaitAll()
            assertEquals(2, results.count { it.isSuccess })
        }
    }
}
