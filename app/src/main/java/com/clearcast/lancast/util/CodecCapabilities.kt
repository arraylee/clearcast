package com.clearcast.lancast.util

import android.media.MediaCodecList
import android.media.MediaFormat

data class DecoderCapability(
    val supportedCodecs: List<String>,
    val maxWidth: Int,
    val maxHeight: Int
)

object CodecCapabilities {
    fun queryReceiverCapabilities(): DecoderCapability {
        val codecs = linkedSetOf<String>()
        var bestW = 1920
        var bestH = 1200

        try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val name = info.name.lowercase()
                // Prefer hardware decoders when estimating high-res ceiling
                val isSoftware = name.startsWith("omx.google.") || name.startsWith("c2.android.")
                for (type in info.supportedTypes) {
                    val mime = type.lowercase()
                    if (mime == MediaFormat.MIMETYPE_VIDEO_AVC || mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                        codecs.add(mime)
                        if (!isSoftware) {
                            try {
                                val vc = info.getCapabilitiesForType(type).videoCapabilities
                                val maxW = vc.supportedWidths.upper
                                val maxH = vc.supportedHeights.upper
                                // Cap at 2560x1600 to keep LAN mirroring super responsive
                                val cappedW = maxW.coerceIn(1920, 2560)
                                val cappedH = maxH.coerceIn(1080, 1600)
                                if (cappedW * cappedH > bestW * bestH) {
                                    bestW = cappedW
                                    bestH = cappedH
                                }
                            } catch (_: Exception) {
                                // ignore capability query failure on older HALs
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // fallback safely
        }

        if (codecs.isEmpty()) {
            codecs.add(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        return DecoderCapability(
            supportedCodecs = codecs.toList(),
            maxWidth = bestW,
            maxHeight = bestH
        )
    }

    fun supportsHardwareEncoder(mime: String): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder &&
                    !info.name.lowercase().startsWith("omx.google.") &&
                    !info.name.lowercase().startsWith("c2.android.") &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
        } catch (_: Exception) {
            false
        }
    }
}
