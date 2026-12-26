package com.clearcast.lancast.dlna

object DlnaXmlTemplates {
    const val DEVICE_TYPE_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val SERVICE_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val SERVICE_RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val SERVICE_CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"

    val SINK_PROTOCOL_INFO = listOf(
        "http-get:*:video/mp4:*",
        "http-get:*:video/x-matroska:*",
        "http-get:*:video/mpeg:*",
        "http-get:*:video/mp2t:*",
        "http-get:*:video/x-flv:*",
        "http-get:*:video/webm:*",
        "http-get:*:video/3gpp:*",
        "http-get:*:application/vnd.apple.mpegurl:*",
        "http-get:*:application/x-mpegURL:*",
        "http-get:*:audio/mpeg:*",
        "http-get:*:audio/mp4:*",
        "http-get:*:audio/aac:*",
        "http-get:*:audio/wav:*",
        "http-get:*:*:*"
    ).joinToString(",")

    fun deviceDescription(uuid: String, friendlyName: String): String {
        val safeName = SoapXmlUtil.escapeXml(friendlyName)
        return """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>$DEVICE_TYPE_RENDERER</deviceType>
    <friendlyName>$safeName</friendlyName>
    <manufacturer>ClearCast</manufacturer>
    <modelName>ClearCast MediaRenderer</modelName>
    <modelNumber>1.1</modelNumber>
    <UDN>uuid:$uuid</UDN>
    <dlna:X_DLNADOC xmlns:dlna="urn:schemas-dlna-org:device-1-0">DMR-1.50</dlna:X_DLNADOC>
    <serviceList>
      <service>
        <serviceType>$SERVICE_AV_TRANSPORT</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/avtransport/scpd.xml</SCPDURL>
        <controlURL>/avtransport/control</controlURL>
        <eventSubURL>/avtransport/event</eventSubURL>
      </service>
      <service>
        <serviceType>$SERVICE_RENDERING_CONTROL</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/rendering/scpd.xml</SCPDURL>
        <controlURL>/rendering/control</controlURL>
        <eventSubURL>/rendering/event</eventSubURL>
      </service>
      <service>
        <serviceType>$SERVICE_CONNECTION_MANAGER</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/connmgr/scpd.xml</SCPDURL>
        <controlURL>/connmgr/control</controlURL>
        <eventSubURL>/connmgr/event</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""
    }

    fun avTransportScpd(): String = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>SetAVTransportURI</name></action>
    <action><name>SetNextAVTransportURI</name></action>
    <action><name>Play</name></action>
    <action><name>Pause</name></action>
    <action><name>Stop</name></action>
    <action><name>Seek</name></action>
    <action><name>GetTransportInfo</name></action>
    <action><name>GetPositionInfo</name></action>
    <action><name>GetMediaInfo</name></action>
    <action><name>GetDeviceCapabilities</name></action>
    <action><name>GetCurrentTransportActions</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

    fun renderingControlScpd(): String = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetVolume</name></action>
    <action><name>SetVolume</name></action>
    <action><name>GetMute</name></action>
    <action><name>SetMute</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

    fun connectionManagerScpd(): String = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetProtocolInfo</name></action>
    <action><name>GetCurrentConnectionIDs</name></action>
    <action><name>GetCurrentConnectionInfo</name></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
}
