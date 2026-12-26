package com.clearcast.lancast.dlna

object DlnaXmlTemplates {
    // The first renderer description had no action arguments. Controllers may cache
    // that schema by UDN, device location or service URL across app upgrades.
    const val DESCRIPTION_PATH = "/description-v3.xml"
    const val ICON_PATH = "/meow-icon.png"
    const val SERVICE_DOCUMENT = "scpd-v2.xml"

    fun rendererUuid(legacyUuid: String): String =
        java.util.UUID.nameUUIDFromBytes("clearcast-dmr-v2-$legacyUuid".toByteArray()).toString()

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
    <modelNumber>1.3</modelNumber>
    <UDN>uuid:$uuid</UDN>
    <dlna:X_DLNADOC xmlns:dlna="urn:schemas-dlna-org:device-1-0">DMR-1.50</dlna:X_DLNADOC>
    <iconList>
      <icon>
        <mimetype>image/png</mimetype><width>128</width><height>128</height><depth>24</depth>
        <url>$ICON_PATH</url>
      </icon>
    </iconList>
    <serviceList>
      <service>
        <serviceType>$SERVICE_AV_TRANSPORT</serviceType>
        <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
        <SCPDURL>/avtransport/$SERVICE_DOCUMENT</SCPDURL>
        <controlURL>/avtransport/control</controlURL>
        <eventSubURL>/avtransport/event</eventSubURL>
      </service>
      <service>
        <serviceType>$SERVICE_RENDERING_CONTROL</serviceType>
        <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
        <SCPDURL>/rendering/$SERVICE_DOCUMENT</SCPDURL>
        <controlURL>/rendering/control</controlURL>
        <eventSubURL>/rendering/event</eventSubURL>
      </service>
      <service>
        <serviceType>$SERVICE_CONNECTION_MANAGER</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/connmgr/$SERVICE_DOCUMENT</SCPDURL>
        <controlURL>/connmgr/control</controlURL>
        <eventSubURL>/connmgr/event</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""
    }

    // Controllers often build SOAP requests directly from these argument definitions.
    private data class Action(
        val name: String,
        val inputs: Map<String, String> = emptyMap(),
        val outputs: Map<String, String> = emptyMap()
    )

    private val instance = mapOf("InstanceID" to "A_ARG_TYPE_InstanceID")
    private val channel = instance + ("Channel" to "A_ARG_TYPE_Channel")
    private val seek = instance + mapOf("Unit" to "A_ARG_TYPE_SeekMode", "Target" to "A_ARG_TYPE_SeekTarget")

    private val avTransport by lazy {
        scpd(listOf(
            Action("SetAVTransportURI", instance + mapOf("CurrentURI" to "AVTransportURI", "CurrentURIMetaData" to "AVTransportURIMetaData")),
            Action("SetNextAVTransportURI", instance + mapOf("NextURI" to "NextAVTransportURI", "NextURIMetaData" to "NextAVTransportURIMetaData")),
            Action("Play", instance + ("Speed" to "TransportPlaySpeed")),
            Action("Pause", instance), Action("Stop", instance), Action("Seek", seek),
            Action("GetTransportInfo", instance, mapOf("CurrentTransportState" to "TransportState",
                "CurrentTransportStatus" to "TransportStatus", "CurrentSpeed" to "TransportPlaySpeed")),
            Action("GetPositionInfo", instance, mapOf("Track" to "CurrentTrack", "TrackDuration" to "CurrentTrackDuration",
                "TrackMetaData" to "CurrentTrackMetaData", "TrackURI" to "CurrentTrackURI", "RelTime" to "RelativeTimePosition",
                "AbsTime" to "AbsoluteTimePosition", "RelCount" to "RelativeCounterPosition", "AbsCount" to "AbsoluteCounterPosition")),
            Action("GetMediaInfo", instance, mapOf("NrTracks" to "NumberOfTracks", "MediaDuration" to "CurrentMediaDuration",
                "CurrentURI" to "AVTransportURI", "CurrentURIMetaData" to "AVTransportURIMetaData",
                "NextURI" to "NextAVTransportURI", "NextURIMetaData" to "NextAVTransportURIMetaData",
                "PlayMedium" to "PlaybackStorageMedium", "RecordMedium" to "RecordStorageMedium", "WriteStatus" to "RecordMediumWriteStatus")),
            Action("GetDeviceCapabilities", instance, mapOf("PlayMedia" to "PossiblePlaybackStorageMedia",
                "RecMedia" to "PossibleRecordStorageMedia", "RecQualityModes" to "PossibleRecordQualityModes")),
            Action("GetTransportSettings", instance, mapOf("PlayMode" to "CurrentPlayMode", "RecQualityMode" to "CurrentRecordQualityMode")),
            Action("GetCurrentTransportActions", instance, mapOf("Actions" to "CurrentTransportActions"))
        ))
    }

    private val rendering by lazy {
        scpd(listOf(
            Action("GetVolume", channel, mapOf("CurrentVolume" to "Volume")),
            Action("SetVolume", channel + ("DesiredVolume" to "Volume")),
            Action("GetMute", channel, mapOf("CurrentMute" to "Mute")),
            Action("SetMute", channel + ("DesiredMute" to "Mute"))
        ))
    }

    private val connection by lazy {
        scpd(listOf(
            Action("GetProtocolInfo", outputs = mapOf("Source" to "SourceProtocolInfo", "Sink" to "SinkProtocolInfo")),
            Action("GetCurrentConnectionIDs", outputs = mapOf("ConnectionIDs" to "CurrentConnectionIDs")),
            Action("GetCurrentConnectionInfo", mapOf("ConnectionID" to "A_ARG_TYPE_ConnectionID"), mapOf(
                "RcsID" to "A_ARG_TYPE_RcsID", "AVTransportID" to "A_ARG_TYPE_AVTransportID", "ProtocolInfo" to "A_ARG_TYPE_ProtocolInfo",
                "PeerConnectionManager" to "A_ARG_TYPE_ConnectionManager", "PeerConnectionID" to "A_ARG_TYPE_ConnectionID",
                "Direction" to "A_ARG_TYPE_Direction", "Status" to "A_ARG_TYPE_ConnectionStatus"))
        ), setOf("SourceProtocolInfo", "SinkProtocolInfo", "CurrentConnectionIDs"))
    }

    fun avTransportScpd() = avTransport
    fun renderingControlScpd() = rendering
    fun connectionManagerScpd() = connection

    private fun scpd(actions: List<Action>, evented: Set<String> = setOf("LastChange")) = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?><scpd xmlns="urn:schemas-upnp-org:service-1-0">""")
        append("<specVersion><major>1</major><minor>0</minor></specVersion><actionList>")
        val variables = evented.toMutableSet()
        for (action in actions) {
            append("<action><name>${action.name}</name><argumentList>")
            for ((direction, args) in listOf("in" to action.inputs, "out" to action.outputs)) {
                for ((name, variable) in args) {
                    variables.add(variable)
                    append("<argument><name>$name</name><direction>$direction</direction>")
                    append("<relatedStateVariable>$variable</relatedStateVariable></argument>")
                }
            }
            append("</argumentList></action>")
        }
        append("</actionList><serviceStateTable>")
        for (v in variables) {
            val type = when (v) {
                "Volume" -> "ui2"
                "Mute" -> "boolean"
                "A_ARG_TYPE_InstanceID", "CurrentTrack", "NumberOfTracks" -> "ui4"
                "A_ARG_TYPE_ConnectionID", "A_ARG_TYPE_RcsID", "A_ARG_TYPE_AVTransportID",
                "RelativeCounterPosition", "AbsoluteCounterPosition" -> "i4"
                else -> "string"
            }
            val values = when (v) {
                "TransportState" -> listOf("STOPPED", "PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK", "NO_MEDIA_PRESENT")
                "TransportStatus" -> listOf("OK", "ERROR_OCCURRED")
                "TransportPlaySpeed" -> PlaybackRate.entries.map { it.wire }
                "A_ARG_TYPE_Channel" -> listOf("Master")
                "A_ARG_TYPE_SeekMode" -> listOf("REL_TIME", "ABS_TIME")
                "A_ARG_TYPE_Direction" -> listOf("Input", "Output")
                "A_ARG_TYPE_ConnectionStatus" -> listOf("OK", "Unknown")
                "CurrentPlayMode" -> listOf("NORMAL")
                else -> emptyList()
            }
            append("""<stateVariable sendEvents="${if (v in evented) "yes" else "no"}"><name>$v</name><dataType>$type</dataType>""")
            if (values.isNotEmpty()) {
                append("<allowedValueList>")
                values.forEach { append("<allowedValue>$it</allowedValue>") }
                append("</allowedValueList>")
            }
            if (v == "Volume") append("<allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange>")
            append("</stateVariable>")
        }
        append("</serviceStateTable></scpd>")
    }
}
