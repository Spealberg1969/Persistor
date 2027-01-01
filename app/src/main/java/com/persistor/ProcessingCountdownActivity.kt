package com.persistor

import androidx.appcompat.app.AppCompatActivity
import android.app.KeyguardManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Alarm-style countdown and processing log shown above the keyguard. */
class ProcessingCountdownActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var countdownText: TextView
    private var matrixLogText: TextView? = null
    private var matrixScrollView: ScrollView? = null
    private var sawCountdown = false
    private var matrixMode = false
    private var checkingMatrixPreference = false
    private var matrixBaselineRunId = 0L
    private var matrixRunId: Long? = null
    private var matrixClosing = false

    private val ticker = object : Runnable {
        override fun run() = updateCountdown()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)

        if (ScheduledProcessingAlarm.snapshot(this).phase != ProcessingTimerPhase.COUNTDOWN) {
            finish()
            return
        }
        matrixBaselineRunId = ProcessingState.runState.value.runId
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
            text = tr(R.string.countdown_title)
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val description = TextView(this).apply {
            text = tr(R.string.countdown_starts_in)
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
            text = tr(R.string.countdown_seconds)
            textSize = 18f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
        }
        val cancelButton = Button(this).apply {
            text = tr(R.string.countdown_cancel)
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
        if (matrixMode) {
            updateMatrixLog()
            return
        }
        val snapshot = ScheduledProcessingAlarm.snapshot(this)
        val endAt = snapshot.countdownEndsAtMillis
        if (snapshot.phase == ProcessingTimerPhase.COUNTDOWN && endAt != null) {
            sawCountdown = true
            countdownText.text = countdownSecondsRemaining(endAt, System.currentTimeMillis()).toString()
            handler.removeCallbacks(ticker)
            handler.postDelayed(ticker, 250L)
            return
        }
        val requestedEnd = intent.getLongExtra(ScheduledProcessingAlarm.EXTRA_COUNTDOWN_END, -1L)
        if (!sawCountdown || requestedEnd <= 0L || System.currentTimeMillis() < requestedEnd) {
            finish()
            return
        }
        showMatrixLogIfAllowed()
    }

    private fun showMatrixLogIfAllowed() {
        if (checkingMatrixPreference) return
        checkingMatrixPreference = true
        lifecycleScope.launch {
            val enabled = FolderStore(applicationContext).matrixLogOnLockScreen.first()
            val keyguard = getSystemService(KeyguardManager::class.java)
            if (!enabled || keyguard?.isKeyguardLocked != true) {
                finish()
                return@launch
            }
            matrixMode = true
            matrixRunId = ProcessingState.runState.value.takeIf { it.running }?.runId
            createMatrixView()
            updateMatrixLog()
            lifecycleScope.launch {
                AppLogStore.updates.collect {
                    if (matrixMode && !matrixClosing) renderMatrixLog()
                }
            }
            lifecycleScope.launch {
                ProcessingState.runState.collect(::observeProcessingRun)
            }
        }
    }

    private fun createMatrixView() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(20), dp(16), dp(12))
        }
        val title = TextView(this).apply {
            text = "PERSISTOR // POST-PROCESSING"
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(0, 255, 70))
        }
        matrixLogText = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(0, 220, 55))
            setTextIsSelectable(false)
        }
        matrixScrollView = ScrollView(this).apply {
            isFillViewport = true
            addView(matrixLogText)
        }
        root.addView(title, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) })
        root.addView(matrixScrollView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        setContentView(root)
    }

    private fun updateMatrixLog() {
        renderMatrixLog()
    }

    private fun renderMatrixLog() {
        val textView = matrixLogText ?: return
        textView.text = AppLogStore.latestContent(this, AppLogType.PROCESSING)
            .ifEmpty { tr(R.string.x_wait_log) }
        matrixScrollView?.post { matrixScrollView?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun observeProcessingRun(state: ProcessingRunState) {
        if (!matrixMode || matrixClosing) return
        if (matrixRunId == null && (state.running || state.runId > matrixBaselineRunId)) {
            matrixRunId = state.runId
        }
        if (matrixRunId == state.runId && !state.running && state.result != null) {
            matrixClosing = true
            AppLogStore.appendLatest(
                this,
                AppLogType.PROCESSING,
                "INFO",
                tr(R.string.x_matrix_closed),
            )
            renderMatrixLog()
            matrixLogText?.postOnAnimation {
                if (!isFinishing) finish()
            }
        } else {
            renderMatrixLog()
        }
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
