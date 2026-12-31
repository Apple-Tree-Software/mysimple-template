package app.simpletemplate.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ServerAddressTest {
    private class MemoryStore(var saved: SavedServerAddress? = null) : ServerAddressStore {
        override fun load() = saved
        override fun save(address: SavedServerAddress) { saved = address }
    }

    @Test
    fun anAddressIsTypedAsTheAuditorWouldTypeIt() {
        assertEquals("http://192.168.1.10:8081", normaliseServerAddress(" 192.168.1.10:8081/ "))
        assertEquals("https://api.example.eu", normaliseServerAddress("https://api.example.eu"))
        assertEquals("http://dev.local/api", normaliseServerAddress("http://dev.local/api/"))
        assertNull(normaliseServerAddress(""))
        assertNull(normaliseServerAddress("ftp://host"))
        assertNull(normaliseServerAddress("http://"))
        assertNull(normaliseServerAddress("192.168.1.10 8081"))
    }

    @Test
    fun aChangedAddressIsKept() {
        val store = MemoryStore()
        val server = ServerAddress(store, "https://api.default", editable = true)
        server.change("192.168.1.10:8081")
        assertEquals(SavedServerAddress("http://192.168.1.10:8081"), store.saved)

        val again = ServerAddress(store, "https://api.default", editable = true)
        assertEquals("http://192.168.1.10:8081", again.baseUrl.value)
    }

    @Test
    fun aReleaseBuildKeepsItsOwnAddress() {
        // An address saved by a version before 0.3.0 (with its Zitadel issuer) is read as before.
        val store = MemoryStore(SavedServerAddress("http://192.168.1.10:8081", "http://192.168.1.10:8082"))
        val server = ServerAddress(store, "https://api.default", editable = false)
        assertEquals("https://api.default", server.baseUrl.value)
        assertFailsWith<IllegalStateException> { server.change("192.168.1.11:8081") }
    }
}
