package com.bypasscam.app.camera

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks active recording duration with pause/resume support for in-recording camera flips.
 */
class RecordingTimer {

    private val _durationSeconds = MutableStateFlow(0L)
    val durationSeconds: StateFlow<Long> = _durationSeconds.asStateFlow()

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val handler = Handler(Looper.getMainLooper())
    private var accumulatedElapsedMs = 0L
    private var lastResumeUptimeMs = 0L

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (_isActive.value && !_isPaused.value) {
                val totalMs = accumulatedElapsedMs + (SystemClock.uptimeMillis() - lastResumeUptimeMs)
                _durationSeconds.value = totalMs / 1000L
                handler.postDelayed(this, TICK_INTERVAL_MS)
            }
        }
    }

    fun start() {
        accumulatedElapsedMs = 0L
        lastResumeUptimeMs = SystemClock.uptimeMillis()
        _durationSeconds.value = 0L
        _isActive.value = true
        _isPaused.value = false
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    fun pause() {
        if (_isActive.value && !_isPaused.value) {
            accumulatedElapsedMs += (SystemClock.uptimeMillis() - lastResumeUptimeMs)
            _isPaused.value = true
            handler.removeCallbacks(tickRunnable)
        }
    }

    fun resume() {
        if (_isActive.value && _isPaused.value) {
            lastResumeUptimeMs = SystemClock.uptimeMillis()
            _isPaused.value = false
            handler.removeCallbacks(tickRunnable)
            handler.post(tickRunnable)
        }
    }

    fun stop() {
        _isActive.value = false
        _isPaused.value = false
        _durationSeconds.value = 0L
        accumulatedElapsedMs = 0L
        handler.removeCallbacks(tickRunnable)
    }

    private companion object {
        private const val TICK_INTERVAL_MS = 250L
    }
}
