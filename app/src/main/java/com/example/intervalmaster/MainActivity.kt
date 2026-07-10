package com.example.intervalmaster

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.view.WindowManager
import java.util.Locale
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Crafted on 2 July 2026

enum class Phase { IDLE, WARM_UP, INTERVAL, REST, COOL_DOWN, FINISHED }

data class TimerState(
    val phase: Phase = Phase.IDLE,
    val timeLeftSeconds: Int = 0,
    val currentRep: Int = 0,
    val totalReps: Int = 0,
    val isRunning: Boolean = false,
)

// The brain that connects the Service and the UI
object TimerManager {
    private val _state = MutableStateFlow(TimerState())
    val state: StateFlow<TimerState> = _state.asStateFlow()

    const val APP_VERSION = "1.0.2"

    private const val PREFS_NAME = "IntervalMasterPrefs"
    private const val KEY_BELL_PATH = "customBellPath"
    private const val KEY_FANFARE_PATH = "customFanfarePath"

    // Configuration saved when starting
    var warmUpSecs = 0
    var intervalSecs = 0
    var restSecs = 0
    var coolDownSecs = 0

    // Custom sound paths
    var customBellPath: String? = null
    var customFanfarePath: String? = null

    fun loadSettings(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        customBellPath = prefs.getString(KEY_BELL_PATH, null)
        customFanfarePath = prefs.getString(KEY_FANFARE_PATH, null)
    }

    private fun saveSettings(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString(KEY_BELL_PATH, customBellPath)
            putString(KEY_FANFARE_PATH, customFanfarePath)
            apply()
        }
    }

    fun setBellPath(context: Context, path: String?) {
        customBellPath = path
        saveSettings(context)
    }

    fun setFanfarePath(context: Context, path: String?) {
        customFanfarePath = path
        saveSettings(context)
    }

    fun updateState(newState: TimerState) { _state.value = newState }

    fun transitionToNextPhase(state: TimerState): TimerState {
        return when (state.phase) {
            Phase.WARM_UP -> state.copy(phase = Phase.INTERVAL, timeLeftSeconds = intervalSecs)
            Phase.INTERVAL -> {
                if (state.currentRep < state.totalReps) {
                    state.copy(phase = Phase.REST, timeLeftSeconds = restSecs)
                } else {
                    state.copy(phase = Phase.COOL_DOWN, timeLeftSeconds = coolDownSecs)
                }
            }
            Phase.REST -> state.copy(
                phase = Phase.INTERVAL,
                timeLeftSeconds = intervalSecs,
                currentRep = state.currentRep + 1
            )
            Phase.COOL_DOWN -> state.copy(phase = Phase.FINISHED, isRunning = false, timeLeftSeconds = 0)
            else -> state
        }
    }
}

class IntervalService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var serviceScope = CoroutineScope(Dispatchers.Default + Job())
    private var grindingJob: Job? = null
    private val channelId = "interval_channel"
    private val toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
    private var mediaPlayer: MediaPlayer? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        // Grab a WakeLock to keep the CPU pumping
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntervalTimer::RowingWakeLock")
        wakeLock?.acquire(1000 * 60 * 120L) // 2 hours max just in case
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Interval Master")
            .setContentText("Keeping the rhythm going...")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        startGrinding()

        return START_STICKY
    }

    private fun startGrinding() {
        grindingJob?.cancel()
        grindingJob = serviceScope.launch {
            var currentState = TimerManager.state.value

            // Initial transition from IDLE
            if (currentState.phase == Phase.IDLE) {
                currentState = currentState.copy(
                    phase = Phase.WARM_UP,
                    timeLeftSeconds = TimerManager.warmUpSecs,
                    isRunning = true,
                    currentRep = 1
                )
            }

            // Skip zero-second phases at start
            while (currentState.timeLeftSeconds <= 0 && currentState.phase != Phase.FINISHED) {
                currentState = TimerManager.transitionToNextPhase(currentState)
            }

            while ((isActive && currentState.isRunning) && (currentState.phase != Phase.FINISHED)) {
                TimerManager.updateState(currentState)
                delay(1.seconds)

                currentState = currentState.copy(timeLeftSeconds = currentState.timeLeftSeconds - 1)

                // If time is up, transition until we find a phase with time or we finish
                while (currentState.timeLeftSeconds <= 0 && currentState.phase != Phase.FINISHED) {
                    playPhaseTone(currentState.phase)
                    currentState = TimerManager.transitionToNextPhase(currentState)
                }
            }
            TimerManager.updateState(currentState)
            if (currentState.phase == Phase.FINISHED) {
                if (TimerManager.customFanfarePath != null) {
                    playCustomSound(TimerManager.customFanfarePath!!)
                    delay(3.seconds) // Give it some time to play
                } else {
                    // Trumpet Fanfare (approximated)
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_LOW_L, 250)
                    delay(300.milliseconds)
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_MED_L, 250)
                    delay(300.milliseconds)
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 250)
                    delay(300.milliseconds)
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_MED_L, 250)
                    delay(300.milliseconds)
                    toneGenerator.startTone(ToneGenerator.TONE_CDMA_HIGH_L, 600)
                    delay(800.milliseconds)
                }
                stopSelf()
            }
        }
    }

    private fun playPhaseTone(completedPhase: Phase) {
        if (completedPhase != Phase.IDLE && completedPhase != Phase.FINISHED) {
            if (TimerManager.customBellPath != null) {
                playCustomSound(TimerManager.customBellPath!!)
            } else {
                // Bell sound (approximated)
                toneGenerator.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 300)
            }
        }
    }

    private fun playCustomSound(path: String) {
        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setDataSource(path)
                prepare()
                start()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        toneGenerator.release()
        mediaPlayer?.release()
        TimerManager.updateState(TimerManager.state.value.copy(isRunning = false, phase = Phase.IDLE))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(channelId, "Workout Timer", NotificationManager.IMPORTANCE_LOW)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }
}

class MainActivity : ComponentActivity() {

    // Ask for permission so Android doesn't get frightfully upset
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TimerManager.loadSettings(this)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    IntervalTimerScreen(
                        onStart = { startService(Intent(this, IntervalService::class.java)) },
                        onStop = {
                            val intent = Intent(this, IntervalService::class.java).apply { action = "STOP" }
                            startService(intent)
                        }
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IntervalTimerScreen(onStart: () -> Unit, onStop: () -> Unit) {
    val timerState by TimerManager.state.collectAsState()

    var warmUpMin by remember { mutableStateOf("5") }
    var warmUpSec by remember { mutableStateOf("0") }
    var intervalMin by remember { mutableStateOf("3") }
    var intervalSec by remember { mutableStateOf("0") }
    var restMin by remember { mutableStateOf("1") }
    var restSec by remember { mutableStateOf("0") }
    var coolDownMin by remember { mutableStateOf("5") }
    var coolDownSec by remember { mutableStateOf("0") }
    var repsInput by remember { mutableStateOf("4") }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    val bellPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { saveCustomSound(context, it, "custom_bell.mp3") { path -> TimerManager.setBellPath(context, path) } }
    }

    val fanfarePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { saveCustomSound(context, it, "custom_fanfare.mp3") { path -> TimerManager.setFanfarePath(context, path) } }
    }

    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            title = { Text("About App") },
            text = {
                Column {
                    Text("Interval Training Master")
                    Text("Version: ${TimerManager.APP_VERSION}")
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("App Vibe coded with Gemini by SnugglySocks")
                }
            },
            confirmButton = {
                TextButton(onClick = { showAboutDialog = false }) {
                    Text("OK")
                }
            }
        )
    }

    if (showSettingsDialog) {
        AlertDialog(
            onDismissRequest = { showSettingsDialog = false },
            title = { Text("Settings") },
            text = {
                Column {
                    Button(onClick = { bellPicker.launch("audio/*") }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (TimerManager.customBellPath == null) "Select Interval Sound" else "Change Interval Sound")
                    }
                    Text(
                        text = "Selected: ${if (TimerManager.customBellPath != null) File(TimerManager.customBellPath!!).name else "Default Annoying Bell"}",
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                    )
                    if (TimerManager.customBellPath != null) {
                        TextButton(onClick = { TimerManager.setBellPath(context, null) }) { Text("Reset to Default") }
                    }
                    
                    Spacer(modifier = Modifier.height(12.dp))
                    
                    Button(onClick = { fanfarePicker.launch("audio/*") }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (TimerManager.customFanfarePath == null) "Select Fanfare Sound" else "Change Fanfare Sound")
                    }
                    Text(
                        text = "Selected: ${if (TimerManager.customFanfarePath != null) File(TimerManager.customFanfarePath!!).name else "Default Grating Fanfare"}",
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                    )
                    if (TimerManager.customFanfarePath != null) {
                        TextButton(onClick = { TimerManager.setFanfarePath(context, null) }) { Text("Reset to Default") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettingsDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (!timerState.isRunning && timerState.phase == Phase.IDLE) {
            Text(
                text = "INTERVAL MASTER",
                color = Color.Red,
                fontSize = 42.sp,
                fontStyle = FontStyle.Italic,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            Text("Set Your Limits", fontSize = 28.sp, modifier = Modifier.padding(bottom = 12.dp))

            if (isLandscape) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        MinSecRow("Warm-up", warmUpMin, { warmUpMin = it }, warmUpSec, { warmUpSec = it })
                        MinSecRow("Interval", intervalMin, { intervalMin = it }, intervalSec, { intervalSec = it })
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        MinSecRow("Rest", restMin, { restMin = it }, restSec, { restSec = it })
                        MinSecRow("Cool-down", coolDownMin, { coolDownMin = it }, coolDownSec, { coolDownSec = it })
                    }
                }
            } else {
                MinSecRow("Warm-up", warmUpMin, { warmUpMin = it }, warmUpSec, { warmUpSec = it })
                MinSecRow("Interval", intervalMin, { intervalMin = it }, intervalSec, { intervalSec = it })
                MinSecRow("Rest", restMin, { restMin = it }, restSec, { restSec = it })
                MinSecRow("Cool-down", coolDownMin, { coolDownMin = it }, coolDownSec, { coolDownSec = it })
            }
            
            OutlinedTextField(
                value = repsInput,
                onValueChange = { if (it.isEmpty() || it.matches(Regex("""^\d+$"""))) repsInput = it },
                label = { Text("Repetitions") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = {
                    val wMin = warmUpMin.toIntOrNull() ?: 0
                    val wSec = warmUpSec.toIntOrNull() ?: 0
                    val iMin = intervalMin.toIntOrNull() ?: 0
                    val iSec = intervalSec.toIntOrNull() ?: 0
                    val rMin = restMin.toIntOrNull() ?: 0
                    val rSec = restSec.toIntOrNull() ?: 0
                    val cMin = coolDownMin.toIntOrNull() ?: 0
                    val cSec = coolDownSec.toIntOrNull() ?: 0

                    TimerManager.warmUpSecs = (wMin * 60) + wSec
                    TimerManager.intervalSecs = (iMin * 60) + iSec
                    TimerManager.restSecs = (rMin * 60) + rSec
                    TimerManager.coolDownSecs = (cMin * 60) + cSec

                    TimerManager.updateState(TimerState(
                        phase = Phase.IDLE,
                        totalReps = repsInput.toIntOrNull() ?: 1
                    ))
                    onStart()
                },
                modifier = Modifier.fillMaxWidth().height(90.dp)
            ) {
                Text("Start Grinding", fontSize = 18.sp)
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { showSettingsDialog = true },
                modifier = Modifier.width(100.dp).height(45.dp)
            ) {
                Text("Settings")
            }

            TextButton(
                onClick = { showAboutDialog = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("About App")
            }

        } else {
            Text(
                text = timerState.phase.name.replace("_", " "),
                fontSize = 42.sp,
                color = MaterialTheme.colorScheme.primary
            )

            if (timerState.phase == Phase.INTERVAL || timerState.phase == Phase.REST) {
                Text("Rep: ${timerState.currentRep} / ${timerState.totalReps}", fontSize = 20.sp)
            }

            Spacer(modifier = Modifier.height(24.dp))

            val minutes = timerState.timeLeftSeconds / 60
            val seconds = timerState.timeLeftSeconds % 60
            Text(
                text = String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds),
                fontSize = 64.sp
            )

            Spacer(modifier = Modifier.height(32.dp))

            Button(
                onClick = onStop,
                modifier = Modifier.fillMaxWidth().height(180.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                Text("Stop & Recover", fontSize = 24.sp)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MinSecRow(
    label: String,
    minVal: String,
    onMinChange: (String) -> Unit,
    secVal: String,
    onSecChange: (String) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f))
        OutlinedTextField(
            value = minVal,
            onValueChange = { if (it.isEmpty() || it.matches(Regex("""^\d+$"""))) onMinChange(it) },
            label = { Text("Min") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(80.dp),
            singleLine = true
        )
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedTextField(
            value = secVal,
            onValueChange = { 
                if (it.isEmpty() || it.matches(Regex("""^\d+$"""))) {
                    val value = it.toIntOrNull() ?: 0
                    if (value < 60) onSecChange(it)
                }
            },
            label = { Text("Sec") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(80.dp),
            singleLine = true
        )
    }
}

private fun saveCustomSound(context: Context, uri: Uri, fileName: String, onSaved: (String) -> Unit) {
    try {
        val inputStream = context.contentResolver.openInputStream(uri)
        val file = File(context.filesDir, fileName)
        val outputStream = FileOutputStream(file)
        inputStream?.use { input ->
            outputStream.use { output ->
                input.copyTo(output)
            }
        }
        onSaved(file.absolutePath)
    } catch (e: Exception) {
        e.printStackTrace()
    }
}
