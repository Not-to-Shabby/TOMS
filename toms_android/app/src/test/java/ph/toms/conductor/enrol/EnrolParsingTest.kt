package ph.toms.conductor.enrol

import java.net.URLEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrolParsingTest {

    private val release = ServerPolicy(allowHttp = false)
    private val debug = ServerPolicy(allowHttp = true)
    private val code = "K7M29XQFR4TH" // an obviously fake code

    /** Built the way the dashboard builds it: `encodeURIComponent(server)` (URLEncoder differs only in the space, which a URL never has). */
    private fun payload(server: String, c: String = "K7M2-9XQF-R4TH") =
        "toms-enrol://v1?server=${URLEncoder.encode(server, "UTF-8")}&code=$c"

    // ---- the code, as typed

    @Test fun `a code is read in any case, with dashes, spaces, tabs or newlines, or none`() {
        for (typed in listOf("K7M2-9XQF-R4TH", "k7m2-9xqf-r4th", "K7M29XQFR4TH", " k7m2 9xqf r4th ", "K7M2\t9XQF\nR4TH\r\n", "k7m29xqfr4th")) {
            assertEquals(typed, code, PairingCode.parse(typed))
        }
    }

    @Test fun `eleven and thirteen symbols are not a code`() {
        assertNull(PairingCode.parse("K7M29XQFR4T"))
        assertNull(PairingCode.parse("K7M29XQFR4THX"))
        assertNull(PairingCode.parse(""))
    }

    @Test fun `the look-alike symbols 0 O 1 I L U are refused in every position`() {
        for (bad in "01OILU") {
            for (pos in 0 until 12) {
                val chars = code.toCharArray()
                chars[pos] = bad
                assertNull("$bad at $pos", PairingCode.parse(String(chars)))
            }
        }
    }

    @Test fun `all thirty symbols of the alphabet are accepted and nothing else is`() {
        assertEquals(30, PairingCode.ALPHABET.length)
        for (ch in ('0'..'9') + ('A'..'Z')) {
            val accepted = PairingCode.parse(ch.toString().repeat(12)) != null
            assertEquals("$ch", ch in PairingCode.ALPHABET, accepted)
        }
    }

    @Test fun `other separators and non-ASCII are not a code`() {
        assertNull(PairingCode.parse("K7M2.9XQF.R4TH"))
        assertNull(PairingCode.parse("K7M2_9XQF_R4TH"))
        assertNull(PairingCode.parse("K7M2-9XQF-R4T\u0397")) // Greek capital Eta
    }

    @Test fun `a code is sent in the form the server shows`() {
        assertEquals("K7M2-9XQF-R4TH", PairingCode.format(code))
    }

    // ---- the QR

    @Test fun `the exact payload the dashboard produces parses`() {
        val ok = EnrolQr.parse(payload("https://toms.perchbuilds.me"), release) as QrParse.Ok
        assertEquals("toms.perchbuilds.me", ok.server.host)
        assertEquals("https://toms.perchbuilds.me", ok.server.url)
        assertEquals(code, ok.code)
    }

    @Test fun `a port is kept and shown`() {
        val ok = EnrolQr.parse(payload("https://toms.example:8443"), release) as QrParse.Ok
        assertEquals("toms.example:8443", ok.server.hostForDisplay)
        assertEquals("https://toms.example:8443", ok.server.url)
    }

    @Test fun `the host is lower-cased and a trailing slash or dot is dropped`() {
        val a = EnrolQr.parse(payload("https://TOMS.PerchBuilds.ME/"), release) as QrParse.Ok
        assertEquals("https://toms.perchbuilds.me", a.server.url)
        val b = EnrolQr.parse(payload("https://toms.perchbuilds.me."), release) as QrParse.Ok
        assertEquals("toms.perchbuilds.me", b.server.host)
    }

    @Test fun `http is accepted in a debug build and refused in a release build`() {
        val text = payload("http://10.0.2.2:3000")
        assertTrue(EnrolQr.parse(text, debug) is QrParse.Ok)
        assertEquals(QrParse.Invalid, EnrolQr.parse(text, release))
    }

    @Test fun `a release build refuses every scheme but https`() {
        for (bad in listOf("http://toms.example", "javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/x", "ftp://toms.example", "HTTP://toms.example", "//toms.example", "toms.example")) {
            assertEquals(bad, QrParse.Invalid, EnrolQr.parse(payload(bad), release))
        }
    }

    @Test fun `a debug build still refuses schemes other than http and https`() {
        for (bad in listOf("javascript:alert(1)", "intent://x#Intent;end", "file:///sdcard/x", "ftp://toms.example")) {
            assertEquals(bad, QrParse.Invalid, EnrolQr.parse(payload(bad), debug))
        }
    }

    @Test fun `user-info, a query, a fragment or a path in the server are refused`() {
        for (bad in listOf("https://user:pw@toms.example", "https://user@toms.example", "https://toms.example?x=1", "https://toms.example#frag", "https://toms.example/api", "https://toms.example//")) {
            assertEquals(bad, QrParse.Invalid, EnrolQr.parse(payload(bad), release))
        }
    }

    @Test fun `an empty, hostless or malformed server is refused`() {
        for (bad in listOf("", "https://", "https:///x", "https://:443", "https://toms .example", "https://toms.example:0", "https://toms.example:99999", "https://[::1]")) {
            assertEquals("<$bad>", QrParse.Invalid, EnrolQr.parse(payload(bad), release))
        }
    }

    @Test fun `a host with characters outside letters, digits, dots and dashes is refused`() {
        for (bad in listOf("https://t\u043Cms.example", "https://toms_x.example", "https://toms.example\u202E", "https://toms.exa mple")) {
            assertEquals(bad, QrParse.Invalid, EnrolQr.parse(payload(bad), release))
        }
    }

    @Test fun `the wrong scheme, host, path, fragment or no query are refused`() {
        val s = URLEncoder.encode("https://toms.example", "UTF-8")
        for (bad in listOf(
            "toms-enroll://v1?server=$s&code=K7M2-9XQF-R4TH",
            "toms-enrol://v2?server=$s&code=K7M2-9XQF-R4TH",
            "toms-enrol://v1/x?server=$s&code=K7M2-9XQF-R4TH",
            "toms-enrol://v1?server=$s&code=K7M2-9XQF-R4TH#f",
            "toms-enrol://v1",
            "https://toms.example/?code=K7M2-9XQF-R4TH",
            "",
            "garbage",
        )) assertEquals(bad, QrParse.Invalid, EnrolQr.parse(bad, release))
    }

    @Test fun `extra, duplicate or missing parameters are refused`() {
        val s = URLEncoder.encode("https://toms.example", "UTF-8")
        for (bad in listOf(
            "toms-enrol://v1?server=$s&code=K7M2-9XQF-R4TH&vehicle_id=bus1",
            "toms-enrol://v1?server=$s&server=$s&code=K7M2-9XQF-R4TH",
            "toms-enrol://v1?server=$s&code=K7M2-9XQF-R4TH&code=K7M2-9XQF-R4TH",
            "toms-enrol://v1?server=$s",
            "toms-enrol://v1?code=K7M2-9XQF-R4TH",
            "toms-enrol://v1?server=$s&code",
        )) assertEquals(bad, QrParse.Invalid, EnrolQr.parse(bad, release))
    }

    @Test fun `a bad code in the QR is refused`() {
        for (bad in listOf("K7M2-9XQF-R4T", "K7M2-9XQF-R4T0", "K7M2-9XQF-R4TI", "")) {
            assertEquals(bad, QrParse.Invalid, EnrolQr.parse(payload("https://toms.example", bad), release))
        }
    }

    @Test fun `whitespace or control characters anywhere in the payload are refused`() {
        assertEquals(QrParse.Invalid, EnrolQr.parse(payload("https://toms.example") + "\n", release))
        assertEquals(QrParse.Invalid, EnrolQr.parse(" " + payload("https://toms.example"), release))
    }

    @Test fun `look-alike hosts keep their full host`() {
        for (host in listOf("toms.perchbuilds.me.evil.example", "toms-perchbuilds.me", "toms.perchbuilds.me.evil.example:8443")) {
            val ok = EnrolQr.parse(payload("https://$host"), release) as QrParse.Ok
            assertEquals(host, ok.server.hostForDisplay)
        }
    }

    @Test fun `two spellings of one host are the same server and two different hosts never are`() {
        val a = EnrolQr.parseServer("https://Toms.Example./", release)!!
        val b = EnrolQr.parseServer("https://toms.example", release)!!
        assertTrue(a.sameServerAs(b))
        assertTrue(!EnrolQr.parseServer("https://toms.example", release)!!.sameServerAs(EnrolQr.parseServer("https://toms.example.evil", release)!!))
        assertTrue(!EnrolQr.parseServer("https://toms.example", release)!!.sameServerAs(EnrolQr.parseServer("https://toms.example:8443", release)!!))
    }

    // ---- the typed server

    @Test fun `a typed bare host means https, and release refuses a typed http address`() {
        assertEquals("https://toms.example", EnrolQr.parseTypedServer("toms.example", release)!!.url)
        assertEquals("https://toms.example", EnrolQr.parseTypedServer("  https://toms.example/ ", release)!!.url)
        assertNull(EnrolQr.parseTypedServer("http://toms.example", release))
        assertNotNull(EnrolQr.parseTypedServer("http://toms.example", debug))
        assertNull(EnrolQr.parseTypedServer("", release))
        assertNull(EnrolQr.parseTypedServer("https://user:pw@toms.example", release))
    }
}
