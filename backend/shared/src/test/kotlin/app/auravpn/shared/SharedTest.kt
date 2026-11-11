package app.auravpn.shared

import kotlin.test.*

class SharedTest {
    private val validKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })

    @Test fun keyValidation() {
        assertTrue(WireGuardKey.isValid(validKey))
        assertFalse(WireGuardKey.isValid(""))
        assertFalse(WireGuardKey.isValid("short"))
        assertFalse(WireGuardKey.isValid(validKey.dropLast(1)))
        assertFalse(WireGuardKey.isValid(java.util.Base64.getEncoder().encodeToString(ByteArray(32))))   // all zero
        assertFalse(WireGuardKey.isValid(java.util.Base64.getEncoder().encodeToString(ByteArray(31) { 1 })))   // 31 bytes
        assertFalse(WireGuardKey.isValid("$validKey\n"))
        val plus = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 0xfb.toByte() }); assertTrue(plus.contains('+') || plus.contains('/'))
        assertTrue(WireGuardKey.isValid(plus)); assertFalse(WireGuardKey.isValid(plus.replace('+', '-').replace('/', '_')))  // url-safe alphabet
        assertFalse(WireGuardKey.isValid("A".repeat(43) + "B"))   // no '=' padding: not a 32-byte canonical encoding
    }

    @Test fun ipv4SubnetBasics() {
        val s = Ipv4Subnet.parse("10.66.1.0/24")!!
        assertEquals(253, s.clientCapacity)
        assertEquals("10.66.1.1", s.serverAddress())
        assertEquals("10.66.1.2", s.clientAddress(0))
        assertEquals("10.66.1.254", s.clientAddress(252))
        assertEquals(0, s.indexOf("10.66.1.2")); assertEquals(252, s.indexOf("10.66.1.254"))
        assertNull(s.indexOf("10.66.1.1")); assertNull(s.indexOf("10.66.1.255")); assertNull(s.indexOf("10.66.2.5"))
        assertFailsWith<IllegalArgumentException> { s.clientAddress(253) }
    }

    @Test fun firstFreeFillsGaps() {
        val s = Ipv4Subnet.parse("10.0.0.0/29")!!  // 8 addresses -> 5 clients
        assertEquals(5, s.clientCapacity)
        assertEquals(0, s.firstFree(emptySet())); assertEquals(2, s.firstFree(setOf(0, 1, 3)))
        assertNull(s.firstFree(setOf(0, 1, 2, 3, 4)))
    }

    @Test fun ipv4SubnetRejectsBadInput() {
        for (bad in listOf("10.0.0.0", "10.0.0.1/24", "10.0.0.0/30", "10.0.0.0/7", "999.0.0.0/24", "10.0.0/24", "10.0.0.0/x", "010.0.0.0/24", "::1/64")) assertNull(Ipv4Subnet.parse(bad), bad)
    }

    @Test fun ipv6Subnet() {
        val s = Ipv6Subnet.parse("fd00:abcd:0:1::/64")!!
        assertEquals("fd00:abcd:0:1:0:0:0:2", s.clientAddress(0))
        assertNotEquals(s.clientAddress(0), s.clientAddress(1))
        assertNull(Ipv6Subnet.parse("fd00::/48")); assertNull(Ipv6Subnet.parse("10.0.0.0/64")); assertNull(Ipv6Subnet.parse("fd00:0:0:1:5::/64"))
    }

    @Test fun agentSignatureRoundTripAndTamper() {
        val secret = ByteArray(32) { 9 }; val body = """{"a":1}""".toByteArray()
        val sig = AgentAuth.sign(secret, "post", "/v1/peers", 1000, body)
        assertTrue(AgentAuth.verify(secret, "POST", "/v1/peers", "1000", sig, body, 1010))
        assertFalse(AgentAuth.verify(secret, "POST", "/v1/peers", "1000", sig, "x".toByteArray(), 1010))   // body
        assertFalse(AgentAuth.verify(secret, "POST", "/v1/other", "1000", sig, body, 1010))                  // path
        assertFalse(AgentAuth.verify(secret, "DELETE", "/v1/peers", "1000", sig, body, 1010))               // method
        assertFalse(AgentAuth.verify(ByteArray(32) { 1 }, "POST", "/v1/peers", "1000", sig, body, 1010))   // wrong secret
        assertFalse(AgentAuth.verify(secret, "POST", "/v1/peers", "1000", sig, body, 1000 + 61))            // replay window
        assertFalse(AgentAuth.verify(secret, "POST", "/v1/peers", "1000", sig, body, 1000 - 61))
        assertFalse(AgentAuth.verify(secret, "POST", "/v1/peers", null, sig, body, 1010))
        assertFalse(AgentAuth.verify(secret, "POST", "/v1/peers", "1000", null, body, 1010))
        assertFalse(AgentAuth.verify(secret, "POST", "/v1/peers", "abc", sig, body, 1010))
    }
}
