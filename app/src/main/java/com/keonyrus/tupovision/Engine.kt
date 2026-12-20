package com.keonyrus.tupovision

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.selectors.DeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

const val DEFAULT_MODEL = "gpt-6.1-sol"
const val DEFAULT_MUSE_MODEL = "muse-spark-1.3"

/** Shown until the account's own list is read from the API. */
val FALLBACK_MODELS: List<String> = listOf("gpt-6.1-sol", "gpt-6-sol", "gpt-6-luna")
val MUSE_FALLBACK_MODELS: List<String> =
    listOf("muse-spark-1.3", "muse-spark-1.3-contributor", "muse-wonder", "muse-ember-1.1")

enum class Phase(val label: String) {
  IDLE("Остановлено"),
  CONNECTING("Подключение"),
  LISTENING("Слушаю"),
  THINKING("Думаю"),
  SPEAKING("Говорю"),
  PAUSED("Пауза"),
}

enum class AssistantBackend(val id: String, val label: String) {
  CHATGPT_PLAN("chatgpt", "ChatGPT (подписка)"),
  GEMINI_LIVE("gemini", "Gemini Live (живой)"),
  MUSE_AI("muse", "Muse AI (Meta API)");

  companion object {
    fun fromId(id: String?): AssistantBackend =
        entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: CHATGPT_PLAN
  }
}

enum class AssistantMode(val id: String, val label: String, val silenceMs: Long) {
  NORMAL("normal", "Обычный", 900L),
  TRANSLATOR("translator", "Переводчик", 1200L),
  DICTATION("dictation", "Диктофон", 3200L);

  companion object {
    fun fromId(id: String?): AssistantMode =
        entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: NORMAL
  }
}

data class UiState(
    val metaInstalled: Boolean = false,
    val permissionsGranted: Boolean = false,
    val registration: String = "—",
    val registered: Boolean = false,
    val deviceCount: Int = 0,
    val hasActiveDevice: Boolean = false,
    val signedIn: Boolean = false,
    val loginInProgress: Boolean = false,
    val running: Boolean = false,
    val phase: Phase = Phase.IDLE,
    val sessionState: String = "—",
    val streamState: String = "—",
    val frameInfo: String = "—",
    val partial: String = "",
    val question: String = "",
    val answer: String = "",
    val latencyMs: Long? = null,
    val frame: Bitmap? = null,
    val error: String? = null,
    val model: String = DEFAULT_MODEL,
    val models: List<String> = FALLBACK_MODELS,
    val glassesMic: Boolean = true,
    val photoMode: Boolean = false,
    val wakeWord: String = "",
    val language: String = "ru-RU",
    val backend: AssistantBackend = AssistantBackend.CHATGPT_PLAN,
    val geminiKeySet: Boolean = false,
    val museKeySet: Boolean = false,
    val museEndpoint: String = Responses.MUSE_RESPONSES_URL,
    val museModel: String = DEFAULT_MUSE_MODEL,
    val museModels: List<String> = MUSE_FALLBACK_MODELS,
    val bargeIn: Boolean = true,
    val mode: AssistantMode = AssistantMode.NORMAL,
    val cameraAutoSleep: Boolean = true,
    val cameraIdle: Boolean = false,
    val cameraPaused: Boolean = false,
    val videoQuality: VideoStreamResolution = VideoStreamResolution.HIGH,
    val videoFps: Int = 15,
    val videoFormat: VideoFormatOption = VideoFormatOption.MP4_H264,
    val recordingDurationSec: Int = 60,
    val ttsSpeed: Float = 1.1f,
    val recording: Boolean = false,
    val recordingElapsedSec: Int = 0,
    val lastMediaNotice: String = "",
    val mcpUrl: String = "",
    val mcpTokenSet: Boolean = false,
    val mcpTools: List<McpToolDef> = emptyList(),
    val mcpBusy: Boolean = false,
    val mcpStatus: String = "",
    /** A gesture on the glasses starts and stops the conversation. Not kept across restarts. */
    val standby: Boolean = false,
    val standbyAudio: String = "",
    /** Whether the user has granted the access needed to watch other apps' media sessions. */
    val mediaAccess: Boolean = false,
    val triggerPackage: String = MediaWatch.DEFAULT_TRIGGER,
    val log: List<String> = emptyList(),
) {
  val liveMode: Boolean
    get() = backend == AssistantBackend.GEMINI_LIVE
}

/**
 * The whole assistant: glasses session and camera, the listen → ask → speak loop, and the state the
 * screen shows. It outlives the activity so the conversation continues with the screen off.
 * Everything here runs on the main thread unless a block says otherwise.
 */
object Engine {
  private const val TAG = "TupoVision"
  private const val PREFS = "settings"
  private const val META_AI_PACKAGE = "com.facebook.stella"
  private const val MAX_HISTORY = 12
  private const val MAX_LOG = 200
  private const val MAX_TOOL_ROUNDS = 4
  private const val PHOTO_TIMEOUT_MS = 3000L
  private const val STREAM_WAIT_MS = 10_000L
  private const val GEMINI_KEY = "gemini_api_key"
  private const val MUSE_KEY = "muse_api_key"
  private const val MCP_TOKEN_KEY = "mcp_auth_token"
  private const val HISTORY_FILE = "history.json"
  // Lighter than the per-question frame: one of these goes up every second.
  private const val LIVE_JPEG_QUALITY = 65

  val REQUIRED_PERMISSIONS: Array<String> =
      arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.RECORD_AUDIO)

  private lateinit var app: Application
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state.asStateFlow()

  private val logLines = ArrayDeque<String>()
  private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

  // Glasses
  private var wearablesReady = false
  private val selector: DeviceSelector by lazy { AutoDeviceSelector() }
  private var session: DeviceSession? = null
  private var camera: Camera? = null
  private var stream: Stream? = null
  private val sessionJobs = ArrayList<Job>()
  private var sessionStarted = false
  private var streaming = false
  private var serviceStarted = false
  @Volatile private var recorder: VideoRecorder? = null

  // Voice
  private var stt: Stt? = null
  private var tts: Tts? = null
  private var voiceActive = false
  private var turnJob: Job? = null
  private var errorStreak = 0
  private val history = ArrayDeque<Turn>()

  // Live voice
  private var live: GeminiLive? = null
  private var liveHandle: String? = null
  // 0: full setup resuming the last session, 1: full setup from scratch, 2: bare minimum.
  private var liveAttempt = 0
  private var liveDrops = 0
  private var liveTurnDone = true

  // ---- setup ----

  fun attach(application: Application) {
    app = application
    val prefs = prefs()
    val savedUrl = prefs.getString("mcp_url", "") ?: ""
    val savedBackend = prefs.getString("assistant_backend", null)
    val initialBackend =
        if (savedBackend != null) AssistantBackend.fromId(savedBackend)
        else if (prefs.getBoolean("live_mode", false)) AssistantBackend.GEMINI_LIVE
        else AssistantBackend.CHATGPT_PLAN
    loadHistory()
    update {
      it.copy(
          signedIn = ChatGptAuth.isSignedIn(app),
          model = prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL,
          glassesMic = prefs.getBoolean("glasses_mic", true),
          photoMode = prefs.getBoolean("photo_mode", false),
          wakeWord = prefs.getString("wake_word", "") ?: "",
          language = prefs.getString("language", null) ?: "ru-RU",
          backend = initialBackend,
          geminiKeySet = SecureStore.get(app, GEMINI_KEY) != null,
          museKeySet = SecureStore.get(app, MUSE_KEY) != null,
          museEndpoint = prefs.getString("muse_endpoint", null) ?: Responses.MUSE_RESPONSES_URL,
          museModel = prefs.getString("muse_model", null) ?: DEFAULT_MUSE_MODEL,
          bargeIn = prefs.getBoolean("barge_in", true),
          mode = AssistantMode.fromId(prefs.getString("assistant_mode", null)),
          cameraAutoSleep = prefs.getBoolean("camera_auto_sleep", true),
          videoQuality = VideoStreamResolution.fromId(prefs.getString("video_quality", null)),
          videoFps = prefs.getInt("video_fps", 15).coerceIn(7, 30),
          videoFormat = VideoFormatOption.fromId(prefs.getString("video_format", null)),
          recordingDurationSec = prefs.getInt("recording_duration_sec", 60),
          ttsSpeed = prefs.getFloat("tts_speed", 1.1f).coerceIn(0.6f, 1.8f),
          mcpUrl = savedUrl,
          mcpTokenSet = SecureStore.get(app, MCP_TOKEN_KEY) != null,
          triggerPackage =
              prefs.getString("trigger_package", null) ?: MediaWatch.DEFAULT_TRIGGER,
          question = history.lastOrNull()?.question.orEmpty(),
          answer = history.lastOrNull()?.answer.orEmpty(),
      )
    }
    refreshEnvironment()
    if (_state.value.signedIn) refreshModels()
    if (savedUrl.isNotBlank()) refreshMcpTools(silent = true)
  }

  /** Re-reads what can change while the app is in the background: installs and permissions. */
  fun refreshEnvironment() {
    val metaInstalled =
        runCatching { app.packageManager.getPackageInfo(META_AI_PACKAGE, 0) }.isSuccess
    val granted =
        REQUIRED_PERMISSIONS.all {
          app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    update {
      it.copy(
          metaInstalled = metaInstalled,
          permissionsGranted = granted,
          mediaAccess = MediaWatch.hasAccess(app),
      )
    }
    if (granted) ensureWearables()
  }

  /** The SDK may only be touched after Bluetooth permission is granted. */
  private fun ensureWearables() {
    if (wearablesReady) return
    wearablesReady = true
    Wearables.initialize(app).onFailure { error, _ ->
      log("Glasses SDK failed to start: ${error.description}")
    }
    scope.launch {
      Wearables.registrationState.collect { value ->
        update {
          it.copy(
              registration = value.toString(),
              registered = value == RegistrationState.REGISTERED,
          )
        }
      }
    }
    scope.launch {
      Wearables.devices.collect { devices -> update { it.copy(deviceCount = devices.size) } }
    }
    scope.launch {
      selector.activeDeviceFlow().collect { device ->
        update { it.copy(hasActiveDevice = device != null) }
      }
    }
  }

  fun register(activity: Activity) {
    if (!wearablesReady) {
      fail("Grant the Bluetooth and microphone permissions first")
      return
    }
    Wearables.startRegistration(activity)
  }

  fun unregister(activity: Activity) {
    if (wearablesReady) Wearables.startUnregistration(activity)
  }

  // ---- ChatGPT ----

  private var loginJob: Job? = null

  /** A second call while a sign-in is pending drops it and starts a fresh one. */
  fun signIn(activity: Activity) {
    loginJob?.cancel()
    update { it.copy(loginInProgress = true, error = null) }
    val job =
        scope.launch(start = CoroutineStart.LAZY) {
          try {
            ChatGptAuth.login(
                context = app,
                openBrowser = { url -> openInBrowser(activity, url) },
                onCodeReceived = { bringToFront() },
                log = { message -> log(message) },
            )
            update { it.copy(signedIn = true) }
            log("ChatGPT connected")
            bringToFront()
            refreshModels()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            val offline = e is java.net.UnknownHostException || e is java.net.ConnectException
            if (offline) {
              // Measured before returning to the screen, so it shows what the app saw.
              log("Network as the app sees it: " + NetDiag.report(app))
              fail(
                  "ChatGPT sign-in: the browser signed in, but the app itself could not reach " +
                      "auth.openai.com. Details are in the log below.",
              )
            } else {
              fail("ChatGPT sign-in: ${e.message}")
            }
            bringToFront()
          } finally {
            if (loginJob === coroutineContext[Job]) update { it.copy(loginInProgress = false) }
          }
        }
    loginJob = job
    job.start()
  }

  fun signOut() {
    if (_state.value.running) stop()
    ChatGptAuth.signOut(app)
    update { it.copy(signedIn = false) }
    log("Signed out of ChatGPT. You can also revoke the app in ChatGPT settings.")
  }

  private fun openInBrowser(activity: Activity, url: Uri) {
    try {
      CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(activity, url)
    } catch (e: Exception) {
      activity.startActivity(Intent(Intent.ACTION_VIEW, url))
    }
  }

  /** Closes the sign-in tab by returning to the app's own screen. */
  private fun bringToFront() {
    runCatching {
      app.startActivity(
          Intent(app, MainActivity::class.java)
              .addFlags(
                  Intent.FLAG_ACTIVITY_NEW_TASK or
                      Intent.FLAG_ACTIVITY_CLEAR_TOP or
                      Intent.FLAG_ACTIVITY_SINGLE_TOP,
              ),
      )
    }
  }

  private fun refreshModels() {
    scope.launch {
      try {
        val token = ChatGptAuth.accessToken(app)
        val ids = Responses.listModels(token).filter { it.startsWith("gpt") }
        if (ids.isNotEmpty()) {
          update { state ->
            state.copy(
                models = ids,
                model = if (state.model in ids) state.model else pickDefault(ids),
            )
          }
          log("Models available on your plan: ${ids.size}")
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        log("Could not load the model list: ${e.message}")
      }
    }
  }

  private fun pickDefault(ids: List<String>): String =
      ids.firstOrNull { it == DEFAULT_MODEL } ?: ids.firstOrNull { "sol" in it } ?: ids.first()

  // ---- settings ----

  fun setModel(value: String) {
    update { it.copy(model = value) }
    prefs().edit().putString("model", value).apply()
  }

  fun setGlassesMic(value: Boolean) {
    update { it.copy(glassesMic = value) }
    prefs().edit().putBoolean("glasses_mic", value).apply()
  }

  fun setPhotoMode(value: Boolean) {
    update { it.copy(photoMode = value) }
    prefs().edit().putBoolean("photo_mode", value).apply()
  }

  fun setWakeWord(value: String) {
    update { it.copy(wakeWord = value) }
    prefs().edit().putString("wake_word", value).apply()
  }

  fun setLanguage(value: String) {
    update { it.copy(language = value) }
    prefs().edit().putString("language", value).apply()
  }

  fun setBackend(value: AssistantBackend) {
    update { it.copy(backend = value) }
    prefs().edit()
        .putString("assistant_backend", value.id)
        .putBoolean("live_mode", value == AssistantBackend.GEMINI_LIVE)
        .apply()
    log("Ассистент: ${value.label}")
  }

  fun setBargeIn(value: Boolean) {
    update { it.copy(bargeIn = value) }
    prefs().edit().putBoolean("barge_in", value).apply()
  }

  /** The key stays on this phone, encrypted; it is only ever sent to Google. */
  fun setGeminiKey(value: String) {
    val key = value.trim()
    if (key.isEmpty()) return
    SecureStore.put(app, GEMINI_KEY, key)
    update { it.copy(geminiKeySet = true) }
    setBackend(AssistantBackend.GEMINI_LIVE)
    log("Ключ Gemini сохранён")
  }

  fun clearGeminiKey() {
    if (_state.value.running && _state.value.liveMode) stop()
    SecureStore.put(app, GEMINI_KEY, null)
    update { it.copy(geminiKeySet = false) }
    if (_state.value.backend == AssistantBackend.GEMINI_LIVE) {
      setBackend(AssistantBackend.CHATGPT_PLAN)
    }
    log("Ключ Gemini удалён")
  }

  /** Ключ Meta Model API (dev.meta.ai) или совместимого Responses API. */
  fun setMuseKey(value: String) {
    val key = value.trim()
    if (key.isEmpty()) return
    SecureStore.put(app, MUSE_KEY, key)
    update { it.copy(museKeySet = true) }
    setBackend(AssistantBackend.MUSE_AI)
    log("Ключ Muse AI сохранён")
    refreshMuseModels()
  }

  fun clearMuseKey() {
    if (_state.value.running && _state.value.backend == AssistantBackend.MUSE_AI) stop()
    SecureStore.put(app, MUSE_KEY, null)
    update { it.copy(museKeySet = false) }
    if (_state.value.backend == AssistantBackend.MUSE_AI) {
      setBackend(AssistantBackend.CHATGPT_PLAN)
    }
    log("Ключ Muse AI удалён")
  }

  fun setMuseModel(value: String) {
    val model = value.trim().ifEmpty { DEFAULT_MUSE_MODEL }
    update { it.copy(museModel = model) }
    prefs().edit().putString("muse_model", model).apply()
  }

  fun setMuseEndpoint(value: String) {
    val url = value.trim().ifEmpty { Responses.MUSE_RESPONSES_URL }
    update { it.copy(museEndpoint = url) }
    prefs().edit().putString("muse_endpoint", url).apply()
  }

  fun refreshMuseModels() {
    val key = SecureStore.get(app, MUSE_KEY) ?: return
    val endpoint = _state.value.museEndpoint.trim()
    val modelsUrl =
        if (endpoint.endsWith("/responses")) endpoint.removeSuffix("/responses") + "/models"
        else Responses.MUSE_MODELS_URL
    scope.launch {
      try {
        val ids = Responses.listModels(key, modelsUrl)
        if (ids.isNotEmpty()) {
          update { s ->
            val merged = (MUSE_FALLBACK_MODELS + ids).distinct()
            s.copy(museModels = merged)
          }
        }
      } catch (_: Exception) {
        // Fallback list stays usable if /models is disabled on a custom endpoint.
      }
    }
  }

  fun setMode(value: AssistantMode) {
    update { it.copy(mode = value) }
    prefs().edit().putString("assistant_mode", value.id).apply()
    log("Режим: ${value.label}")
  }

  fun setCameraAutoSleep(value: Boolean) {
    update { it.copy(cameraAutoSleep = value, cameraIdle = false) }
    prefs().edit().putBoolean("camera_auto_sleep", value).apply()
  }

  fun setCameraPaused(value: Boolean) {
    update { it.copy(cameraPaused = value) }
    if (!value) live?.wakeCamera()
    log(if (value) "Видеопоток с камеры на паузе" else "Видеопоток с камеры возобновлён")
  }

  fun setVideoQuality(value: VideoStreamResolution) {
    update { it.copy(videoQuality = value) }
    prefs().edit().putString("video_quality", value.id).apply()
  }

  fun setVideoFps(fps: Int) {
    val clean = fps.coerceIn(7, 30)
    update { it.copy(videoFps = clean) }
    prefs().edit().putInt("video_fps", clean).apply()
  }

  fun setVideoFormat(value: VideoFormatOption) {
    update { it.copy(videoFormat = value) }
    prefs().edit().putString("video_format", value.id).apply()
  }

  fun setRecordingDurationSec(seconds: Int) {
    update { it.copy(recordingDurationSec = seconds.coerceAtLeast(0)) }
    prefs().edit().putInt("recording_duration_sec", seconds.coerceAtLeast(0)).apply()
  }

  fun setTtsSpeed(speed: Float) {
    val clean = speed.coerceIn(0.6f, 1.8f)
    update { it.copy(ttsSpeed = clean) }
    prefs().edit().putFloat("tts_speed", clean).apply()
  }

  fun clearHistory() {
    history.clear()
    runCatching { java.io.File(app.filesDir, HISTORY_FILE).delete() }
    update { it.copy(question = "", answer = "", partial = "", latencyMs = null) }
    log("История диалога очищена")
  }

  private fun saveHistory() {
    runCatching {
      val arr = JSONArray()
      for (t in history) {
        arr.put(JSONObject().put("q", t.question).put("a", t.answer))
      }
      java.io.File(app.filesDir, HISTORY_FILE).writeText(arr.toString())
    }
  }

  private fun loadHistory() {
    runCatching {
      val file = java.io.File(app.filesDir, HISTORY_FILE)
      if (!file.isFile) return
      val arr = JSONArray(file.readText())
      history.clear()
      for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val q = o.optString("q")
        val a = o.optString("a")
        if (q.isNotEmpty() || a.isNotEmpty()) history.addLast(Turn(q, a))
      }
      while (history.size > MAX_HISTORY) history.removeFirst()
    }
  }

  fun savePhotoToGalleryNow(onDone: ((Boolean) -> Unit)? = null) {
    if (!streaming) {
      update { it.copy(lastMediaNotice = "Камера не активна — запустите диалог") }
      onDone?.invoke(false)
      return
    }
    scope.launch {
      val jpeg = withContext(Dispatchers.Default) { acquireFrame() }
      if (jpeg == null) {
        update { it.copy(lastMediaNotice = "Не удалось получить кадр с очков") }
        onDone?.invoke(false)
        return@launch
      }
      val uri = withContext(Dispatchers.IO) { MediaGallery.savePhoto(app, jpeg) }
      val preview = withContext(Dispatchers.Default) { Frames.preview(jpeg) }
      if (uri != null) {
        update {
          it.copy(
              frame = preview,
              frameInfo = Frames.info,
              lastMediaNotice = "Фото сохранено в Pictures/TupoVision",
          )
        }
        log("Фото сохранено в галерею")
        onDone?.invoke(true)
      } else {
        update { it.copy(lastMediaNotice = "Ошибка сохранения фото") }
        onDone?.invoke(false)
      }
    }
  }

  fun startRecording(durationOverrideSec: Int? = null): Boolean {
    if (recorder != null) return true
    if (!streaming) {
      update { it.copy(lastMediaNotice = "Камера не активна — запустите диалог") }
      return false
    }
    val s = _state.value
    val maxSec = durationOverrideSec ?: s.recordingDurationSec
    val rec =
        VideoRecorder(
            context = app,
            targetFps = s.videoFps,
            formatOption = s.videoFormat,
            maxDurationSec = maxSec,
            onProgressSec = { sec ->
              scope.launch { update { it.copy(recordingElapsedSec = sec) } }
            },
            onFinished = { uri, err ->
              Frames.frameListener = null
              recorder = null
              scope.launch {
                val msg =
                    if (uri != null) "Видео сохранено в Movies/TupoVision (${s.videoFormat.label})"
                    else "Запись не сохранена: ${err ?: "ошибка"}"
                update {
                  it.copy(
                      recording = false,
                      recordingElapsedSec = 0,
                      lastMediaNotice = msg,
                  )
                }
                log(msg)
              }
            },
        )
    recorder = rec
    Frames.frameListener = { bytes, w, h -> rec.offer(bytes, w, h) }
    rec.start()
    update {
      it.copy(
          recording = true,
          recordingElapsedSec = 0,
          lastMediaNotice =
              if (maxSec > 0) "Идёт запись (${s.videoQuality.label}, ${s.videoFormat.label}, лимит ${maxSec}с)..."
              else "Идёт запись (${s.videoQuality.label}, ${s.videoFormat.label})...",
      )
    }
    log("Начата запись видео (${s.videoQuality.label}, ${s.videoFps} fps, ${s.videoFormat.label})")
    return true
  }

  fun stopRecording() {
    val rec = recorder ?: return
    Frames.frameListener = null
    rec.stop()
    log("Остановка записи видео...")
  }

  fun setMcpConfig(url: String, token: String) {
    val cleanUrl = url.trim()
    val cleanToken = token.trim()
    prefs().edit().putString("mcp_url", cleanUrl).apply()
    if (cleanToken.isNotEmpty()) {
      SecureStore.put(app, MCP_TOKEN_KEY, cleanToken)
    }
    update {
      it.copy(
          mcpUrl = cleanUrl,
          mcpTokenSet = SecureStore.get(app, MCP_TOKEN_KEY) != null,
          mcpStatus = if (cleanUrl.isEmpty()) "" else it.mcpStatus,
      )
    }
    if (cleanUrl.isEmpty()) {
      update { it.copy(mcpTools = emptyList(), mcpStatus = "MCP отключён") }
    } else {
      refreshMcpTools(silent = false)
    }
  }

  fun clearMcpConfig() {
    prefs().edit().remove("mcp_url").apply()
    SecureStore.put(app, MCP_TOKEN_KEY, null)
    update {
      it.copy(mcpUrl = "", mcpTokenSet = false, mcpTools = emptyList(), mcpStatus = "Настройки MCP очищены")
    }
    log("Настройки MCP очищены")
  }

  fun refreshMcpTools(silent: Boolean = false) {
    val url = _state.value.mcpUrl.trim()
    if (url.isEmpty()) {
      update { it.copy(mcpTools = emptyList(), mcpStatus = "Сначала введите URL MCP-сервера") }
      return
    }
    val token = SecureStore.get(app, MCP_TOKEN_KEY).orEmpty()
    update { it.copy(mcpBusy = true, mcpStatus = "Подключение...") }
    scope.launch {
      try {
        val loaded = McpClient.fetchTools(url, token)
        update {
          it.copy(
              mcpTools = loaded,
              mcpBusy = false,
              mcpStatus = "Подключено · инструментов: ${loaded.size}",
          )
        }
        log("MCP подключён: ${loaded.joinToString { t -> t.name }}")
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        update {
          it.copy(
              mcpBusy = false,
              mcpStatus = "Ошибка MCP: ${e.message}",
          )
        }
        if (!silent) log("Ошибка подключения MCP: ${e.message}")
      }
    }
  }

  fun setTriggerPackage(value: String) {
    update { it.copy(triggerPackage = value) }
    prefs().edit().putString("trigger_package", value).apply()
  }

  /**
   * Must be switched on from the screen: the background service has to start while the app is
   * visible to be allowed to use the microphone later, when a gesture starts the conversation.
   */
  fun setStandby(value: Boolean) {
    if (value == _state.value.standby) return
    if (!value) {
      MediaWatch.stop()
      update { it.copy(standby = false, standbyAudio = "") }
      if (!_state.value.running && serviceStarted) {
        KeepAliveService.stop(app)
        serviceStarted = false
      }
      log("Режим ожидания выключен")
      return
    }
    if (!wearablesReady) {
      fail("Сначала выдайте разрешения на Bluetooth и микрофон")
      return
    }
    // Standby follows one audio device, so a car or other headphones cannot set it off.
    val glasses = MediaWatch.bluetoothOutputs(app).firstOrNull()
    if (glasses == null) {
      fail("Сначала наденьте очки: режим ожидания привязывается к активной Bluetooth-гарнитуре")
      return
    }
    if (!MediaWatch.start(app, _state.value.triggerPackage.trim(), glasses)) {
      fail("Для режима ожидания нужен доступ к уведомлениям (кнопка под переключателем).")
      return
    }
    try {
      if (!serviceStarted) KeepAliveService.start(app)
      serviceStarted = true
    } catch (e: Exception) {
      MediaWatch.stop()
      fail("Не удалось запустить фоновый режим: ${e.message}")
      return
    }
    update { it.copy(standby = true, standbyAudio = glasses) }
    log("Режим ожидания включён: ${_state.value.triggerPackage.trim()} → $glasses")
  }

  /** Called when the standby gesture arrives from the glasses. */
  fun toggleFromGesture() {
    if (_state.value.running) {
      log("Жест: остановка")
      MediaWatch.beep(starting = false)
      stop()
    } else {
      log("Жест: запуск")
      MediaWatch.beep(starting = true)
      start(null)
    }
  }

  fun clearError() {
    update { it.copy(error = null) }
  }

  fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }

  // ---- conversation: glasses side ----

  /**
   * Starts the conversation. [requestPermission] opens the Meta AI app to ask for camera access,
   * which needs the activity, so the screen passes it in. A start from a gesture has no screen
   * and passes null; camera access must already have been granted then.
   */
  fun start(requestPermission: (suspend (Permission) -> PermissionStatus)?) {
    if (_state.value.running) return
    when (_state.value.backend) {
      AssistantBackend.GEMINI_LIVE -> {
        if (!_state.value.geminiKeySet) {
          fail("Сначала сохраните API-ключ Gemini")
          return
        }
      }
      AssistantBackend.MUSE_AI -> {
        if (!_state.value.museKeySet) {
          fail("Сначала сохраните API-ключ Muse AI (dev.meta.ai)")
          return
        }
      }
      AssistantBackend.CHATGPT_PLAN -> {
        if (!_state.value.signedIn) {
          fail("Сначала войдите в ChatGPT")
          return
        }
      }
    }
    if (!wearablesReady) {
      fail("Сначала выдайте разрешения на Bluetooth и микрофон")
      return
    }
    update { it.copy(running = true, phase = Phase.CONNECTING, error = null) }
    scope.launch {
      var granted = false
      Wearables.checkPermissionStatus(Permission.CAMERA)
          .onSuccess { status ->
            granted = status == PermissionStatus.Granted
            // A start from the glasses cannot ask, so the answer itself is worth seeing.
            if (requestPermission == null) log("Gesture: Meta AI reports camera access as $status")
          }
          .onFailure { error, _ -> log("Camera permission check: ${error.description}") }
      if (!granted && requestPermission != null) {
        granted = requestPermission(Permission.CAMERA) == PermissionStatus.Granted
      }
      if (!_state.value.running) return@launch
      if (!granted) {
        if (requestPermission == null) MediaWatch.beep(starting = false)
        fail(
            if (requestPermission == null) {
              "No standing camera access. Start once from the app and pick Always allow in Meta AI."
            } else {
              "Meta AI did not grant access to the glasses camera"
            },
        )
        shutdown()
        return@launch
      }
      try {
        if (!serviceStarted) KeepAliveService.start(app)
        serviceStarted = true
      } catch (e: Exception) {
        log("Could not start background mode: ${e.message}")
      }
      openSession()
    }
  }

  fun stop() {
    if (!_state.value.running) return
    log("Stopped")
    shutdown()
  }

  private fun openSession() {
    Wearables.createSession(selector)
        .fold(
            onSuccess = { created ->
              session = created
              // Subscribe before start() so no transition is missed.
              sessionJobs +=
                  scope.launch { created.state.collect { onSessionState(created, it) } }
              sessionJobs +=
                  scope.launch {
                    created.errors.collect { error ->
                      log("Session error: ${error.description}")
                      update { it.copy(error = "Glasses: ${error.description}") }
                    }
                  }
              created.start()
            },
            onFailure = { error, _ ->
              fail("Could not open a session with the glasses: ${error.description}")
              shutdown()
            },
        )
  }

  private fun onSessionState(current: DeviceSession, value: DeviceSessionState) {
    update { it.copy(sessionState = value.toString()) }
    when (value) {
      DeviceSessionState.STARTED -> {
        sessionStarted = true
        if (camera == null) attachCamera(current) else resumeIfReady()
      }
      DeviceSessionState.PAUSED -> {
        sessionStarted = false
        pauseVoice("The glasses paused the session")
      }
      DeviceSessionState.STOPPED -> {
        if (_state.value.running) {
          log("The glasses ended the session")
          shutdown()
        }
      }
      else -> Unit
    }
  }

  private fun attachCamera(current: DeviceSession) {
    val s = _state.value
    current
        .addCamera(
            StreamConfiguration(
                videoQuality = s.videoQuality.quality,
                frameRate = s.videoFps,
            ),
        )
        .fold(
            onSuccess = { added ->
              camera = added
              val video = added.stream
              stream = video
              sessionJobs +=
                  scope.launch(Dispatchers.Default) {
                    video.videoStream.collect { frame -> Frames.offer(frame) }
                  }
              sessionJobs += scope.launch { video.state.collect { onStreamState(it) } }
              sessionJobs +=
                  scope.launch {
                    video.errorStream.collect { error ->
                      log("Ошибка видеопотока: ${error.description}")
                    }
                  }
              video.start().onFailure { error, _ ->
                log("Видеопоток не запустился: ${error.description}")
              }
              // Голос продолжает работать даже без видеопотока.
              sessionJobs +=
                  scope.launch {
                    delay(STREAM_WAIT_MS)
                    if (_state.value.running && !streaming && !voiceActive) {
                      log("Видео с очков не пришло за 10 с — продолжаю только голосом")
                      startVoice()
                    }
                  }
            },
            onFailure = { error, _ ->
              fail("Камера очков недоступна: ${error.description}")
              shutdown()
            },
        )
  }

  private fun onStreamState(value: StreamState) {
    update { it.copy(streamState = value.toString()) }
    when (value) {
      StreamState.STREAMING -> {
        streaming = true
        resumeIfReady()
      }
      // Одиночный тап по дужке ставит поток и диалог на паузу, второй — возобновляет.
      StreamState.PAUSED -> {
        streaming = false
        pauseVoice("Пауза. Нажмите на дужку для продолжения")
      }
      StreamState.STOPPED,
      StreamState.CLOSED -> streaming = false
      else -> Unit
    }
  }

  private fun resumeIfReady() {
    if (_state.value.running && sessionStarted && streaming && !voiceActive) startVoice()
  }

  private fun shutdown() {
    voiceActive = false
    turnJob?.cancel()
    turnJob = null
    stt?.destroy()
    stt = null
    tts?.stop()
    live?.stop()
    live = null
    liveHandle = null
    liveAttempt = 0
    liveDrops = 0
    liveTurnDone = true
    stopRecording()
    AudioRouter.disable(app)
    sessionJobs.forEach { it.cancel() }
    sessionJobs.clear()
    runCatching { camera?.stop() }
    runCatching { session?.stop() }
    camera = null
    stream = null
    session = null
    sessionStarted = false
    streaming = false
    Frames.reset()
    // В режиме ожидания сервис остаётся активным для жеста с очков.
    if (serviceStarted && !_state.value.standby) {
      KeepAliveService.stop(app)
      serviceStarted = false
    }
    update {
      it.copy(
          running = false,
          phase = Phase.IDLE,
          partial = "",
          sessionState = "—",
          streamState = "—",
      )
    }
  }

  // ---- conversation: voice side ----

  private fun startVoice() {
    if (voiceActive) return
    voiceActive = true
    if (_state.value.liveMode) {
      startLive()
      return
    }
    scope.launch {
      val settings = _state.value
      val routed = settings.glassesMic && AudioRouter.enable(app)
      if (settings.glassesMic && !routed) {
        log("Микрофон очков недоступен по Bluetooth — используется микрофон телефона")
      }
      if (!voiceActive) return@launch

      val speech =
          tts ?: Tts(app) { ok -> if (!ok) log("Не удалось запустить синтезатор речи") }.also { tts = it }
      withTimeoutOrNull(3000) { while (!speech.ready) delay(50) }
      if (!speech.configure(speechLanguage(), routed, settings.ttsSpeed)) {
        log("На телефоне нет голоса TTS для ${speechLanguage()}")
      }

      val recognizer = stt ?: Stt(app, sttCallbacks).also { stt = it }
      if (!recognizer.isAvailable()) {
        fail("На телефоне нет службы распознавания речи")
        shutdown()
        return@launch
      }
      if (voiceActive) listen()
    }
  }

  private fun pauseVoice(reason: String) {
    if (!voiceActive) return
    voiceActive = false
    turnJob?.cancel()
    turnJob = null
    stt?.cancel()
    tts?.stop()
    // The live session is closed too; its handle lets the next one pick the conversation up.
    live?.stop()
    live = null
    liveAttempt = 0
    // Free the hands-free link so music can play through the glasses while paused.
    AudioRouter.disable(app)
    log(reason)
    update { it.copy(phase = Phase.PAUSED, partial = "") }
  }

  private fun listen() {
    if (!voiceActive) return
    update { it.copy(phase = Phase.LISTENING, partial = "") }
    try {
      stt?.start(speechLanguage(), _state.value.mode.silenceMs)
    } catch (e: Exception) {
      log("Speech recognition did not start: ${e.message}")
      listenAfter(1000)
    }
  }

  private fun speechLanguage(): String =
      _state.value.language.ifBlank { Locale.getDefault().toLanguageTag() }

  private fun listenAfter(delayMs: Long) {
    scope.launch {
      delay(delayMs)
      if (voiceActive && turnJob?.isActive != true) listen()
    }
  }

  private val sttCallbacks =
      object : Stt.Callbacks {
        override fun onSpeechStart() {}

        override fun onPartial(text: String) {
          update { it.copy(partial = text) }
        }

        override fun onFinal(text: String) {
          errorStreak = 0
          onUtterance(text)
        }

        override fun onError(code: Int) {
          when (code) {
            // Nobody spoke: just listen again.
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> listenAfter(150)
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
              stt?.cancel()
              listenAfter(500)
            }
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
              fail("No access to the microphone")
              shutdown()
            }
            else -> {
              errorStreak += 1
              log("Speech recognition error $code")
              listenAfter(if (errorStreak > 5) 3000 else 800)
            }
          }
        }
      }

  private fun onUtterance(text: String) {
    val heard = text.trim()
    if (heard.isEmpty()) {
      listen()
      return
    }
    var question = heard
    val wakeWord = _state.value.wakeWord.trim()
    if (wakeWord.isNotEmpty()) {
      // With a wake word set, everything that does not contain it is ignored.
      val index = heard.lowercase().indexOf(wakeWord.lowercase())
      if (index < 0) {
        listen()
        return
      }
      val after = (index + wakeWord.length).coerceAtMost(heard.length)
      question = heard.substring(after).trim().trimStart(',', '.', '!', '?', ' ')
      if (question.isEmpty()) {
        listen()
        return
      }
    }
    val shortcut = handleVoiceShortcut(question)
    if (shortcut != null) {
      turnJob =
          scope.launch {
            update { it.copy(phase = Phase.SPEAKING, question = question, answer = shortcut, partial = "") }
            tts?.speak(shortcut)
            awaitSpeechEnd()
            listen()
          }
      return
    }
    turnJob = scope.launch { runTurn(question) }
  }

  private fun handleVoiceShortcut(question: String): String? {
    val q = question.lowercase().trim().trimEnd('.', '!', '?')
    val ru = speechLanguage().startsWith("ru", ignoreCase = true)
    return when {
      q in setOf("режим переводчика", "включи переводчик", "translator mode") -> {
        setMode(AssistantMode.TRANSLATOR)
        if (ru) "Режим переводчика включён." else "Translator mode is on."
      }
      q in setOf("режим диктофона", "режим заметок", "диктовка", "dictation mode") -> {
        setMode(AssistantMode.DICTATION)
        if (ru) "Режим диктофона включён." else "Dictation mode is on."
      }
      q in setOf("обычный режим", "выключи переводчик", "normal mode") -> {
        setMode(AssistantMode.NORMAL)
        if (ru) "Обычный режим включён." else "Normal mode is on."
      }
      q in setOf("очисти историю", "очистить историю", "новый диалог", "clear history") -> {
        clearHistory()
        if (ru) "История очищена." else "History cleared."
      }
      q in setOf("сделай фото", "сфотографируй", "сохрани фото", "take a photo") -> {
        savePhotoToGalleryNow()
        if (ru) "Делаю снимок и сохраняю в галерею." else "Taking photo."
      }
      q in setOf("начни запись", "запиши видео", "включи запись", "start recording") -> {
        val ok = startRecording()
        if (ok) (if (ru) "Запись видео начата." else "Recording started.")
        else (if (ru) "Камера не готова." else "Camera not ready.")
      }
      q in setOf("останови запись", "стоп запись", "stop recording") -> {
        stopRecording()
        if (ru) "Запись остановлена." else "Recording stopped."
      }
      else -> null
    }
  }

  private suspend fun runTurn(question: String) {
    val startedAt = SystemClock.elapsedRealtime()
    update {
      it.copy(
          phase = Phase.THINKING,
          question = question,
          answer = "",
          partial = "",
          latencyMs = null,
          error = null,
      )
    }

    var activePhoto = withContext(Dispatchers.Default) { acquireFrame() }
    val preview = withContext(Dispatchers.Default) { activePhoto?.let { Frames.preview(it) } }
    update { it.copy(frame = preview, frameInfo = Frames.info) }
    if (activePhoto == null) log("No frame from the glasses, answering without a picture")

    val answer = StringBuilder()
    val chunker = SentenceChunker()
    var spoke = false
    fun say(sentence: String) {
      val clean = cleanForSpeech(sentence)
      if (clean.isEmpty()) return
      if (!spoke) {
        spoke = true
        val latency = SystemClock.elapsedRealtime() - startedAt
        update { it.copy(phase = Phase.SPEAKING, latencyMs = latency) }
      }
      tts?.speak(clean)
    }

    try {
      val settings = _state.value
      val useMuse = settings.backend == AssistantBackend.MUSE_AI
      val activeModel = if (useMuse) settings.museModel else settings.model
      val endpointUrl = if (useMuse) settings.museEndpoint else Responses.RESPONSES_URL
      val tools = allOpenAiTools()
      val input = Responses.buildInput(history.toList(), question, activePhoto)
      var forceRefresh = false
      var effort: String? = if (useMuse) null else "low"

      for (round in 0 until MAX_TOOL_ROUNDS) {
        val roundText = StringBuilder()
        val toolCalls = ArrayList<ToolCallItem>()
        var tries = 0
        while (true) {
          tries += 1
          try {
            val token =
                if (useMuse) {
                  SecureStore.get(app, MUSE_KEY)
                      ?: throw IllegalStateException("Ключ Muse AI не найден")
                } else {
                  ChatGptAuth.accessToken(app, forceRefresh)
                }
            val body =
                Responses.buildBodyFromInput(
                    model = activeModel,
                    instructions = instructions(activePhoto != null),
                    input = input,
                    reasoningEffort = effort,
                    tools = tools,
                )
            Responses.streamEvents(token, body, endpointUrl).collect { event ->
              when (event) {
                is StreamEvent.TextDelta -> {
                  roundText.append(event.text)
                  answer.append(event.text)
                  update { it.copy(answer = answer.toString()) }
                  chunker.push(event.text).forEach { say(it) }
                }
                is StreamEvent.FunctionCall -> toolCalls.add(event.call)
              }
            }
            break
          } catch (e: ApiException) {
            val canRetry = tries < 3 && roundText.isEmpty() && toolCalls.isEmpty()
            if (!useMuse && canRetry && e.status == 401) {
              forceRefresh = true
              continue
            }
            val aboutReasoning = (e.message ?: "").contains("reasoning", ignoreCase = true)
            if (canRetry && e.status == 400 && effort != null && aboutReasoning) {
              effort = null
              continue
            }
            throw e
          }
        }

        if (toolCalls.isEmpty()) break

        if (roundText.isNotEmpty()) {
          input.put(
              JSONObject()
                  .put("role", "assistant")
                  .put(
                      "content",
                      JSONArray().put(JSONObject().put("type", "output_text").put("text", roundText.toString())),
                  ),
          )
        }
        for (call in toolCalls) {
          val argsObj = runCatching { JSONObject(call.arguments) }.getOrDefault(JSONObject())
          val (toolOutput, newPhoto) = executeTool(call.name, argsObj, activePhoto)
          if (newPhoto != null) {
            activePhoto = newPhoto
            val freshPreview = withContext(Dispatchers.Default) { Frames.preview(newPhoto) }
            update { it.copy(frame = freshPreview, frameInfo = Frames.info) }
          }
          input.put(
              JSONObject()
                  .put("type", "function_call")
                  .put("call_id", call.callId)
                  .put("name", call.name)
                  .put("arguments", call.arguments),
          )
          input.put(
              JSONObject()
                  .put("type", "function_call_output")
                  .put("call_id", call.callId)
                  .put("output", toolOutput),
          )
        }
      }
      chunker.flush()?.let { say(it) }

      val text = answer.toString().trim()
      if (text.isNotEmpty()) {
        history.addLast(Turn(question, text))
        while (history.size > MAX_HISTORY) history.removeFirst()
        saveHistory()
      }
      awaitSpeechEnd()
    } catch (e: CancellationException) {
      throw e
    } catch (e: AuthException) {
      fail(e.message ?: "Войдите в ChatGPT")
      update { it.copy(signedIn = ChatGptAuth.isSignedIn(app)) }
      shutdown()
      return
    } catch (e: Exception) {
      val limit = e is ApiException && e.status == 429
      val prefix = if (_state.value.backend == AssistantBackend.MUSE_AI) "Muse AI" else "ChatGPT"
      fail(
          if (limit) "Лимит $prefix исчерпан (${e.message})"
          else "Ошибка запроса $prefix: ${e.message}",
      )
      tts?.speak(spokenError(limit))
      awaitSpeechEnd()
    }
    listen()
  }

  /** Spoken in the recognition language; the text-to-speech voice cannot read another one. */
  private fun spokenError(limit: Boolean): String {
    val russian = speechLanguage().startsWith("ru", ignoreCase = true)
    return when {
      limit && russian -> "Лимит подписки исчерпан."
      limit -> "Plan limit reached."
      russian -> "Ошибка запроса."
      else -> "Request failed."
    }
  }

  /** Listening must not start while the answer is still playing, or it would hear itself. */
  private suspend fun awaitSpeechEnd() {
    val speech = tts ?: return
    delay(150)
    while (speech.isSpeaking) delay(100)
    delay(250)
  }

  /** Runs off the main thread. Video frames are instant; a photo is sharper but takes longer. */
  private suspend fun acquireFrame(): ByteArray? {
    val photoFirst = _state.value.photoMode
    if (photoFirst) capturePhotoJpeg()?.let { return it }
    Frames.latestJpeg()?.let { return it }
    return if (photoFirst) null else capturePhotoJpeg()
  }

  private suspend fun capturePhotoJpeg(): ByteArray? {
    val video = stream ?: return null
    if (!streaming) return null
    var result: ByteArray? = null
    withTimeoutOrNull(PHOTO_TIMEOUT_MS) {
      video
          .capturePhoto()
          .onSuccess { photo ->
            result =
                when (photo) {
                  is PhotoData.Bitmap -> Frames.bitmapToJpeg(photo.bitmap)
                  is PhotoData.HEIC -> Frames.heicToJpeg(photo.data)
                }
          }
          .onFailure { error, _ -> log("Фото с очков: ${error.description}") }
    }
    return result
  }

  // ---- built-in + MCP tools ----

  private fun builtInSpecs(): List<McpToolDef> =
      listOf(
          McpToolDef(
              name = "switch_mode",
              description = "Switch assistant interaction mode: 'normal', 'translator', or 'dictation'.",
              inputSchema =
                  JSONObject()
                      .put("type", "object")
                      .put(
                          "properties",
                          JSONObject()
                              .put(
                                  "mode",
                                  JSONObject()
                                      .put("type", "string")
                                      .put("enum", JSONArray().put("normal").put("translator").put("dictation"))
                                      .put("description", "Target mode."),
                              ),
                      )
                      .put("required", JSONArray().put("mode")),
          ),
          McpToolDef(
              name = "capture_fresh_photo",
              description =
                  "Capture a sharper high-resolution photo from the glasses camera right now (useful for reading small text or saving a crisp photo).",
              inputSchema = McpClient.defaultObjectSchema(),
          ),
          McpToolDef(
              name = "save_photo_to_gallery",
              description = "Take a photo with the glasses camera and save it to the phone's gallery (Pictures/TupoVision).",
              inputSchema = McpClient.defaultObjectSchema(),
          ),
          McpToolDef(
              name = "start_video_recording",
              description = "Start recording MP4 video from the glasses camera onto the phone using the configured quality, format, and duration limit.",
              inputSchema =
                  JSONObject()
                      .put("type", "object")
                      .put(
                          "properties",
                          JSONObject()
                              .put(
                                  "duration_seconds",
                                  JSONObject()
                                      .put("type", "integer")
                                      .put("description", "Optional recording duration limit in seconds (0 for unlimited)."),
                              ),
                      ),
          ),
          McpToolDef(
              name = "stop_video_recording",
              description = "Stop the current MP4 video recording and save it to the phone's gallery.",
              inputSchema = McpClient.defaultObjectSchema(),
          ),
          McpToolDef(
              name = "set_camera_pause",
              description = "Pause or resume live camera streaming from the glasses to save battery.",
              inputSchema =
                  JSONObject()
                      .put("type", "object")
                      .put(
                          "properties",
                          JSONObject()
                              .put(
                                  "paused",
                                  JSONObject().put("type", "boolean").put("description", "True to pause camera."),
                              ),
                      )
                      .put("required", JSONArray().put("paused")),
          ),
      )

  private fun allToolDefs(): List<McpToolDef> = builtInSpecs() + _state.value.mcpTools

  private fun allOpenAiTools(): JSONArray {
    val arr = JSONArray()
    for (tool in allToolDefs()) {
      val params = JSONObject(tool.inputSchema.toString()).apply { remove("\$schema") }
      arr.put(
          JSONObject()
              .put("type", "function")
              .put("name", tool.name)
              .put("description", tool.description)
              .put("parameters", params),
      )
    }
    return arr
  }

  private fun allGeminiTools(): JSONArray {
    val arr = JSONArray()
    for (tool in allToolDefs()) {
      arr.put(
          JSONObject()
              .put("name", tool.name)
              .put("description", tool.description)
              .put("parameters", McpClient.sanitizeGeminiSchema(tool.inputSchema)),
      )
    }
    return arr
  }

  @Volatile private var freshLivePhoto: ByteArray? = null
  @Volatile private var freshLivePhotoAt: Long = 0L

  private suspend fun executeTool(
      name: String,
      args: JSONObject,
      activePhoto: ByteArray?,
  ): Pair<String, ByteArray?> {
    log("Инструмент: $name")
    return when (name) {
      "switch_mode" -> {
        val next = AssistantMode.fromId(args.optString("mode"))
        withContext(Dispatchers.Main.immediate) { setMode(next) }
        "Режим переключён на ${next.label}" to null
      }
      "set_camera_pause" -> {
        val paused = args.optBoolean("paused", false)
        withContext(Dispatchers.Main.immediate) { setCameraPaused(paused) }
        (if (paused) "Камера поставлена на паузу" else "Камера возобновлена") to null
      }
      "capture_fresh_photo" -> {
        val fresh = capturePhotoJpeg()
        if (fresh != null) {
          freshLivePhoto = fresh
          freshLivePhotoAt = System.currentTimeMillis()
          live?.sendFrameNow(fresh)
          "Сделан чёткий снимок с камеры очков." to fresh
        } else {
          "Не удалось сделать отдельный снимок; используйте текущий видеокадр." to null
        }
      }
      "save_photo_to_gallery" -> {
        val jpeg = capturePhotoJpeg() ?: activePhoto ?: Frames.latestJpeg()
        if (jpeg == null) {
          "Камера очков недоступна для снимка." to null
        } else {
          val uri = withContext(Dispatchers.IO) { MediaGallery.savePhoto(app, jpeg) }
          if (uri != null) {
            withContext(Dispatchers.Main.immediate) {
              update { it.copy(lastMediaNotice = "Фото сохранено в Pictures/TupoVision") }
            }
            "Фото сохранено в галерею телефона." to jpeg
          } else {
            "Не удалось сохранить фото в галерею." to null
          }
        }
      }
      "start_video_recording" -> {
        val sec = if (args.has("duration_seconds")) args.optInt("duration_seconds", -1) else -1
        val started =
            withContext(Dispatchers.Main.immediate) {
              startRecording(if (sec >= 0) sec else null)
            }
        (if (started) "Запись видео начата." else "Не удалось начать запись — камера не активна.") to
            null
      }
      "stop_video_recording" -> {
        withContext(Dispatchers.Main.immediate) { stopRecording() }
        "Запись видео остановлена и сохраняется в галерею." to null
      }
      else -> {
        val url = _state.value.mcpUrl.trim()
        if (url.isEmpty()) {
          "Error: MCP server URL is not configured" to null
        } else {
          val token = SecureStore.get(app, MCP_TOKEN_KEY).orEmpty()
          val recentFresh =
              freshLivePhoto?.takeIf { System.currentTimeMillis() - freshLivePhotoAt < 15_000L }
          val photoToSend = activePhoto ?: recentFresh ?: Frames.latestJpeg()
          try {
            val res = McpClient.callTool(url, token, name, args, photoToSend)
            res to null
          } catch (e: Exception) {
            "Error calling $name: ${e.message}" to null
          }
        }
      }
    }
  }

  private fun modePromptSuffix(): String =
      when (_state.value.mode) {
        AssistantMode.NORMAL -> ""
        AssistantMode.TRANSLATOR ->
            " TRANSLATOR MODE ACTIVE: act as a fast simultaneous interpreter. Translate speech or visible text directly and concisely without extra commentary. If the user asks to save a translation, call save_translation_card."
        AssistantMode.DICTATION ->
            " DICTATION MODE ACTIVE: the user is dictating a note or thought. Do not interrupt or expand with long advice; save it cleanly using send_telegram_note (if MCP is available) and reply with a 2-4 word confirmation."
      }

  private fun mcpPromptSuffix(): String =
      if (_state.value.mcpTools.isEmpty()) ""
      else
          " External tools are connected (e.g. Telegram notes, translations, long reports). When a glasses photo should be sent to a tool, pass \"${McpClient.PHOTO_BASE64}\" as photo_base64."

  private fun instructions(hasImage: Boolean): String {
    val picture =
        if (hasImage) {
          "A frame from the glasses camera is attached to the question: it is what the user " +
              "sees right now. Use it when the question is about what is in front of them, and " +
              "do not describe it unasked. If what they ask about is not visible or not " +
              "legible in the frame, say so."
        } else {
          "There is no camera frame right now. If the question is about what is in front of " +
              "the user, say that you cannot see it."
        }
    return "You are a voice assistant in smart glasses. The user talks to you out loud and your " +
        "answer is read aloud. Answer in the language of the question, briefly and to the " +
        "point: one to three sentences unless asked for more. No lists, markup, emoji or links. " +
        picture +
        modePromptSuffix() +
        mcpPromptSuffix()
  }

  private fun cleanForSpeech(text: String): String =
      text.replace(Regex("[*#`_>|]"), "").replace(Regex("\\s+"), " ").trim()

  // ---- conversation: live voice ----

  private fun startLive() {
    scope.launch {
      val key = SecureStore.get(app, GEMINI_KEY)
      if (key == null) {
        fail("No Gemini API key")
        shutdown()
        return@launch
      }
      val wantGlasses = _state.value.glassesMic
      val onGlasses = AudioRouter.enableCall(app, wantGlasses)
      if (wantGlasses && !onGlasses) {
        log("Glasses audio unavailable over Bluetooth, using the phone")
      }
      if (voiceActive) connectLive(key)
    }
  }

  private fun connectLive(key: String) {
    live?.stop()
    val events = LiveEvents()
    val session =
        GeminiLive(
            apiKey = key,
            instructions = liveInstructions(),
            resumeHandle = if (liveAttempt == 0) liveHandle else null,
            fullSetup = liveAttempt < 2,
            bargeIn = _state.value.bargeIn,
            inputDevice = AudioRouter.inputDevice(app),
            callAudio = AudioRouter.isRouted,
            frameSource = { Frames.latestJpeg(LIVE_JPEG_QUALITY) },
            events = events,
            tools = allGeminiTools(),
            autoSleepCamera = _state.value.cameraAutoSleep,
            cameraPausedProvider = { _state.value.cameraPaused },
        )
    events.owner = session
    live = session
    update { it.copy(phase = Phase.CONNECTING, partial = "", cameraIdle = false) }
    session.start()
  }

  /** Session callbacks come from background threads; each is replayed on the main thread. */
  private class LiveEvents : GeminiLive.Events {
    var owner: GeminiLive? = null

    /** Drops callbacks from a session that has since been replaced or stopped. */
    private fun onMain(block: () -> Unit) {
      scope.launch { if (live === owner && voiceActive) block() }
    }

    override fun onReady() = onMain {
      liveDrops = 0
      liveTurnDone = true
      log(if (liveAttempt < 2) "Gemini Live connected" else "Gemini Live connected, basic setup")
      update { it.copy(phase = Phase.LISTENING, error = null, cameraIdle = false) }
    }

    override fun onUserText(delta: String) = onMain {
      if (liveTurnDone) {
        liveTurnDone = false
        update { it.copy(question = delta, answer = "") }
      } else {
        update { it.copy(question = it.question + delta) }
      }
    }

    override fun onModelText(delta: String) = onMain {
      if (liveTurnDone) {
        liveTurnDone = false
        update { it.copy(question = "", answer = delta) }
      } else {
        update { it.copy(answer = it.answer + delta) }
      }
    }

    override fun onModelSpeaking(speaking: Boolean) = onMain {
      update { it.copy(phase = if (speaking) Phase.SPEAKING else Phase.LISTENING) }
    }

    override fun onTurnComplete() = onMain { liveTurnDone = true }

    override fun onResumeHandle(handle: String) = onMain { liveHandle = handle }

    override fun onCameraIdleChanged(idle: Boolean) = onMain {
      update { it.copy(cameraIdle = idle) }
      log(if (idle) "Camera auto-paused (battery saver)" else "Camera resumed")
    }

    override fun onToolCall(
        id: String,
        name: String,
        args: JSONObject,
        respond: (JSONObject) -> Unit,
    ) {
      scope.launch(Dispatchers.IO) {
        val currentFrame = Frames.latestJpeg(LIVE_JPEG_QUALITY)
        val (text, _) = executeTool(name, args, currentFrame)
        respond(JSONObject().put("result", text))
      }
    }

    override fun onGoAway() = onMain {
      // The server ends every connection after about ten minutes and says so in advance.
      val key = SecureStore.get(app, GEMINI_KEY)
      if (key != null) {
        log("Gemini is moving the conversation to a new connection")
        liveAttempt = 0
        connectLive(key)
      }
    }

    override fun onFrameSent(jpeg: ByteArray) {
      val preview = Frames.preview(jpeg)
      onMain { update { it.copy(frame = preview, frameInfo = Frames.info) } }
    }

    override fun onClosed(reason: String, wasReady: Boolean) = onMain {
      val key = SecureStore.get(app, GEMINI_KEY)
      if (key == null) {
        shutdown()
        return@onMain
      }
      val badKey =
          reason.contains("API key", ignoreCase = true) ||
              reason.contains("HTTP 401") ||
              reason.contains("HTTP 403")
      val outOfQuota =
          reason.contains("quota", ignoreCase = true) ||
              reason.contains("RESOURCE_EXHAUSTED") ||
              reason.contains("HTTP 429")
      when {
        badKey -> {
          fail("Gemini rejected the API key: $reason")
          shutdown()
        }
        outOfQuota -> {
          fail("Gemini quota reached: $reason")
          shutdown()
        }
        // Refused before the session opened: retry with fewer options each time.
        !wasReady -> {
          liveAttempt += 1
          if (liveAttempt > 2) {
            fail("Gemini refused the connection: $reason")
            shutdown()
          } else {
            log("Gemini closed the connection ($reason), retrying with fewer options")
            connectLive(key)
          }
        }
        else -> {
          liveDrops += 1
          if (liveDrops > 5) {
            fail("The connection to Gemini keeps dropping: $reason")
            shutdown()
          } else {
            log("Connection to Gemini lost ($reason), reconnecting")
            liveAttempt = 0
            val dropped = owner
            scope.launch {
              delay(400L * liveDrops)
              if (voiceActive && live === dropped) connectLive(key)
            }
          }
        }
      }
    }

    override fun onLog(message: String) {
      log(message)
    }
  }

  private fun liveInstructions(): String =
      "You are a voice assistant in smart glasses. You hear the user and see video from the " +
          "camera of their glasses: it is what is in front of them right now. Talk naturally " +
          "and briefly, like a person in conversation: one to three sentences unless asked " +
          "for more. Always answer in the language the user speaks to you. Use the video when " +
          "asked about what is visible, and do not describe it unasked. If what they ask " +
          "about is not visible or not legible, say so. Respond only to speech addressed to you." +
          modePromptSuffix() +
          mcpPromptSuffix()

  // ---- plumbing ----

  private fun prefs(): SharedPreferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun update(block: (UiState) -> UiState) {
    _state.update(block)
  }

  private fun fail(message: String) {
    log(message)
    update { it.copy(error = message) }
  }

  /** Safe from any thread. The log is on screen because there is no other way to see inside. */
  fun log(message: String) {
    Log.i(TAG, message)
    val snapshot =
        synchronized(logLines) {
          logLines.addLast("${clock.format(Date())}  $message")
          while (logLines.size > MAX_LOG) logLines.removeFirst()
          logLines.toList()
        }
    update { it.copy(log = snapshot) }
  }
}
