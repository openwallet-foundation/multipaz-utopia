package org.multipaz.marketplace.server

import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class AgentPaymentTokenTest {
    @Test
    fun onlyTheExactBearerTokenPasses() {
        assertTrue(hasBearerToken("Bearer s3cret", "s3cret"))
        for (header in listOf(null, "", "s3cret", "Bearer ", "Bearer s3cre", "Bearer s3cret ", "bearer s3cret")) {
            assertFalse("$header", hasBearerToken(header, "s3cret"))
        }
    }
}
