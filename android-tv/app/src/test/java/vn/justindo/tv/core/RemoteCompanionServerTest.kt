package vn.justindo.tv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

class RemoteCompanionServerTest {

    @Test
    fun testLanGuardFiltersPublicAddresses() {
        assertTrue(RemoteCompanionServer.isPrivateLanAddress(InetAddress.getByName("127.0.0.1")))
        assertTrue(RemoteCompanionServer.isPrivateLanAddress(InetAddress.getByName("192.168.1.22")))
        assertTrue(RemoteCompanionServer.isPrivateLanAddress(InetAddress.getByName("10.0.0.9")))
        assertTrue(RemoteCompanionServer.isPrivateLanAddress(InetAddress.getByName("172.16.10.2")))
        assertFalse(RemoteCompanionServer.isPrivateLanAddress(InetAddress.getByName("8.8.8.8")))
        assertFalse(RemoteCompanionServer.isPrivateLanAddress(InetAddress.getByName("1.1.1.1")))
        assertFalse(RemoteCompanionServer.isPrivateLanAddress(InetAddress.getByName("172.32.0.1")))
    }

    @Test
    fun testStatusEndpointOnEphemeralPort() {
        val port = RemoteCompanionServer.start(null, 0)
        try {
            val conn = URL("http://127.0.0.1:$port/status").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 1000
            conn.readTimeout = 1000
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.bufferedReader().readText()
            assertTrue(body.contains("\"active\":false"))
        } finally {
            RemoteCompanionServer.stop()
        }
    }
}
