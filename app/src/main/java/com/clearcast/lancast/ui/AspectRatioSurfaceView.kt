package com.clearcast.lancast.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView

/**
 * SurfaceView that strictly preserves the incoming tablet aspect ratio (e.g. 16:10, 3:2, portrait)
 * inside the XGIMI 16:9 projection frame without stretching or cropping.
 */
class AspectRatioSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var videoWidth: Int = 16
    private var videoHeight: Int = 10

    fun setVideoAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (videoWidth == width && videoHeight == height) return
        videoWidth = width
        videoHeight = height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentW = MeasureSpec.getSize(widthMeasureSpec)
        val parentH = MeasureSpec.getSize(heightMeasureSpec)
        if (parentW <= 0 || parentH <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        val videoRatio = videoWidth.toDouble() / videoHeight.toDouble()
        val parentRatio = parentW.toDouble() / parentH.toDouble()

        val measuredW: Int
        val measuredH: Int
        if (videoRatio > parentRatio) {
            measuredW = parentW
            measuredH = (parentW / videoRatio).toInt().coerceAtLeast(1)
        } else {
            measuredH = parentH
            measuredW = (parentH * videoRatio).toInt().coerceAtLeast(1)
        }
        setMeasuredDimension(measuredW, measuredH)
    }
}
