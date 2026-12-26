package com.clearcast.lancast

import com.clearcast.lancast.dlna.DlnaEvents
import com.clearcast.lancast.dlna.DlnaMedia
import com.clearcast.lancast.dlna.DlnaPlaybackState
import com.clearcast.lancast.dlna.DlnaXmlTemplates
import com.clearcast.lancast.dlna.PlaybackRate
import com.clearcast.lancast.dlna.SoapXmlUtil
import com.clearcast.lancast.dlna.TransportSession
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.net.InetAddress
import java.net.ServerSocket
import javax.xml.parsers.DocumentBuilderFactory

class DlnaPlaybackTest {
    private fun parse(xml: String) = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(xml.byteInputStream())

    @Test
    fun handoffAcceptsNewUriAndIgnoresOnlyRecentTeardownFromPriorSender() {
        var time = 0L
        val session = TransportSession { time }
        val a = InetAddress.getByName("192.0.2.1")
        val b = InetAddress.getByName("192.0.2.2")
        session.handoff(a)
        assertFalse(session.isLateCommand(a, "Stop"))
        session.handoff(b)
        assertTrue(session.isLateCommand(a, "Stop"))
        assertTrue(session.isLateCommand(a, "Seek"))
        assertFalse(session.isLateCommand(b, "Pause"))
        assertFalse(session.isLateCommand(a, "SetAVTransportURI"))
        assertFalse(session.isLateCommand(a, "GetTransportInfo"))
        time += 5_100_000_000L
        assertFalse(session.isLateCommand(a, "Stop"))
        session.handoff(a)
        assertTrue(session.isLateCommand(b, "Stop"))
        assertFalse(session.isLateCommand(a, "Stop"))
    }

    @Test
    fun remoteStepsSaturateAndSpeedButtonWraps() {
        val rates = generateSequence(PlaybackRate.NORMAL) { it.step(1) }.take(6).toList()
        assertEquals(listOf(1f, 1.5f, 2f, 3f, 4f, 4f), rates.map { it.factor })
        assertEquals(PlaybackRate.NORMAL, rates.last().next())
        assertEquals(PlaybackRate.NORMAL, rates.first().step(-1))
        assertEquals(PlaybackRate.TRIPLE, rates.last().step(-1))
        rates.forEach { assertEquals(it, PlaybackRate.parse(it.wire)) }
        assertEquals(PlaybackRate.ONE_HALF, PlaybackRate.parse("1.5"))
        listOf("1/0", "1/2", "-3", "fast", "NaN", "4/1/2").forEach {
            assertNull(PlaybackRate.parse(it))
        }
    }

    @Test
    fun commandCanComeFromSoapBodyAndUrlFromMetadata() {
        val body = """<s:Body><m:SetAVTransportURI><CurrentURI/></m:SetAVTransportURI></s:Body>"""
        val meta = """<res protocolInfo="http-get:*:application/x-mpegURL:*">https://example.org/get?a=1&amp;b=2</res>"""
        assertEquals("SetAVTransportURI", SoapXmlUtil.action(null, body))
        assertEquals("Play", SoapXmlUtil.action("\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", ""))
        val url = DlnaMedia.url(body, "CurrentURI", meta)!!
        assertEquals("https://example.org/get?a=1&b=2", url)
        assertTrue(DlnaMedia.isHls(url, meta))
        assertTrue(DlnaMedia.isHls("https://example.org/v.M3U8?x=3", ""))
        assertFalse(DlnaMedia.isHls("https://example.org/v.mp4?x=.m3u8", ""))
        assertNull(DlnaMedia.url("<CurrentURI>file:///tmp/test</CurrentURI>", "CurrentURI", meta))
    }

    @Test
    fun upgradedRendererUsesStableIdentityAndFreshServiceDocuments() {
        val legacy = "3e1602ff-d516-4c12-90ff-0c5f191cd679"
        val updated = DlnaXmlTemplates.rendererUuid(legacy)
        assertNotEquals(legacy, updated)
        assertEquals(updated, DlnaXmlTemplates.rendererUuid(legacy))
        assertNotEquals(updated, DlnaXmlTemplates.rendererUuid("other-device"))
        assertNotEquals("/description.xml", DlnaXmlTemplates.DESCRIPTION_PATH)
        val xml = parse(DlnaXmlTemplates.deviceDescription(updated, "TV"))
        val icon = xml.getElementsByTagName("icon").item(0) as Element
        assertEquals("image/png", icon.getElementsByTagName("mimetype").item(0).textContent)
        assertEquals(DlnaXmlTemplates.ICON_PATH, icon.getElementsByTagName("url").item(0).textContent)
        val paths = xml.getElementsByTagName("SCPDURL")
        assertEquals(3, paths.length)
        for (i in 0 until paths.length) assertTrue(paths.item(i).textContent.endsWith("/scpd-v2.xml"))
        val avt = parse(DlnaXmlTemplates.avTransportScpd())
        val actions = avt.getElementsByTagName("action")
        val set = (0 until actions.length).map { actions.item(it) as Element }.single {
            it.getElementsByTagName("name").item(0).textContent == "SetAVTransportURI"
        }
        val args = set.getElementsByTagName("argument")
        assertEquals(listOf("InstanceID", "CurrentURI", "CurrentURIMetaData"), (0 until args.length).map {
            (args.item(it) as Element).getElementsByTagName("name").item(0).textContent
        })
    }

    @Test
    fun signedQueriesKeepTheirExactBytesInCdataAndXml() {
        val url = "https://example.org/file?first=1&second=" + "a".repeat(910) + "&tail=2%2B3"
        for (text in listOf("<![CDATA[$url]]>", SoapXmlUtil.escapeXml(url))) {
            assertEquals(url, DlnaMedia.url("<u:CurrentURI>$text</u:CurrentURI>", "CurrentURI", ""))
        }
        assertNull(DlnaMedia.url("<SetAVTransportURI/>", "CurrentURI", ""))
    }

    @Test
    fun serviceDescriptionsDefineArgumentsAndAllowedRates() {
        listOf(DlnaXmlTemplates.avTransportScpd(), DlnaXmlTemplates.renderingControlScpd(),
            DlnaXmlTemplates.connectionManagerScpd()).forEach { xml ->
            val doc = parse(xml)
            val variables = doc.getElementsByTagName("stateVariable")
            val names = (0 until variables.length).map {
                (variables.item(it) as Element).getElementsByTagName("name").item(0).textContent
            }
            val arguments = doc.getElementsByTagName("relatedStateVariable")
            assertTrue(arguments.length > 0)
            for (i in 0 until arguments.length) assertTrue(arguments.item(i).textContent in names)
        }
        val av = DlnaXmlTemplates.avTransportScpd()
        for (rate in PlaybackRate.entries) assertTrue(av.contains("<allowedValue>${rate.wire}</allowedValue>"))
    }

    @Test
    fun lastChangeReportsSpeedButOmitsPrivateUrlAndPosition() {
        val state = DlnaPlaybackState(active = true, transportState = "PLAYING", durationMs = 83000L,
            uri = "https://example.org/private", rate = PlaybackRate.ONE_HALF)
        val xml = DlnaEvents.event("/avtransport/event", state)
        assertFalse(xml.contains("private"))
        assertEquals(xml, DlnaEvents.event("/avtransport/event", state.copy(positionMs = 500)))
        val event = parse(parse(xml).getElementsByTagName("LastChange").item(0).textContent)
        fun value(name: String) = (event.getElementsByTagName(name).item(0) as Element).getAttribute("val")
        assertEquals("PLAYING", value("TransportState"))
        assertEquals("3/2", value("TransportPlaySpeed"))
        assertEquals("00:01:23", value("CurrentTrackDuration"))
    }

    @Test
    fun subscriptionNotifiesOnlySubscriberAndCanBeRenewedAndCancelled() {
        val path = "/avtransport/event"
        val local = InetAddress.getByName("127.0.0.1")
        val other = InetAddress.getByName("192.0.2.2")
        val events = DlnaEvents { DlnaEvents.event(it, DlnaPlaybackState()) }
        try {
            ServerSocket(0, 2, local).use { server ->
                server.soTimeout = 3000
                val headers = mapOf("nt" to "upnp:event", "callback" to "<http://127.0.0.1:${server.localPort}/events>")
                assertNull(events.subscribe(path, other, headers))
                val sub = events.subscribe(path, local, headers)!!
                events.schedule(sub)
                server.accept().use { socket ->
                    socket.soTimeout = 2500
                    val reader = socket.getInputStream().bufferedReader()
                    assertEquals("NOTIFY /events HTTP/1.1", reader.readLine())
                    val lines = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    assertTrue("SEQ: 0" in lines)
                    assertTrue("SID: ${sub.sid}" in lines)
                    val n = lines.first { it.startsWith("CONTENT-LENGTH:") }.substringAfter(": ").toInt()
                    val body = buildString { repeat(n) { append(reader.read().toChar()) } }
                    assertTrue(body.contains("LastChange"))
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray())
                }
                assertSame(sub, events.subscribe(path, local, mapOf("sid" to sub.sid)))
                assertFalse(events.unsubscribe(path, other, sub.sid))
                assertTrue(events.unsubscribe(path, local, sub.sid))
                assertNull(events.subscribe(path, local, mapOf("sid" to sub.sid)))
            }
        } finally {
            events.close()
        }
    }
}
