package eu.dracievajko.lenswright

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcProxyTest {
    @Test
    fun onlyHttpEndpointsAreForwarded() {
        assertEquals("http://127.0.0.1:8101", PcProxy.target("http://127.0.0.1:8101/"))
        assertEquals("https://pc.tailnet:8101", PcProxy.target(" https://pc.tailnet:8101 "))
        assertNull(PcProxy.target(""))
        assertNull(PcProxy.target("127.0.0.1:8101"))
    }
}
