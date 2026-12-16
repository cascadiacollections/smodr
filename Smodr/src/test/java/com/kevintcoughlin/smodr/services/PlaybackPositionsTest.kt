package com.kevintcoughlin.smodr.services

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A [KeyValueStore] over a map that outlives the [PlaybackPositions] using it, like a preferences file. */
private class MapStore(val map: MutableMap<String, String> = LinkedHashMap()) : KeyValueStore {
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) {
        map[key] = value
    }
    override fun remove(keys: Collection<String>) {
        keys.forEach { map.remove(it) }
    }
    override fun keys(): Set<String> = map.keys.toSet()
}

class PlaybackPositionsTest {

    private var clock = 1_000L
    private fun positions(store: KeyValueStore, max: Int = PlaybackPositions.MAX_ENTRIES) =
        PlaybackPositions(store, now = { clock++ }, maxEntries = max)

    @Test
    fun `a saved position survives a restart`() {
        val disk = MapStore()
        positions(disk).save("ep-1", 754_000, 3_600_000)
        // A new process: a new instance over the same file.
        assertEquals(754_000, positions(disk).resumePosition("ep-1"))
        assertEquals(0, positions(disk).resumePosition("ep-2"))
    }

    @Test
    fun `the first second and the last seconds are not kept`() {
        val positions = positions(MapStore())
        positions.save("start", 999, 3_600_000)
        assertEquals(0, positions.resumePosition("start"))
        positions.save("end", 3_596_000, 3_600_000)
        assertEquals(0, positions.resumePosition("end"))
        positions.save("unknown length", 3_596_000, -1)
        assertEquals(3_596_000, positions.resumePosition("unknown length"))
    }

    @Test
    fun `rewinding to the start or finishing forgets an earlier position`() {
        val positions = positions(MapStore())
        positions.save("ep", 600_000, 3_600_000)
        positions.save("ep", 0, 3_600_000)
        assertEquals(0, positions.resumePosition("ep"))
        positions.save("ep", 600_000, 3_600_000)
        positions.clear("ep")
        assertEquals(0, positions.resumePosition("ep"))
    }

    @Test
    fun `keys with any characters are kept apart`() {
        val positions = positions(MapStore())
        val keys = listOf("tag:soundcloud,2010:tracks/1", "a#06cf6bc9ef72", "a#06cf6bc9ef72-2", "é 😀", "a,b,c", "")
        keys.forEachIndexed { i, key -> positions.save(key, 10_000 * (i + 1), 0) }
        keys.dropLast(1).forEachIndexed { i, key -> assertEquals(key, 10_000 * (i + 1), positions.resumePosition(key)) }
        assertEquals(0, positions.resumePosition(""))
    }

    @Test
    fun `corrupt entries read as the beginning`() {
        val store = MapStore()
        listOf("", "x", "1,2", "-5,0,1", "5,x,1", "5,0,x", "1,2,3,4").forEachIndexed { i, value ->
            store.map["position:k$i"] = value
        }
        val positions = positions(store)
        repeat(7) { assertEquals(0, positions.resumePosition("k$it")) }
    }

    @Test
    fun `only the most recently saved episodes are remembered`() {
        val store = MapStore()
        val positions = positions(store, max = 3)
        listOf("a", "b", "c").forEach { positions.save(it, 60_000, 0) }
        positions.save("a", 61_000, 0) // a is now the most recent
        positions.save("d", 60_000, 0)
        assertEquals(0, positions.resumePosition("b"))
        assertEquals(61_000, positions.resumePosition("a"))
        assertEquals(60_000, positions.resumePosition("c"))
        assertEquals(60_000, positions.resumePosition("d"))
        assertEquals(3, store.map.size)
    }

    @Test
    fun `other preferences in the same file are left alone`() {
        val store = MapStore(mutableMapOf("unrelated" to "1"))
        val positions = positions(store, max = 1)
        positions.save("a", 60_000, 0)
        positions.save("b", 60_000, 0)
        assertEquals("1", store.map["unrelated"])
    }

    @Test
    fun `property - resume reads back the last save, or the beginning`() {
        val seed = 2026_1216L
        val random = Random(seed)
        val store = MapStore()
        val positions = positions(store, max = 1_000)
        val expected = HashMap<String, Int>()
        repeat(5_000) { iteration ->
            val key = "ep${random.nextInt(50)}"
            val duration = if (random.nextInt(4) == 0) -1 else random.nextInt(1, 10_000_000)
            val position = random.nextInt(0, if (duration > 0) duration + 1 else 10_000_000)
            if (random.nextInt(10) == 0) {
                positions.clear(key)
                expected.remove(key)
            } else {
                positions.save(key, position, duration)
                val kept = position >= PlaybackPositions.MIN_POSITION_MS &&
                    (duration <= 0 || position < duration - PlaybackPositions.FINISHED_MARGIN_MS)
                if (kept) expected[key] = position else expected.remove(key)
            }
            val probe = "ep${random.nextInt(50)}"
            assertEquals("seed $seed iteration $iteration", expected[probe] ?: 0, positions.resumePosition(probe))
        }
        assertTrue(store.map.size <= 50)
    }
}
