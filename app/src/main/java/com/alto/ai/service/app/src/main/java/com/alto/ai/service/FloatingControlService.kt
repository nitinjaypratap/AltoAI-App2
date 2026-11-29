package com.alto.ai.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.alto.ai.brain.AltoBrainEngine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import java.util.Locale

class FloatingControlService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: LinearLayout
    private lateinit var statusTicker: TextView
    private lateinit var runBtn: TextView
    private lateinit var pauseBtn: TextView
    private lateinit var forceCloseBtn: TextView
    private lateinit var micBtn: TextView

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var speechRecognizer: SpeechRecognizer? = null

    private var lastCommand: String = ""
    private var lastTargetPackage: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createOverlayHud()

        serviceScope.launch {
            AltoBrainEngine.agentState.collectLatest { state ->
                statusTicker.text = state.statusMessage
                runBtn.alpha = if (state.isRunning && !state.isPaused) 0.5f else 1.0f
                pauseBtn.alpha = if (state.isPaused || !state.isRunning) 0.5f else 1.0f
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START_TASK) {
            lastCommand = intent.getStringExtra(EXTRA_COMMAND).orEmpty()
            lastTargetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
            if (lastCommand.isNotBlank()) {
                AltoBrainEngine.executeGoal(applicationContext, lastCommand, lastTargetPackage)
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlayHud() {
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 220
        }

        val bgDrawable = GradientDrawable().apply {
            setColor(Color.parseColor("#E60A0E1A"))
            cornerRadius = 36f
            setStroke(3, Color.parseColor("#00F0FF"))
        }

        overlayView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bgDrawable
            setPadding(24, 18, 24, 18)
        }

        statusTicker = TextView(this).apply {
            text = "ALTO HUD Ready"
            setTextColor(Color.parseColor("#00F0FF"))
            textSize = 12f
            maxWidth = 520
            setPadding(0, 0, 0, 12)
        }
        overlayView.addView(statusTicker)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        runBtn = createHudButton("RUN", "#00F0FF") {
            if (AltoBrainEngine.agentState.value.isPaused) {
                AltoBrainEngine.resume()
            } else if (lastCommand.isNotBlank()) {
                AltoBrainEngine.executeGoal(applicationContext, lastCommand, lastTargetPackage)
            }
        }

        pauseBtn = createHudButton("PAUSE", "#F59E0B") {
            AltoBrainEngine.pause()
        }

        forceCloseBtn = createHudButton("KILL", "#EF4444") {
            AltoBrainEngine.forceStop()
            stopSelf()
        }

        micBtn = createHudButton("MIC", "#D946EF") {
            triggerFloatingVoice()
        }

        btnRow.addView(runBtn)
        btnRow.addView(pauseBtn)
        btnRow.addView(forceCloseBtn)
        btnRow.addView(micBtn)
        overlayView.addView(btnRow)

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f

        overlayView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX - initialTouchX).toInt()
                    params.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(overlayView, params)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(overlayView, params)
    }

    private fun createHudButton(label: String, hexColor: String, onClick: () -> Unit): TextView {
        val pill = GradientDrawable().apply {
            setColor(Color.parseColor("#22FFFFFF"))
            cornerRadius = 20f
            setStroke(2, Color.parseColor(hexColor))
        }
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(hexColor))
            textSize = 11f
            background = pill
            setPadding(20, 12, 20, 12)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(6, 0, 6, 0)
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun triggerFloatingVoice() {
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    statusTicker.text = "Listening..."
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    statusTicker.text = "Voice error ($error)"
                }
                override fun onResults(results: Bundle?) {
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!spoken.isNullOrBlank()) {
                        lastCommand = spoken
                        AltoBrainEngine.executeGoal(applicationContext, spoken, lastTargetPackage)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        speechRecognizer?.startListening(intent)
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        serviceScope.cancel()
        if (::overlayView.isInitialized && overlayView.parent != null) {
            windowManager.removeView(overlayView)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START_TASK = "com.alto.ai.ACTION_START_TASK"
        const val EXTRA_COMMAND = "extra_command"
        const val EXTRA_TARGET_PACKAGE = "extra_target_package"
    }
}
