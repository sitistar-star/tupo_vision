package com.keonyrus.tupovision

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Accent = Color(0xFF19C37D)
private val Warning = Color(0xFFFFB454)

class MainActivity : ComponentActivity() {

  private val androidPermissions =
      registerForActivityResult(RequestMultiplePermissions()) { Engine.refreshEnvironment() }

  // Доступ к камере очков выдаётся в приложении Meta AI, которое запускает этот контракт.
  private val permissionMutex = Mutex()
  private var permissionContinuation: CancellableContinuation<PermissionStatus>? = null
  private val wearablesPermission =
      registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        val status = result.getOrDefault(PermissionStatus.Denied)
        permissionContinuation?.resume(status)
        permissionContinuation = null
      }

  private suspend fun requestWearablesPermission(permission: Permission): PermissionStatus =
      permissionMutex.withLock {
        suspendCancellableCoroutine { continuation ->
          permissionContinuation = continuation
          continuation.invokeOnCancellation { permissionContinuation = null }
          wearablesPermission.launch(permission)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      val state by Engine.state.collectAsStateWithLifecycle()
      MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Color.Black)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
          Screen(
              state = state,
              onGrantPermissions = ::requestAndroidPermissions,
              onInstallMetaAi = ::openMetaAiInStore,
              onRegister = { Engine.register(this) },
              onUnregister = { Engine.unregister(this) },
              onSignIn = { Engine.signIn(this) },
              onStart = { Engine.start(::requestWearablesPermission) },
              onCopyLog = ::copyLog,
              onNotificationAccess = ::openNotificationAccess,
          )
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    Engine.refreshEnvironment()
  }

  private fun requestAndroidPermissions() {
    val wanted = ArrayList<String>()
    wanted.addAll(Engine.REQUIRED_PERMISSIONS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      wanted.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    androidPermissions.launch(wanted.toTypedArray())
  }

  private fun openMetaAiInStore() {
    val page = "details?id=com.facebook.stella"
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://$page")))
    } catch (e: Exception) {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/$page")))
    }
  }

  private fun openNotificationAccess() {
    runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
  }

  private fun copyLog() {
    val clipboard = getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText("Журнал Tupo Vision", Engine.logText()))
  }
}

@Composable
private fun Screen(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
    onSignIn: () -> Unit,
    onStart: () -> Unit,
    onCopyLog: () -> Unit,
    onNotificationAccess: () -> Unit,
) {
  Column(
      modifier =
          Modifier.fillMaxSize()
              .safeDrawingPadding()
              .verticalScroll(rememberScrollState())
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Text("Tupo Vision", style = MaterialTheme.typography.headlineSmall)

    val error = state.error
    if (error != null) {
      Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(error, color = Warning)
          TextButton(onClick = { Engine.clearError() }) { Text("Закрыть") }
        }
      }
    }

    ConversationSection(state, onStart)
    GlassesSection(state, onGrantPermissions, onInstallMetaAi, onRegister, onUnregister)
    AssistantSection(state)
    when (state.backend) {
      AssistantBackend.CHATGPT_PLAN -> ChatGptSection(state, onSignIn)
      AssistantBackend.MUSE_AI -> MuseSection(state)
      AssistantBackend.GEMINI_LIVE -> Unit
    }
    McpSection(state)
    SettingsSection(state, onNotificationAccess)
    LogSection(state, onCopyLog)
  }
}

@Composable
private fun ConversationSection(state: UiState, onStart: () -> Unit) {
  val assistantReady =
      when (state.backend) {
        AssistantBackend.GEMINI_LIVE -> state.geminiKeySet
        AssistantBackend.MUSE_AI -> state.museKeySet
        AssistantBackend.CHATGPT_PLAN -> state.signedIn
      }
  val ready = assistantReady && state.registered && state.permissionsGranted
  Section("Диалог") {
    Button(
        onClick = { if (state.running) Engine.stop() else onStart() },
        enabled = state.running || ready,
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
      Text(if (state.running) "Остановить" else "Начать диалог")
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      AssistantMode.entries.forEach { m ->
        FilterChip(
            selected = state.mode == m,
            onClick = { Engine.setMode(m) },
            label = { Text(m.label) },
        )
      }
    }
    if (!ready && !state.running) {
      val needed =
          when (state.backend) {
            AssistantBackend.GEMINI_LIVE -> "сохраните API-ключ Gemini."
            AssistantBackend.MUSE_AI -> "сохраните API-ключ Muse AI."
            AssistantBackend.CHATGPT_PLAN -> "войдите в ChatGPT."
          }
      Text(
          "Сначала завершите шаги ниже: разрешения, привязку очков и $needed",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
      Text(state.phase.label, style = MaterialTheme.typography.titleMedium, color = Accent)
      if (state.question.isNotEmpty() || state.answer.isNotEmpty()) {
        TextButton(onClick = { Engine.clearHistory() }) { Text("Очистить чат") }
      }
    }
    if (state.partial.isNotEmpty()) Text("… ${state.partial}")
    if (state.question.isNotEmpty()) Text("Вы: ${state.question}")
    if (state.answer.isNotEmpty()) {
      val speaker =
          when (state.backend) {
            AssistantBackend.GEMINI_LIVE -> "Gemini"
            AssistantBackend.MUSE_AI -> "Muse"
            AssistantBackend.CHATGPT_PLAN -> "ChatGPT"
          }
      Text("$speaker: ${state.answer}")
    }
    val latency = state.latencyMs
    if (latency != null) {
      Text(
          "Время до первого звука: %.1f с".format(latency / 1000.0),
          style = MaterialTheme.typography.bodySmall,
      )
    }
    val frame = state.frame
    if (frame != null) {
      Text(
          if (state.liveMode) "Что сейчас видит модель:" else "Кадр, отправленный с вопросом:",
          style = MaterialTheme.typography.bodySmall,
      )
      Image(
          bitmap = frame.asImageBitmap(),
          contentDescription = "Кадр с камеры очков",
          modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
          contentScale = ContentScale.Fit,
      )
    }
    if (state.running) {
      Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        OutlinedButton(
            onClick = { Engine.savePhotoToGalleryNow() },
            modifier = Modifier.weight(1f),
        ) {
          Text("Фото в галерею")
        }
        Button(
            onClick = {
              if (state.recording) Engine.stopRecording() else Engine.startRecording()
            },
            modifier = Modifier.weight(1f),
        ) {
          Text(
              if (state.recording) "Стоп (${state.recordingElapsedSec}с)"
              else "Записать видео",
          )
        }
      }
      if (state.lastMediaNotice.isNotEmpty()) {
        Text(state.lastMediaNotice, style = MaterialTheme.typography.bodySmall, color = Accent)
      }
      Text(
          "Сессия: ${state.sessionState} · поток: ${state.streamState} · " +
              "кадр: ${state.frameInfo}",
          style = MaterialTheme.typography.bodySmall,
      )
      if (state.liveMode) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          val camNote =
              when {
                state.cameraPaused -> "Камера на паузе"
                state.cameraIdle -> "Камера спит (экономия батареи)"
                else -> "Камера активна"
              }
          Text(camNote, style = MaterialTheme.typography.bodySmall)
          TextButton(onClick = { Engine.setCameraPaused(!state.cameraPaused) }) {
            Text(if (state.cameraPaused) "Включить камеру" else "Пауза камеры")
          }
        }
      }
      Text(
          "Одиночный тап по дужке ставит на паузу, второй тап возобновляет.",
          style = MaterialTheme.typography.bodySmall,
      )
    } else if (state.lastMediaNotice.isNotEmpty()) {
      Text(state.lastMediaNotice, style = MaterialTheme.typography.bodySmall, color = Accent)
    }
  }
}

@Composable
private fun GlassesSection(
    state: UiState,
    onGrantPermissions: () -> Unit,
    onInstallMetaAi: () -> Unit,
    onRegister: () -> Unit,
    onUnregister: () -> Unit,
) {
  Section("1. Очки") {
    StatusLine(state.permissionsGranted, "Разрешения: Bluetooth и микрофон")
    if (!state.permissionsGranted) {
      OutlinedButton(onClick = onGrantPermissions) { Text("Выдать разрешения") }
    }
    StatusLine(state.metaInstalled, "Приложение Meta AI установлено")
    if (!state.metaInstalled) {
      OutlinedButton(onClick = onInstallMetaAi) { Text("Открыть Meta AI в Google Play") }
    }
    Text(
        "Сначала включите режим разработчика в Meta AI (очки должны быть надеты и подключены): " +
            "Настройки → О приложении, нажмите 5 раз на «Версия приложения», включите " +
            "«Режим разработчика». Там же нажмите «Установить» рядом с Device Access Toolkit. " +
            "Если при привязке возникает ошибка, выключите и снова включите режим разработчика и перезапустите Meta AI.",
        style = MaterialTheme.typography.bodySmall,
    )
    StatusLine(state.registered, "Приложение связано с очками (${state.registration})")
    if (state.registered) {
      StatusLine(state.hasActiveDevice, "Очки подключены (устройств: ${state.deviceCount})")
      TextButton(onClick = onUnregister) { Text("Отвязать") }
    } else {
      OutlinedButton(onClick = onRegister, enabled = state.permissionsGranted) {
        Text("Связать очки через Meta AI")
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantSection(state: UiState) {
  Section("2. ИИ-ассистент") {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      AssistantBackend.entries.forEach { b ->
        FilterChip(
            selected = state.backend == b,
            onClick = { Engine.setBackend(b) },
            enabled = !state.running,
            label = { Text(b.label) },
        )
      }
    }
    when (state.backend) {
      AssistantBackend.CHATGPT_PLAN -> {
        Text(
            "Работает по вашей подписке ChatGPT (Go, Plus или Pro) без API-ключа. " +
                "Распознавание речи и озвучка идут через телефон.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
      AssistantBackend.GEMINI_LIVE -> {
        Text(
            "Непрерывный живой разговор с перебиванием и видео с очков. Нужен API-ключ из Google AI Studio.",
            style = MaterialTheme.typography.bodySmall,
        )
        StatusLine(state.geminiKeySet, "API-ключ Gemini сохранён на телефоне")
        if (state.geminiKeySet) {
          TextButton(onClick = { Engine.clearGeminiKey() }) { Text("Удалить ключ") }
        } else {
          var draft by remember { mutableStateOf("") }
          OutlinedTextField(
              value = draft,
              onValueChange = { draft = it },
              label = { Text("Ключ из aistudio.google.com") },
              singleLine = true,
              visualTransformation = PasswordVisualTransformation(),
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
              modifier = Modifier.fillMaxWidth(),
          )
          Button(
              onClick = {
                Engine.setGeminiKey(draft)
                draft = ""
              },
              enabled = draft.isNotBlank(),
          ) {
            Text("Сохранить ключ")
          }
          Text(
              "Ключ хранится зашифрованным на телефоне и отправляется только в Google.",
              style = MaterialTheme.typography.bodySmall,
          )
        }
      }
      AssistantBackend.MUSE_AI -> {
        Text(
            "Подключение к Meta Muse Spark (Model API, dev.meta.ai) или любому совместимому Responses API с камерой очков и MCP-инструментами.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
    }
  }
}

@Composable
private fun ChatGptSection(state: UiState, onSignIn: () -> Unit) {
  Section("ChatGPT (подписка)") {
    StatusLine(state.signedIn, "Подписка ChatGPT подключена")
    if (state.signedIn) {
      var expanded by remember { mutableStateOf(false) }
      Box {
        OutlinedButton(onClick = { expanded = true }) { Text("Модель: ${state.model}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
          state.models.forEach { id ->
            DropdownMenuItem(
                text = { Text(id) },
                onClick = {
                  Engine.setModel(id)
                  expanded = false
                },
            )
          }
        }
      }
      Text(
          "Запросы идут в счёт лимита вашей подписки. Статистика: chatgpt.com/settings/usage",
          style = MaterialTheme.typography.bodySmall,
      )
      TextButton(onClick = { Engine.signOut() }) { Text("Выйти из ChatGPT") }
    } else {
      Button(onClick = onSignIn) { Text("Войти через ChatGPT") }
      if (state.loginInProgress) {
        Text(
            "Ожидаю вход в браузере. Если вкладка закрылась, нажмите кнопку ещё раз.",
            style = MaterialTheme.typography.bodySmall,
        )
      }
      Text(
          "Нужна подписка Go, Plus или Pro. На экране входа разрешите доступ приложению.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@Composable
private fun MuseSection(state: UiState) {
  Section("Meta Muse AI (Model API)") {
    StatusLine(state.museKeySet, "API-ключ Muse AI сохранён на телефоне")
    if (state.museKeySet) {
      var expanded by remember { mutableStateOf(false) }
      Box {
        OutlinedButton(onClick = { expanded = true }) { Text("Модель: ${state.museModel}") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
          state.museModels.forEach { id ->
            DropdownMenuItem(
                text = { Text(id) },
                onClick = {
                  Engine.setMuseModel(id)
                  expanded = false
                },
            )
          }
        }
      }
      TextButton(onClick = { Engine.clearMuseKey() }) { Text("Удалить ключ Muse AI") }
    } else {
      var keyDraft by remember { mutableStateOf("") }
      OutlinedTextField(
          value = keyDraft,
          onValueChange = { keyDraft = it },
          label = { Text("MODEL_API_KEY с dev.meta.ai") },
          singleLine = true,
          visualTransformation = PasswordVisualTransformation(),
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
          modifier = Modifier.fillMaxWidth(),
      )
      Button(
          onClick = {
            Engine.setMuseKey(keyDraft)
            keyDraft = ""
          },
          enabled = keyDraft.isNotBlank(),
      ) {
        Text("Сохранить ключ Muse AI")
      }
    }
    var endpointDraft by remember(state.museEndpoint) { mutableStateOf(state.museEndpoint) }
    OutlinedTextField(
        value = endpointDraft,
        onValueChange = {
          endpointDraft = it
          Engine.setMuseEndpoint(it)
        },
        label = { Text("URL Responses API") },
        supportingText = {
          Text("По умолчанию: https://api.meta.ai/v1/responses (можно указать свой совместимый URL).")
        },
        singleLine = true,
        enabled = !state.running,
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        "Примечание: потребительская подписка muse.ai для очков сейчас в закрытой бете (США), " +
            "поэтому сторонние приложения подключаются через API-ключ Meta Model API (dev.meta.ai).",
        style = MaterialTheme.typography.bodySmall,
    )
  }
}

@Composable
private fun McpSection(state: UiState) {
  Section("3. Telegram / VPS MCP (необязательно)") {
    var urlDraft by remember(state.mcpUrl) { mutableStateOf(state.mcpUrl) }
    var tokenDraft by remember { mutableStateOf("") }
    Text(
        "Подключите MCP-сервер (например visor-telegram-mcp), чтобы сохранять заметки, " +
            "фото, переводы и подробные ответы сразу в Telegram.",
        style = MaterialTheme.typography.bodySmall,
    )
    OutlinedTextField(
        value = urlDraft,
        onValueChange = { urlDraft = it },
        label = { Text("URL MCP-сервера") },
        placeholder = { Text("https://ваш-vps.example/mcp") },
        singleLine = true,
        enabled = !state.running,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = tokenDraft,
        onValueChange = { tokenDraft = it },
        label = {
          Text(
              if (state.mcpTokenSet) "Bearer-токен (сохранён; введите для замены)"
              else "Bearer-токен",
          )
        },
        singleLine = true,
        enabled = !state.running,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(
          onClick = {
            Engine.setMcpConfig(urlDraft, tokenDraft)
            tokenDraft = ""
          },
          enabled = !state.mcpBusy && urlDraft.isNotBlank() && !state.running,
      ) {
        Text(if (state.mcpBusy) "Подключение..." else "Сохранить и подключить")
      }
      if (state.mcpUrl.isNotEmpty() || state.mcpTokenSet) {
        TextButton(
            onClick = {
              Engine.clearMcpConfig()
              urlDraft = ""
              tokenDraft = ""
            },
            enabled = !state.running,
        ) {
          Text("Очистить")
        }
      }
    }
    if (state.mcpStatus.isNotEmpty()) {
      StatusLine(state.mcpTools.isNotEmpty(), state.mcpStatus)
    }
    if (state.mcpTools.isNotEmpty()) {
      Text(
          "Инструменты: " + state.mcpTools.joinToString(", ") { it.name },
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSection(state: UiState, onNotificationAccess: () -> Unit) {
  Section("Настройки") {
    Text(
        "Меняйте настройки, когда диалог остановлен — они применятся при следующем запуске.",
        style = MaterialTheme.typography.bodySmall,
    )
    Text("Разрешение видеопотока", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      VideoStreamResolution.entries.forEach { res ->
        FilterChip(
            selected = state.videoQuality == res,
            onClick = { Engine.setVideoQuality(res) },
            enabled = !state.running,
            label = { Text(res.label) },
        )
      }
    }
    Text("Частота кадров (FPS)", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      listOf(7, 15, 24, 30).forEach { fps ->
        FilterChip(
            selected = state.videoFps == fps,
            onClick = { Engine.setVideoFps(fps) },
            enabled = !state.running,
            label = { Text("$fps fps") },
        )
      }
    }
    Text("Формат записи видео", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      VideoFormatOption.entries.forEach { fmt ->
        FilterChip(
            selected = state.videoFormat == fmt,
            onClick = { Engine.setVideoFormat(fmt) },
            enabled = !state.running,
            label = { Text(fmt.label) },
        )
      }
    }
    Text("Время записи видео", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      listOf(15 to "15 с", 30 to "30 с", 60 to "1 мин", 180 to "3 мин", 300 to "5 мин", 0 to "Без лимита").forEach { (sec, label) ->
        FilterChip(
            selected = state.recordingDurationSec == sec,
            onClick = { Engine.setRecordingDurationSec(sec) },
            enabled = !state.running,
            label = { Text(label) },
        )
      }
    }
    Text(
        "Управляет потоком и записью в MP4 на телефон (до 720p / 30 fps через Meta DAT SDK). " +
            "Настройки автономной записи в память самих очков задаются в Meta AI.",
        style = MaterialTheme.typography.bodySmall,
    )
    Text("Скорость озвучки (ChatGPT / Muse AI)", style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      listOf(0.9f to "0.9x", 1.0f to "1.0x", 1.1f to "1.1x", 1.3f to "1.3x").forEach { (spd, label) ->
        FilterChip(
            selected = kotlin.math.abs(state.ttsSpeed - spd) < 0.05f,
            onClick = { Engine.setTtsSpeed(spd) },
            enabled = !state.running,
            label = { Text(label) },
        )
      }
    }
    SettingSwitch(
        title = "Авто-сон камеры (Gemini Live)",
        subtitle = "Ставить видеопоток на паузу через 30 с тишины для экономии батареи очков.",
        checked = state.cameraAutoSleep,
        enabled = !state.running,
        onChange = { Engine.setCameraAutoSleep(it) },
    )
    SettingSwitch(
        title = "Режим ожидания жеста (экспериментально)",
        subtitle =
            "Запуск и остановка с очков. В Meta AI назначьте удержание дужки на «Музыка». " +
                "При запуске музыки на заблокированном экране приложение поставит её на паузу и запустит ассистента." +
                if (state.standbyAudio.isNotEmpty()) "\nОтслеживается: ${state.standbyAudio}" else "",
        checked = state.standby,
        enabled = true,
        onChange = { Engine.setStandby(it) },
    )
    if (!state.mediaAccess) {
      OutlinedButton(onClick = onNotificationAccess) { Text("Выдать доступ к уведомлениям") }
      Text(
          "Android требует это разрешение, чтобы видеть активный плеер (уведомления не читаются). " +
              "Если переключатель неактивен: Настройки → Приложения → Tupo Vision → ⋮ → Разрешить ограниченные настройки.",
          style = MaterialTheme.typography.bodySmall,
      )
    }
    OutlinedTextField(
        value = state.triggerPackage,
        onValueChange = { Engine.setTriggerPackage(it.trim()) },
        label = { Text("Пакет музыкального приложения") },
        supportingText = { Text("Spotify: com.spotify.music. Меняйте при выключенном ожидании.") },
        singleLine = true,
        enabled = !state.standby,
        modifier = Modifier.fillMaxWidth(),
    )
    SettingSwitch(
        title = "Микрофон очков",
        subtitle = "Выключите, если очки слышат хуже телефона — тогда слушает микрофон телефона.",
        checked = state.glassesMic,
        enabled = !state.running,
        onChange = { Engine.setGlassesMic(it) },
    )
    SettingSwitch(
        title = "Перебивание голосом",
        subtitle =
            "Только для Gemini Live. Выключите, если модель перебивает сама себя от эха.",
        checked = state.bargeIn,
        enabled = !state.running,
        onChange = { Engine.setBargeIn(it) },
    )
    SettingSwitch(
        title = "Фото вместо видеокадра",
        subtitle = "Для ChatGPT и Muse AI. Чётче для мелкого текста, но немного медленнее.",
        checked = state.photoMode,
        enabled = !state.running,
        onChange = { Engine.setPhotoMode(it) },
    )
    OutlinedTextField(
        value = state.language,
        onValueChange = { Engine.setLanguage(it.trim()) },
        label = { Text("Язык речи") },
        supportingText = {
          Text("Для ChatGPT и Muse AI: тег языка распознавания и озвучки, например ru-RU, en-US.")
        },
        singleLine = true,
        enabled = !state.running,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.wakeWord,
        onValueChange = { Engine.setWakeWord(it) },
        label = { Text("Ключевое слово (необязательно)") },
        supportingText = {
          Text("Для ChatGPT и Muse AI: отвечать только на фразы с этим словом.")
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
  }
}

@Composable
private fun LogSection(state: UiState, onCopyLog: () -> Unit) {
  Section("Журнал") {
    TextButton(onClick = onCopyLog) { Text("Скопировать журнал") }
    Text(
        state.log.takeLast(60).joinToString("\n"),
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    )
  }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
  Card(modifier = Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      content()
    }
  }
}

@Composable
private fun StatusLine(ok: Boolean, text: String) {
  Text(
      (if (ok) "✓ " else "○ ") + text,
      color = if (ok) Accent else MaterialTheme.colorScheme.onSurfaceVariant,
  )
}

@Composable
private fun SettingSwitch(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
  Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(title)
      Text(subtitle, style = MaterialTheme.typography.bodySmall)
    }
    Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
  }
}
