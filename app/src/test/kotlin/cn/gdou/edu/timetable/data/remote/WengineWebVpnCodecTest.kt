package cn.gdou.edu.timetable.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WengineWebVpnCodecTest {

    @Test
    fun encodeHost_matchesLiveObservedAuthserverCiphertext() {
        // Observed live from GET https://webvpn.gdou.edu.cn/login?cas_login=true Location header
        val observed = "77726476706e69737468656265737421f1e2559434357a467b1ac7ab9c5a367b4be103167901"
        assertEquals(observed, WengineWebVpnCodec.encodeHost("authserver.gdou.edu.cn"))
        assertEquals("authserver.gdou.edu.cn", WengineWebVpnCodec.decodeHost(observed))
    }

    @Test
    fun encodeAndDecodeHost_roundTripsJwHostAndCustomIv() {
        val encodedJw = WengineWebVpnCodec.encodeHost("jw.gdou.edu.cn")
        assertEquals("77726476706e69737468656265737421fae00f9b233f7d1e7b0c9ce29b5b", encodedJw)
        assertEquals("jw.gdou.edu.cn", WengineWebVpnCodec.decodeHost(encodedJw))

        // Arbitrary 16-byte IV must also decode back to the original host
        val customEncoded = WengineWebVpnCodec.encodeHost("jw.gdou.edu.cn", ivText = "0123456789abcdef")
        assertEquals("jw.gdou.edu.cn", WengineWebVpnCodec.decodeHost(customEncoded))
    }

    @Test
    fun extractProxiedTarget_parsesHttpsHttpAndPortUrls() {
        val jwMenuUrl = "${WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE}/xtgl/index_initMenu.html?jsdm=xs"
        val parsed = WengineWebVpnCodec.extractProxiedTarget(jwMenuUrl)
        assertNotNull(parsed)
        assertEquals("https", parsed!!.scheme)
        assertEquals("jw.gdou.edu.cn", parsed.host)
        assertNull(parsed.port)
        assertEquals(WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE, parsed.baseUrl)
        assertEquals("/xtgl/index_initMenu.html?jsdm=xs", parsed.innerPathAndQuery)
        assertTrue(WengineWebVpnCodec.isProxiedJwUrl(jwMenuUrl))
        assertTrue(WengineWebVpnCodec.isAnyJwUrl(jwMenuUrl))
        assertEquals(WengineWebVpnCodec.PROXIED_JW_HTTPS_BASE, WengineWebVpnCodec.extractJwBaseUrl(jwMenuUrl))

        val jwHttpUrl = "${WengineWebVpnCodec.PROXIED_JW_HTTP_BASE}/sso/jziotlogin"
        assertTrue(WengineWebVpnCodec.isProxiedJwUrl(jwHttpUrl))
        assertEquals(WengineWebVpnCodec.PROXIED_JW_HTTP_BASE, WengineWebVpnCodec.extractJwBaseUrl(jwHttpUrl))

        val portUrl = WengineWebVpnCodec.toWebVpnUrl("http", "jw.gdou.edu.cn", "/index", port = 8080)
        val parsedPort = WengineWebVpnCodec.extractProxiedTarget(portUrl)
        assertNotNull(parsedPort)
        assertEquals(8080, parsedPort!!.port)
        assertEquals("jw.gdou.edu.cn", parsedPort.host)
    }

    @Test
    fun urlClassifiers_distinguishPortalLoginAuthAndJw() {
        assertTrue(WengineWebVpnCodec.isWebVpnLoginUrl("https://webvpn.gdou.edu.cn/login"))
        assertTrue(WengineWebVpnCodec.isWebVpnLoginUrl("https://webvpn.gdou.edu.cn/login?cas_login=true"))
        assertFalse(WengineWebVpnCodec.isWebVpnPortalUrl("https://webvpn.gdou.edu.cn/login?cas_login=true"))
        assertFalse(WengineWebVpnCodec.isWebVpnPortalUrl("https://webvpn.gdou.edu.cn/logout"))

        assertTrue(WengineWebVpnCodec.isWebVpnPortalUrl("https://webvpn.gdou.edu.cn/"))
        assertTrue(WengineWebVpnCodec.isWebVpnPortalUrl("https://webvpn.gdou.edu.cn"))
        assertTrue(WengineWebVpnCodec.isWebVpnPortalUrl("https://webvpn.gdou.edu.cn/portal/#!/service"))
        assertFalse(WengineWebVpnCodec.isWebVpnPortalUrl(WengineWebVpnCodec.PROXIED_JW_HOME_URL))
        assertFalse(WengineWebVpnCodec.isWebVpnPortalUrl(WengineWebVpnCodec.PROXIED_CAS_LOGIN_URL))

        assertTrue(WengineWebVpnCodec.isProxiedAuthServerUrl(WengineWebVpnCodec.PROXIED_CAS_LOGIN_URL))
        assertTrue(WengineWebVpnCodec.isAnyAuthServerUrl(WengineWebVpnCodec.PROXIED_CAS_LOGIN_URL))
        assertFalse(WengineWebVpnCodec.isProxiedJwUrl(WengineWebVpnCodec.PROXIED_CAS_LOGIN_URL))
    }
}
