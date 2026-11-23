package com.boz.reeliov1.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MutationIdsTest {
    private fun id(u: String = "u", c: String = "c", t: String = "REEL", e: String = "e", o: String = "CREATE") = MutationIds.derive(u, c, t, e, o)

    @Test fun deterministic() { assertEquals(id(), id()) }
    @Test fun everyComponentChangesTheId() {
        val base = id()
        listOf(id(u = "u2"), id(c = "c2"), id(t = "NOTE"), id(e = "e2"), id(o = "DELETE")).forEach { assertNotEquals(base, it) }
    }
    @Test fun separatorAmbiguityDoesNotCollide() { assertNotEquals(id(u = "a|b", c = "c"), id(u = "a", c = "b|c")) }
    @Test fun isLowercaseSha256Hex() { assertTrue(Regex("[0-9a-f]{64}").matches(id())) }
}
