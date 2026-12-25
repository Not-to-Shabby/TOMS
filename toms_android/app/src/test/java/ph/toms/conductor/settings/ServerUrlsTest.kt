package ph.toms.conductor.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlsTest {
    @Test fun `case, a trailing slash or dot and the default port are the same server`() {
        for (other in listOf("HTTPS://Toms.Example", "https://toms.example/", "https://toms.example:443", "https://toms.example.")) {
            assertTrue(other, sameServer("https://toms.example", other))
        }
        assertTrue(sameServer("http://toms.example", "http://toms.example:80"))
    }

    @Test fun `another host, port or scheme is another server`() {
        for (other in listOf("https://other.example", "https://toms.example:8443", "http://toms.example", "https://toms.example:80", "", "nonsense")) {
            assertFalse(other, sameServer("https://toms.example", other))
        }
    }
}
