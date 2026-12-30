package org.multipaz.records.payment

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.bytestring.ByteString
import org.multipaz.cbor.annotation.CborSerializable
import org.multipaz.rpc.backend.BackendEnvironment
import org.multipaz.rpc.backend.getTable
import org.multipaz.storage.StorageTableSpec
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** Serializes every change to balances and reservations on this (single) server. */
internal val ledgerLock = Mutex()

/** Money held, and then moved, for one agent purchase. */
@CborSerializable
data class AgentReservation(
    val mandateKey: String,
    val payerAccount: String,
    val payerName: String,
    val payeeAccount: String,
    val payeeName: String,
    val amountCents: Long,
    val currency: String,
    val state: String,
    val expiresAt: Instant
) {
    companion object
}

/**
 * Reserve, capture and release for agent purchases, and what each mandate has spent.
 *
 * A reservation is named by its purchase key, so asking again for the same signed purchase never
 * holds or moves money twice. Released and expired ones are kept, as the record that nothing was paid.
 */
object AgentLedger {
    private const val HELD = "held"
    private const val CAPTURED = "captured"
    private const val RELEASED = "released"
    // The balances are being changed. Left in this state by a failure, only the statement says
    // whether they were, so the money is never moved again.
    private const val CAPTURING = "capturing"
    private val HOLD_TIME = 15.minutes

    private val tableSpec = StorageTableSpec(
        name = "AgentReservations",
        supportPartitions = false,
        supportExpiration = false
    )

    private fun AgentReservation.isHeld(now: Instant) = state == HELD && now < expiresAt

    private suspend fun all(): List<Pair<String, AgentReservation>> =
        BackendEnvironment.getTable(tableSpec).enumerateWithData().map { (id, data) ->
            id to AgentReservation.fromCbor(data.toByteArray())
        }

    private suspend fun find(id: String): AgentReservation? =
        BackendEnvironment.getTable(tableSpec).get(id)
            ?.let { AgentReservation.fromCbor(it.toByteArray()) }

    private suspend fun unheldCents(account: String, now: Instant): Long {
        val held = all().map { it.second }
            .filter { it.payerAccount == account && it.isHeld(now) }
            .sumOf { it.amountCents }
        return (PaymentAccount.get(account).balance * 100).roundToLong() - held
    }

    suspend fun reserve(
        payment: VerifiedAgentPayment,
        payeeAccount: String,
        payeeName: String,
        now: Instant
    ): String = ledgerLock.withLock {
        val id = payment.purchaseKey
        val existing = find(id)
        if (existing != null &&
            (existing.state == CAPTURED || existing.state == CAPTURING || existing.isHeld(now))) {
            return@withLock id
        }
        if (payment.payerAccount == payeeAccount) throw MandateRefused("Cannot pay to yourself")
        val spent = all().map { it.second }
            .filter {
                it.mandateKey == payment.mandateKey &&
                    (it.state == CAPTURED || it.state == CAPTURING || it.isHeld(now))
            }
            .sumOf { it.amountCents }
        if (payment.amountCents > payment.totalCents - spent) {
            throw MandateRefused("The mandate has $${(payment.totalCents - spent) / 100.0} left")
        }
        PaymentAccount.get(payeeAccount)
        if (unheldCents(payment.payerAccount, now) < payment.amountCents) {
            throw MandateRefused("Not enough money in the account")
        }
        val data = ByteString(
            AgentReservation(
                mandateKey = payment.mandateKey,
                payerAccount = payment.payerAccount,
                payerName = payment.payerName,
                payeeAccount = payeeAccount,
                payeeName = payeeName,
                amountCents = payment.amountCents,
                currency = payment.currency,
                state = HELD,
                expiresAt = now + HOLD_TIME
            ).toCbor()
        )
        val table = BackendEnvironment.getTable(tableSpec)
        if (existing == null) table.insert(key = id, data = data) else table.update(key = id, data = data)
        id
    }

    /** Moves the reserved money and returns the transaction id shown on both statements. */
    suspend fun capture(id: String, now: Instant): String = ledgerLock.withLock {
        val reservation = find(id) ?: throw MandateRefused("No such reservation")
        if (reservation.state == CAPTURED) return@withLock id
        val recorded = PaymentAccount.getTransactions(reservation.payerAccount).any { it.first == id }
        if (!recorded) {
            if (reservation.state == CAPTURING) {
                throw MandateRefused("An earlier attempt did not finish; check the account statement")
            }
            if (!reservation.isHeld(now)) {
                throw MandateRefused("The reservation was released or has expired")
            }
            setState(id, reservation, CAPTURING)
            PaymentAccount.applyPayment(
                id,
                PaymentData(
                    payeeAccount = reservation.payeeAccount,
                    payeeName = reservation.payeeName,
                    nonce = ByteString(),
                    amount = reservation.amountCents / 100.0,
                    currency = reservation.currency,
                    description = "Agent purchase",
                    time = now,
                    payerAccount = reservation.payerAccount,
                    payerName = reservation.payerName,
                    presentmentRecord = null
                )
            )
        }
        setState(id, reservation, CAPTURED)
        id
    }

    private suspend fun setState(id: String, reservation: AgentReservation, state: String) {
        BackendEnvironment.getTable(tableSpec).update(
            key = id,
            data = ByteString(reservation.copy(state = state).toCbor())
        )
    }

    suspend fun release(id: String): Unit = ledgerLock.withLock {
        val reservation = find(id) ?: return@withLock
        if (reservation.state == CAPTURED) throw MandateRefused("The payment was already made")
        if (reservation.state == CAPTURING) throw MandateRefused("The payment may already be made")
        setState(id, reservation, RELEASED)
    }

    /**
     * Refuses a debit that would eat into reserved money. An account with nothing reserved is not
     * checked, so wallet-present payments behave as before. Call with [ledgerLock] held.
     */
    suspend fun requireUnheld(account: String, amountCents: Long, now: Instant) {
        if (all().none { it.second.payerAccount == account && it.second.isHeld(now) }) return
        if (unheldCents(account, now) < amountCents) {
            throw MandateRefused("Part of this balance is reserved for another purchase")
        }
    }
}
