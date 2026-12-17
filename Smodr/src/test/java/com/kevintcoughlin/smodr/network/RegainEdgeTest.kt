package com.kevintcoughlin.smodr.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegainEdgeTest {

    @Test
    fun `offline to validated is a regain, capability updates on it are not`() {
        val edge = RegainEdge()
        assertFalse(edge.onNetwork("wifi", usable = false))
        assertTrue(edge.onNetwork("wifi", usable = true))
        assertFalse(edge.onNetwork("wifi", usable = true))
        assertFalse(edge.onNetwork("wifi", usable = true))
    }

    @Test
    fun `losing the network and getting it back is a second regain`() {
        val edge = RegainEdge()
        assertTrue(edge.onNetwork("wifi", usable = true))
        edge.onLost("wifi")
        assertTrue(edge.onNetwork("wifi", usable = true))
        // Validation lost (captive portal) and back.
        assertFalse(edge.onNetwork("wifi", usable = false))
        assertTrue(edge.onNetwork("wifi", usable = true))
    }

    @Test
    fun `a new default network counts, a lost old one doesn't undo it`() {
        val edge = RegainEdge()
        assertTrue(edge.onNetwork("wifi", usable = true))
        assertTrue(edge.onNetwork("cell", usable = true))
        edge.onLost("wifi")
        assertFalse(edge.onNetwork("cell", usable = true))
    }

    @Test
    fun `coming back to the screen online counts once`() {
        val edge = RegainEdge()
        assertTrue(edge.onNetwork("wifi", usable = true))
        edge.reset()
        assertTrue(edge.onNetwork("wifi", usable = true))
        assertFalse(edge.onNetwork("wifi", usable = true))
    }
}
