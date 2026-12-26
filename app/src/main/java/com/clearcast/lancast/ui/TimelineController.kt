package com.clearcast.lancast.ui

import android.annotation.SuppressLint
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import com.clearcast.lancast.R
import com.clearcast.lancast.databinding.ActivityReceiverBinding
import com.clearcast.lancast.dlna.DlnaPlaybackState
import com.clearcast.lancast.dlna.DlnaVideoPlayer
import com.clearcast.lancast.dlna.SeekPreview
import com.clearcast.lancast.dlna.SoapXmlUtil

/** The cursor is independent of playback until OK, or until a touch drag ends. */
internal class TimelineController(
    private val view: ActivityReceiverBinding,
    private val player: DlnaVideoPlayer,
    private val cancelAutoHide: () -> Unit
) : SeekBar.OnSeekBarChangeListener {
    private val handler = Handler(Looper.getMainLooper())
    private var cursor: SeekPreview? = null
    private var heldKey = 0
    private var downAt = 0L
    private var touching = false
    private val bar = view.pbDlnaProgress
    private val timeout = Runnable { cancel() }
    val active get() = cursor != null

    @SuppressLint("ClickableViewAccessibility")
    fun bind() {
        bar.max = SeekPreview.SCALE
        bar.setOnSeekBarChangeListener(this)
        bar.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_CANCEL && touching) cancel()
            false
        }
        view.btnDlnaScrub.setOnClickListener { begin() }
    }

    fun render(state: DlnaPlaybackState) {
        if (cursor?.validFor(state) == false) cancel()
        val preview = cursor
        val pos = preview?.positionMs ?: state.positionMs
        val duration = preview?.durationMs ?: state.durationMs
        val canSeek = state.canSeek && duration > 0 && state.errorMessage == null
        bar.isEnabled = canSeek
        view.btnDlnaScrub.visibility = if (canSeek) View.VISIBLE else View.GONE
        if (!touching) bar.progress = SeekPreview.progress(pos, duration)
        val selected = SoapXmlUtil.formatDurationMs(pos)
        view.tvDlnaTime.text = "$selected / ${SoapXmlUtil.formatDurationMs(duration)}"
    }

    private fun begin(): Boolean {
        val state = player.state.value
        if (!state.canSeek || state.durationMs <= 0 || state.errorMessage != null) {
            Toast.makeText(bar.context, "当前视频暂时不能拖动进度", Toast.LENGTH_SHORT).show()
            return false
        }
        cancelAutoHide()
        cursor = SeekPreview(state.item, state.durationMs, state.positionMs)
        view.dlnaHud.visibility = View.VISIBLE
        style(true)
        render(state)
        resetTimeout()
        return true
    }

    private fun style(editing: Boolean) {
        val color = bar.context.getColor(if (editing) R.color.accent_amber else R.color.accent_cyan)
        bar.thumbTintList = ColorStateList.valueOf(color)
        bar.progressTintList = ColorStateList.valueOf(color)
        view.tvDlnaTime.setTextColor(color)
        view.tvDlnaStateBadge.visibility = if (editing) View.INVISIBLE else View.VISIBLE
        view.dlnaActions.visibility = if (editing) View.INVISIBLE else View.VISIBLE
        view.tvSeekHint.visibility = if (editing) View.VISIBLE else View.GONE
    }

    private fun resetTimeout() {
        handler.removeCallbacks(timeout)
        if (!touching) handler.postDelayed(timeout, 15_000)
    }

    fun cancel() {
        handler.removeCallbacksAndMessages(null)
        heldKey = 0
        touching = false
        if (cursor == null) return
        cursor = null
        render(player.state.value)
        view.dlnaHud.visibility = View.GONE
        style(false)
    }

    private fun commit() {
        val preview = cursor ?: return
        cancel()
        player.commitPreview(preview)
    }

    private fun nudge() {
        val direction = if (heldKey == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
        cursor?.move(direction, SystemClock.uptimeMillis() - downAt)
        render(player.state.value)
    }

    private val repeatMove = object : Runnable {
        override fun run() {
            if (heldKey == 0 || !active) return
            nudge()
            if (active) handler.postDelayed(this, 100L)
        }
    }

    fun handleKey(event: KeyEvent): Boolean {
        val key = event.keyCode
        val horizontal = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
        if (!active && (!horizontal || view.dlnaHud.isShown)) return false
        if (event.action == KeyEvent.ACTION_UP) {
            if (key == heldKey) {
                handler.removeCallbacks(repeatMove)
                heldKey = 0
                resetTimeout()
            }
            return horizontal || active
        }
        if (event.action != KeyEvent.ACTION_DOWN || touching) return false
        if (event.repeatCount > 0) {
            if (active) resetTimeout()
            return true
        }
        if (horizontal) {
            if (!active && !begin()) return true
            handler.removeCallbacks(repeatMove)
            heldKey = key
            downAt = SystemClock.uptimeMillis()
            nudge()
            handler.postDelayed(repeatMove, 400)
            resetTimeout()
            return true
        }
        return when (key) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                commit()
                true
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                cancel()
                true
            }
            else -> {
                // A separate playback shortcut never commits an unfinished preview.
                if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN ||
                    key in KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE..KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                    key == KeyEvent.KEYCODE_MEDIA_PAUSE || key == KeyEvent.KEYCODE_MEDIA_PLAY) cancel()
                false
            }
        }
    }

    override fun onStartTrackingTouch(seekBar: SeekBar) {
        handler.removeCallbacks(repeatMove)
        heldKey = 0
        touching = active || begin()
        handler.removeCallbacks(timeout)
    }

    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
        if (!fromUser) return
        // Accessibility actions may change the thumb without a touch gesture.
        if (!active && !begin()) return
        cursor?.drag(progress)
        if (touching) render(player.state.value) else commit()
    }

    override fun onStopTrackingTouch(seekBar: SeekBar) {
        if (touching) commit()
    }
}
