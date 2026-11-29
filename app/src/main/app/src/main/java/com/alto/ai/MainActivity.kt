package com.alto.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.alto.ai.brain.AltoBrainEngine
import com.alto.ai.service.AltoAccessibilityService
import com.alto.ai.service.AltoForegroundService
import com.alto.ai.service.FloatingControlService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.*
import kotlin.math.cos
import kotlin.math.sin

data class InstalledApp(
    val name: String,
    val packageName: String,
    val icon: ImageBitmap?
)

data class QuickApp(
    val label: String,
    val packageName: String,
    val accentColor: Color
)

class MainActivity : ComponentActivity() {

    private var speechRecognizer: SpeechRecognizer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startKeepAliveService()

        setContent {
            AltoAiScreen(
                onDispatchTask = { command, targetPkg ->
                    dispatchTaskAndMinimize(command, targetPkg)
                },
                onStartVoice = { onResult, onStateChange ->
                    startVoiceRecognition(onResult, onStateChange)
                }
            )
        }
    }

    private fun startKeepAliveService() {
        val intent = Intent(this, AltoForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun dispatchTaskAndMinimize(command: String, targetPackage: String?) {
        if (command.isBlank()) return

        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        val overlayIntent = Intent(this, FloatingControlService::class.java).apply {
            action = FloatingControlService.ACTION_START_TASK
            putExtra(FloatingControlService.EXTRA_COMMAND, command)
            putExtra(FloatingControlService.EXTRA_TARGET_PACKAGE, targetPackage)
        }
        startService(overlayIntent)
        moveTaskToBack(true)
    }

    private fun startVoiceRecognition(
        onResult: (String) -> Unit,
        onListeningChange: (Boolean) -> Unit
    ) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onListeningChange(false)
            return
        }

        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = onListeningChange(true)
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() = onListeningChange(false)
                override fun onError(error: Int) = onListeningChange(false)
                override fun onResults(results: Bundle?) {
                    onListeningChange(false)
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    matches?.firstOrNull()?.let(onResult)
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak your command to ALTO AI...")
        }
        speechRecognizer?.startListening(intent)
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        super.onDestroy()
    }
}

private val BgDark = Color(0xFF0A0E1A)
private val GlassSurface = Color(0x33161E35)
private val NeonCyan = Color(0xFF00F0FF)
private val NeonMagenta = Color(0xFFD946EF)
private val TextPrimary = Color(0xFFF8FAFC)
private val TextMuted = Color(0xFF94A3B8)

@Composable
fun AltoAiScreen(
    onDispatchTask: (String, String?) -> Unit,
    onStartVoice: ((String) -> Unit, (Boolean) -> Unit) -> Unit
) {
    val context = LocalContext.current

    var searchQuery by remember { mutableStateOf("") }
    var promptText by remember { mutableStateOf("") }
    var selectedPackage by remember { mutableStateOf<String?>(null) }
    var isListening by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<InstalledApp>>(emptyList()) }

    val agentState by AltoBrainEngine.agentState.collectAsState()

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    LaunchedEffect(Unit) {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())

        installedApps = withContext(Dispatchers.IO) {
            loadInstalledApps(context)
        }
    }

    val filteredApps = remember(searchQuery, installedApps) {
        if (searchQuery.isBlank()) emptyList()
        else installedApps.filter { it.name.contains(searchQuery, ignoreCase = true) }.take(8)
    }

    val quickApps = remember {
        listOf(
            QuickApp("YouTube", "com.google.android.youtube", Color(0xFFFF0033)),
            QuickApp("WhatsApp", "com.whatsapp", Color(0xFF25D366)),
            QuickApp("Google", "com.google.android.googlequicksearchbox", NeonCyan),
            QuickApp("Spotify", "com.spotify.music", Color(0xFF1DB954)),
            QuickApp("Instagram", "com.instagram.android", NeonMagenta),
            QuickApp("ChatGPT", "com.openai.chatgpt", Color(0xFF10A37F))
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Box(
            modifier = Modifier
                .size(280.dp)
                .offset(x = (-60).dp, y = 120.dp)
                .blur(100.dp)
                .background(NeonCyan.copy(alpha = 0.12f), CircleShape)
        )
        Box(
            modifier = Modifier
                .size(260.dp)
                .align(Alignment.BottomEnd)
                .offset(x = 60.dp, y = (-80).dp)
                .blur(100.dp)
                .background(NeonMagenta.copy(alpha = 0.14f), CircleShape)
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { showSettings = true },
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(GlassSurface)
                        .border(1.dp, NeonCyan.copy(alpha = 0.35f), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Settings",
                        tint = NeonCyan
                    )
                }

                Surface(
                    shape = RoundedCornerShape(50),
                    color = GlassSurface,
                    border = BorderStroke(1.dp, NeonMagenta.copy(alpha = 0.4f))
                ) {
                    Text(
                        text = if (AltoAccessibilityService.instance != null) "ENGINE READY" else "SETUP NEEDED",
                        color = if (AltoAccessibilityService.instance != null) NeonCyan else NeonMagenta,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            GlassSearchCapsule(
                query = searchQuery,
                onQueryChange = { searchQuery = it }
            )

            if (filteredApps.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 180.dp)
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xEE11182C))
                        .border(1.dp, NeonCyan.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
                ) {
                    items(filteredApps) { app ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedPackage = app.packageName
                                    searchQuery = ""
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            app.icon?.let {
                                Image(bitmap = it, contentDescription = app.name, modifier = Modifier.size(28.dp))
                                Spacer(modifier = Modifier.width(12.dp))
                            }
                            Text(text = app.name, color = TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            Text(text = "Select", color = NeonCyan, fontSize = 12.sp)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(quickApps) { app ->
                    val isSelected = selectedPackage == app.packageName
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(64.dp)
                            .clickable {
                                selectedPackage = if (isSelected) null else app.packageName
                            }
                    ) {
                        Box(
                            modifier = Modifier
                                .size(54.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(
                                    if (isSelected) app.accentColor.copy(alpha = 0.25f) else GlassSurface
                                )
                                .border(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    brush = Brush.linearGradient(
                                        listOf(
                                            if (isSelected) NeonCyan else app.accentColor.copy(alpha = 0.5f),
                                            NeonMagenta.copy(alpha = 0.4f)
                                        )
                                    ),
                                    shape = RoundedCornerShape(16.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = app.label.take(2).uppercase(),
                                color = TextPrimary,
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = app.label,
                            color = if (isSelected) NeonCyan else TextMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = getTimeGreeting(),
                        color = TextMuted,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    CyberneticOrb(
                        isListening = isListening,
                        isExecuting = agentState.isRunning
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    if (selectedPackage != null) {
                        Text(
                            text = "Target: $selectedPackage",
                            color = NeonCyan,
                            fontSize = 12.sp
                        )
                    }
                }
            }

            GlassBottomActionBar(
                value = promptText,
                onValueChange = { promptText = it },
                isListening = isListening,
                onMicClick = {
                    onStartVoice(
                        { spokenText ->
                            promptText = spokenText
                            onDispatchTask(spokenText, selectedPackage)
                        },
                        { listening -> isListening = listening }
                    )
                },
                onSendClick = {
                    val cmd = promptText.trim()
                    if (cmd.isNotEmpty()) {
                        promptText = ""
                        onDispatchTask(cmd, selectedPackage)
                    }
                }
            )
        }

        if (showSettings) {
            AltoSettingsDialog(
                context = context,
                onDismiss = { showSettings = false }
            )
        }
    }
}

@Composable
private fun GlassSearchCapsule(query: String, onQueryChange: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(50))
            .background(GlassSurface)
            .border(
                1.dp,
                Brush.horizontalGradient(listOf(NeonCyan.copy(alpha = 0.6f), NeonMagenta.copy(alpha = 0.5f))),
                RoundedCornerShape(50)
            )
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, tint = NeonCyan, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.width(10.dp))
        Box(modifier = Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text("Search App", color = TextMuted, fontSize = 14.sp)
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = TextStyle(color = TextPrimary, fontSize = 14.sp),
                cursorBrush = SolidColor(NeonCyan),
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(24.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Clear", tint = TextMuted, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun CyberneticOrb(isListening: Boolean, isExecuting: Boolean) {
    val infiniteTransition = rememberInfiniteTransition(label = "orb")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.92f,
        targetValue = if (isListening || isExecuting) 1.15f else 1.04f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isListening) 600 else 1800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )
    val rotation by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(8000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "rotation"
    )

    Box(modifier = Modifier.size(230.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val baseRadius = (size.minDimension / 2.6f) * pulse

            drawCircle(
                brush = Brush.radialGradient(
                    co
