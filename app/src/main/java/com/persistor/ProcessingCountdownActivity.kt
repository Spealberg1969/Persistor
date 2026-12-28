package com.persistor

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** Short-lived alarm-style screen shown above the keyguard while the scheduled countdown is active. */
class ProcessingCountdownActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var countdownText: TextView

    private val ticker = object : Runnable {
        override fun run() = updateCountdown()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (ScheduledProcessingAlarm.snapshot(this).phase != ProcessingTimerPhase.COUNTDOWN) {
            finish()
            return
        }
        createCountdownView()
        updateCountdown()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateCountdown()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    private fun createCountdownView() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(18, 20, 24))
            setPadding(dp(28), dp(36), dp(28), dp(36))
        }
        val title = TextView(this).apply {
            text = getString(R.string.countdown_title)
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val description = TextView(this).apply {
            text = getString(R.string.countdown_starts_in)
            textSize = 18f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        }
        countdownText = TextView(this).apply {
            text = "10"
            textSize = 88f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val seconds = TextView(this).apply {
            text = getString(R.string.countdown_seconds)
            textSize = 18f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        }
        val cancelButton = Button(this).apply {
            text = getString(R.string.countdown_cancel)
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ContextCompat.getColorStateList(this@ProcessingCountdownActivity, android.R.color.holo_red_dark)
            setOnClickListener {
                ScheduledProcessingAlarm.cancel(this@ProcessingCountdownActivity)
                finish()
            }
        }

        root.addView(title, centeredParams())
        root.addView(description, centeredParams(dp(16)))
        root.addView(countdownText, centeredParams(dp(4)))
        root.addView(seconds, centeredParams())
        root.addView(cancelButton, centeredParams(dp(32)))
        setContentView(root)
    }

    private fun updateCountdown() {
        if (!::countdownText.isInitialized) return
        val snapshot = ScheduledProcessingAlarm.snapshot(this)
        val endAt = snapshot.countdownEndsAtMillis
        if (snapshot.phase != ProcessingTimerPhase.COUNTDOWN || endAt == null) {
            finish()
            return
        }
        val remaining = countdownSecondsRemaining(endAt, System.currentTimeMillis())
        if (remaining == 0L) {
            finish()
            return
        }
        countdownText.text = remaining.toString()
        handler.removeCallbacks(ticker)
        handler.postDelayed(ticker, 250L)
    }

    private fun centeredParams(topMargin: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        if (topMargin > 0) setMargins(0, topMargin, 0, 0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
