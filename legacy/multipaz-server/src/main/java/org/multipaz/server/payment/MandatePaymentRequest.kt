package org.multipaz.server.payment

import org.multipaz.cbor.annotation.CborSerializable

/**
 * An agent's purchase under a mandate the payer signed, sent to
 * [PaymentProcessor.reserveMandatePayment].
 *
 * @property checkout the agent-signed checkout mandate chain.
 * @property payment the agent-signed payment mandate chain.
 * @property nonce the store's one-time value both chains are bound to.
 * @property audience who both chains are addressed to.
 * @property merchantId the store's id in its checkouts; the mandate must allow it.
 * @property payeeAccount the store's account.
 */
@CborSerializable
data class MandatePaymentRequest(
    val checkout: String,
    val payment: String,
    val nonce: String,
    val audience: String,
    val merchantId: String,
    val payeeAccount: String
) {
    companion object
}
