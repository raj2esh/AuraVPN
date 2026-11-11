package app.auravpn.cp

import kotlin.test.*

class SelectorTest {
    private val now = 10_000L
    private fun server(id: String, cap: Int = 10, status: ServerStatus = ServerStatus.ACTIVE, healthy: Boolean = true, seen: Long? = now - 5, subnet: String = "10.0.0.0/24") =
        ServerRow(id, id, "DE", "Germany", "Berlin", "h", 51820, "k", subnet, null, listOf("1.1.1.1"), 1280, cap, status, "https://a", false, null, null, healthy, seen, 0, 0)
    private fun c(s: ServerRow, active: Int = 0) = Candidate(s, active)
    private fun pick(cands: List<Candidate>, pref: String? = null) = ServerSelector.pick(cands, pref, now, 60)

    @Test fun onlyActiveHealthyFreshServersWithRoomAreAvailable() {
        assertTrue(ServerSelector.isAvailable(c(server("a")), now, 60))
        assertFalse(ServerSelector.isAvailable(c(server("a", status = ServerStatus.MAINTENANCE)), now, 60))
        assertFalse(ServerSelector.isAvailable(c(server("a", status = ServerStatus.DISABLED)), now, 60))
        assertFalse(ServerSelector.isAvailable(c(server("a", healthy = false)), now, 60))
        assertFalse(ServerSelector.isAvailable(c(server("a", seen = null)), now, 60))
        assertFalse(ServerSelector.isAvailable(c(server("a", seen = now - 61)), now, 60))
        assertTrue(ServerSelector.isAvailable(c(server("a", seen = now - 60)), now, 60))
        assertFalse(ServerSelector.isAvailable(c(server("a", cap = 3), 3), now, 60))
        assertTrue(ServerSelector.isAvailable(c(server("a", cap = 3), 2), now, 60))
        assertFalse(ServerSelector.isAvailable(c(server("a", cap = 0)), now, 60))
    }

    @Test fun subnetSizeCapsCapacity() {
        val s = server("a", cap = 1000, subnet = "10.0.0.0/29") // 5 client addresses
        assertEquals(5, ServerSelector.effectiveCapacity(s))
        assertFalse(ServerSelector.isAvailable(c(s, 5), now, 60))
    }

    @Test fun loadPercent() {
        assertEquals(0, ServerSelector.loadPercent(c(server("a", cap = 10), 0)))
        assertEquals(50, ServerSelector.loadPercent(c(server("a", cap = 10), 5)))
        assertEquals(100, ServerSelector.loadPercent(c(server("a", cap = 10), 50)))
        assertEquals(100, ServerSelector.loadPercent(c(server("a", cap = 0), 0)))
    }

    @Test fun leastLoadedWinsThenMoreFreeSlotsThenId() {
        assertEquals("b", pick(listOf(c(server("a"), 5), c(server("b"), 2)))!!.server.id)
        assertEquals("big", pick(listOf(c(server("small", cap = 10), 5), c(server("big", cap = 100), 50)))!!.server.id) // equal 50%, more free slots
        assertEquals("a", pick(listOf(c(server("b")), c(server("a"))))!!.server.id)
    }

    @Test fun skipsUnavailableAndReturnsNullWhenNoneLeft() {
        assertEquals("ok", pick(listOf(c(server("down", healthy = false)), c(server("full", cap = 1), 1), c(server("ok"), 9)))!!.server.id)
        assertNull(pick(listOf(c(server("down", healthy = false)), c(server("full", cap = 1), 1))))
        assertNull(pick(emptyList()))
    }

    @Test fun explicitChoiceIsHonouredOrRefusedNeverSwapped() {
        val list = listOf(c(server("a"), 8), c(server("b"), 0), c(server("m", status = ServerStatus.MAINTENANCE)))
        assertEquals("a", pick(list, "a")!!.server.id)
        assertNull(pick(list, "m")); assertNull(pick(list, "nope"))
    }

    @Test fun rateLimiter() {
        var t = 0L; val rl = RateLimiter(3, 60) { t }
        assertEquals(0, rl.tryAcquire("x")); assertEquals(0, rl.tryAcquire("x")); assertEquals(0, rl.tryAcquire("x"))
        assertTrue(rl.tryAcquire("x") > 0)
        assertEquals(0, rl.tryAcquire("y")) // independent keys
        t += 20; assertEquals(0, rl.tryAcquire("x")); assertTrue(rl.tryAcquire("x") > 0)
    }
}
