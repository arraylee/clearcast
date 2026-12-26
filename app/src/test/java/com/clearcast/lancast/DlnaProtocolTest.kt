package com.clearcast.lancast

import com.clearcast.lancast.dlna.DlnaXmlTemplates
import com.clearcast.lancast.dlna.SoapXmlUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaProtocolTest {

    @Test
    fun soapTagExtractionUnescapesSignedVideoUrls() {
        val soapBody = """
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <InstanceID>0</InstanceID>
                  <CurrentURI>https://cdn.example.com/play.m3u8?vid=123&amp;token=a&amp;b=2</CurrentURI>
                  <CurrentURIMetaData>&lt;DIDL-Lite&gt;&lt;item&gt;&lt;dc:title&gt;三体 第1集&lt;/dc:title&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
                </u:SetAVTransportURI>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        val uri = SoapXmlUtil.extractTagValue(soapBody, "CurrentURI")
        assertEquals("https://cdn.example.com/play.m3u8?vid=123&token=a&b=2", uri)

        val meta = SoapXmlUtil.extractTagValue(soapBody, "CurrentURIMetaData")
        val title = SoapXmlUtil.extractTitleFromMetadata(meta)
        assertEquals("三体 第1集", title)
    }

    @Test
    fun durationFormatAndParseRoundTrip() {
        assertEquals("00:00:00", SoapXmlUtil.formatDurationMs(0L))
        assertEquals("01:23:45", SoapXmlUtil.formatDurationMs(5_025_000L))
        assertEquals(5_025_000L, SoapXmlUtil.parseTimeToMs("01:23:45"))
        assertEquals(95_000L, SoapXmlUtil.parseTimeToMs("00:01:35.500"))
        assertEquals(125_000L, SoapXmlUtil.parseTimeToMs("02:05"))
    }

    @Test
    fun deviceDescriptionIncludesAllThreeUpnpServicesAndEscapesName() {
        val xml = DlnaXmlTemplates.deviceDescription("test-uuid-123", "清屏投屏·索尼 <75寸> & 极米")
        assertTrue(xml.contains("<UDN>uuid:test-uuid-123</UDN>"))
        assertTrue(xml.contains("清屏投屏·索尼 &lt;75寸&gt; &amp; 极米"))
        assertTrue(xml.contains(DlnaXmlTemplates.SERVICE_AV_TRANSPORT))
        assertTrue(xml.contains(DlnaXmlTemplates.SERVICE_RENDERING_CONTROL))
        assertTrue(xml.contains(DlnaXmlTemplates.SERVICE_CONNECTION_MANAGER))
        assertTrue(DlnaXmlTemplates.SINK_PROTOCOL_INFO.contains("application/vnd.apple.mpegurl"))
    }
}
