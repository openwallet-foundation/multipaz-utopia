package org.multipaz.server.payment

import org.multipaz.rpc.annotation.RpcInterface
import org.multipaz.rpc.annotation.RpcMethod
import org.multipaz.verification.PresentmentRecord

/**
 * RPC interface for payment transaction processing.
 *
 * A payment flow consists of two steps:
 * 1. [createTransaction] — the verifier creates a pending transaction and receives a nonce
 *    to be included in the credential presentation.
 * 2. [commitTransaction] — after the holder presents a credential, the verifier submits
 *    the [PresentmentRecord] to finalize the transaction.
 */
@RpcInterface
interface PaymentProcessor {
    /**
     * Creates a new pending payment transaction.
     *
     * @param request details of the payment (payee, amount, currency).
     * @return transaction data including the transaction ID and a nonce that the payment
     *  server uses to request credential presentation.
     */
    @RpcMethod(endpoint = "create")
    suspend fun createTransaction(request: PaymentTransactionRequest): PaymentTransactionData

    /**
     * Commits a previously created transaction by providing a verified credential presentation.
     *
     * @param presentmentRecord self-contained result of the credential presentation.
     * @return transaction confirmation id
     */
    @RpcMethod(endpoint = "commit")
    suspend fun commitTransaction(presentmentRecord: PresentmentRecord): String

    /**
     * Verifies an agent's purchase under a signed mandate and reserves its amount.
     *
     * @return the reservation id; the same purchase always gets the same one.
     */
    @RpcMethod(endpoint = "reserve")
    suspend fun reserveMandatePayment(request: MandatePaymentRequest): String

    /**
     * Moves the money of a reservation.
     *
     * @return transaction confirmation id
     */
    @RpcMethod(endpoint = "capture")
    suspend fun captureReservation(reservationId: String): String

    /** Frees a reservation that will not be captured. Returns the reservation id. */
    @RpcMethod(endpoint = "release")
    suspend fun releaseReservation(reservationId: String): String
}