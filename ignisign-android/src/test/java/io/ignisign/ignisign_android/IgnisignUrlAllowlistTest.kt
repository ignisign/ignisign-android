package io.ignisign.ignisign_android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM test of the raw-authority allowlist. The check does not call
 * android.net.Uri, so Robolectric is not required. On API 21–26,
 * `https://@sign.ignisign.io:1@evil.example/` got through
 * Uri.getHost()/getUserInfo() while the WebView loaded a different host.
 */
class IgnisignUrlAllowlistTest {
    @Test
    fun allowsHttpsIgnisignHosts() {
        assertTrue(isIgnisignHttpsUrl("https://ignisign.io"))
        assertTrue(isIgnisignHttpsUrl("https://ignisign.io/"))
        assertTrue(isIgnisignHttpsUrl("https://sign.ignisign.io/path"))
        assertTrue(isIgnisignHttpsUrl("https://a.b.ignisign.io/path?q=1#frag"))
        assertTrue(isIgnisignHttpsUrl("https://sign.ignisign.io:443/path"))
        assertTrue(isIgnisignHttpsUrl("HTTPS://Sign.IgniSign.IO/"))
        assertTrue(
            isIgnisignHttpsUrl(
                "https://sign.ignisign.io/signature-requests/request/signers/signer/sign?token=t&signerSecret=s&showTitle=true"
            )
        )
        assertTrue(isIgnisignHttpsUrl("https://sign.ignisign.io/path?next=https://evil.example"))
        assertTrue(isIgnisignHttpsUrl("https://sign.ignisign.io#@evil.example"))
        assertTrue(isIgnisignHttpsUrl("https://sign.ignisign.io/a b"))
    }

    @Test
    fun rejectsForeignHostsAndNonHttps() {
        assertFalse(isIgnisignHttpsUrl(""))
        assertFalse(isIgnisignHttpsUrl("https://evil.example"))
        assertFalse(isIgnisignHttpsUrl("https://ignisign.io.evil.example"))
        assertFalse(isIgnisignHttpsUrl("https://notignisign.io"))
        assertFalse(isIgnisignHttpsUrl("https://evilignisign.io"))
        assertFalse(isIgnisignHttpsUrl("http://sign.ignisign.io"))
        assertFalse(isIgnisignHttpsUrl("javascript:alert(1)"))
        assertFalse(isIgnisignHttpsUrl("https:///sign.ignisign.io"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io."))
        assertFalse(isIgnisignHttpsUrl(" https://sign.ignisign.io"))
        assertFalse(isIgnisignHttpsUrl("httpſ://sign.ignisign.io/"))
    }

    @Test
    fun rejectsUserinfoThatOldUriParsingMisses() {
        // https://@sign.ignisign.io:1@evil.example/ got through on API 21–26.
        assertFalse(isIgnisignHttpsUrl("https://@sign.ignisign.io:1@evil.example/"))
        assertFalse(isIgnisignHttpsUrl("https://ignisign.io:443@evil.example/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io:443@evil.example/path"))
        assertFalse(isIgnisignHttpsUrl("https://user:pass@sign.ignisign.io/"))
        assertFalse(isIgnisignHttpsUrl("https://@sign.ignisign.io/"))
        assertFalse(isIgnisignHttpsUrl("https://evil.example:443@sign.ignisign.io/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io\\@evil.example"))
        assertFalse(isIgnisignHttpsUrl("https://evil.example\\@sign.ignisign.io/"))
    }

    @Test
    fun rejectsAmbiguousAuthority() {
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io%40evil.example"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io%00.evil.example"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io:abc/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io:/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io:0/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io:65536/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io:0443/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io:443:80/"))
        assertFalse(isIgnisignHttpsUrl("https://sign.ignisign.io\n.evil.example"))
        assertTrue(isIgnisignHttpsUrl("https://sign.ignisign.io:65535/"))
    }
}
