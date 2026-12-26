package com.clearcast.lancast.receiver

/**
 * Splits H.264 Annex-B codec config data into separate SPS (csd-0) and PPS (csd-1)
 * NAL units for maximum compatibility with older Android 8/9/10 XGIMI hardware decoders.
 */
object AnnexBParser {
    data class H264Csd(val sps: ByteArray?, val pps: ByteArray?)

    fun splitH264SpsPps(csd: ByteArray): H264Csd {
        if (csd.size < 5) return H264Csd(null, null)
        val startOffsets = findStartCodes(csd)
        if (startOffsets.isEmpty()) return H264Csd(null, null)

        var sps: ByteArray? = null
        var pps: ByteArray? = null

        for (i in startOffsets.indices) {
            val start = startOffsets[i].offset
            val scLen = startOffsets[i].length
            val end = if (i + 1 < startOffsets.size) startOffsets[i + 1].offset else csd.size
            val nalHeaderIndex = start + scLen
            if (nalHeaderIndex >= end) continue

            val nalType = csd[nalHeaderIndex].toInt() and 0x1F
            val nalWithStartCode = csd.copyOfRange(start, end)
            when (nalType) {
                7 -> sps = nalWithStartCode
                8 -> pps = nalWithStartCode
            }
        }
        return H264Csd(sps, pps)
    }

    private data class StartCode(val offset: Int, val length: Int)

    private fun findStartCodes(data: ByteArray): List<StartCode> {
        val result = mutableListOf<StartCode>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    result.add(StartCode(i, 3))
                    i += 3
                    continue
                } else if (i + 3 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    result.add(StartCode(i, 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        return result
    }
}
