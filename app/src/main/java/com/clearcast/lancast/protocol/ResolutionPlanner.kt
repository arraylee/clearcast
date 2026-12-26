package com.clearcast.lancast.protocol

import kotlin.math.min

/**
 * Computes hardware-encoder-safe capture dimensions (multiples of 16, exact aspect ratio preserved)
 * fitting within both the chosen QualityPreset and the receiver's hardware decoder limit.
 */
object ResolutionPlanner {
    data class Size(val width: Int, val height: Int)

    fun computeTargetSize(
        sourceWidth: Int,
        sourceHeight: Int,
        presetMaxLongEdge: Int,
        receiverMaxWidth: Int,
        receiverMaxHeight: Int
    ): Size {
        val srcW = sourceWidth.coerceAtLeast(320)
        val srcH = sourceHeight.coerceAtLeast(320)
        val isLandscape = srcW >= srcH

        val recLong = maxOf(receiverMaxWidth, receiverMaxHeight).coerceAtLeast(1280)
        val recShort = minOf(receiverMaxWidth, receiverMaxHeight).coerceAtLeast(720)

        val maxLong = min(presetMaxLongEdge, recLong)
        val maxShort = recShort

        val longSrc = maxOf(srcW, srcH).toDouble()
        val shortSrc = minOf(srcW, srcH).toDouble()

        val scale = min(
            1.0,
            min(maxLong / longSrc, maxShort / shortSrc)
        )

        var targetW = align16((srcW * scale).toInt())
        var targetH = align16((srcH * scale).toInt())

        // Guarantee non-zero safe bounds
        targetW = targetW.coerceAtLeast(320)
        targetH = targetH.coerceAtLeast(320)

        // Ensure orientation matches source strictly
        if (isLandscape && targetW < targetH) {
            val tmp = targetW
            targetW = targetH
            targetH = tmp
        } else if (!isLandscape && targetH < targetW) {
            val tmp = targetW
            targetW = targetH
            targetH = tmp
        }

        return Size(targetW, targetH)
    }

    fun align16(value: Int): Int {
        val aligned = value and 0xFFFFFFF0.toInt()
        return if (aligned < 16) 16 else aligned
    }

    /**
     * Generates a human-friendly 4-digit LAN casting code from the receiver IPv4 address
     * (plus fallback hash if IP is unavailable).
     */
    fun generateCastCode(ip: String?): String {
        if (ip.isNullOrBlank()) return "0000"
        val parts = ip.split(".")
        if (parts.size == 4) {
            val c = parts[2].toIntOrNull()
            val d = parts[3].toIntOrNull()
            if (c != null && d != null && c in 0..255 && d in 0..255) {
                val code = ((c * 31 + d * 17 + 1000) % 9000) + 1000
                return code.toString()
            }
        }
        val hash = ((ip.hashCode() and 0x7FFFFFFF) % 9000) + 1000
        return hash.toString()
    }
}
