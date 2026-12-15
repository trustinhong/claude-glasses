package com.trustinhong.claudeglasses

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.DeviceCompatibility
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.types.DonState
import com.meta.wearable.dat.core.types.HingeState
import com.meta.wearable.dat.core.types.LinkState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.trustinhong.claudeglasses.claude.ClaudeApiException
import com.trustinhong.claudeglasses.claude.ClaudeChat
import com.trustinhong.claudeglasses.claude.ClaudeModel
import com.trustinhong.claudeglasses.glasses.GlassesCamera
import com.trustinhong.claudeglasses.voice.Heard
import com.trustinhong.claudeglasses.voice.VoiceIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/** 연결 안내 아래에 보여 줄 버튼 */
enum class FixAction(val label: String) {
  RECONNECT("처음부터 다시 연결"),
  GLASSES_TOOL_UPDATE("안경 도구 다시 설치"),
  FIRMWARE_UPDATE("안경 업데이트"),
  RESTART_APP("앱 다시 시작"),
}

/** 클로드와 안경이 왜 연결되지 않았는지 쉬운 말로 */
data class LinkHint(val text: String, val action: FixAction? = null)

enum class Phase {
  IDLE,
  LISTENING,
  THINKING,
  SPEAKING,
}

class ChatItem(
    val fromUser: Boolean,
    val text: String,
    val withPhoto: Boolean = false,
    /** 같이 보낸 사진 (채팅창에 보여 줍니다) */
    val image: ByteArray? = null,
)

data class UiState(
    val hasApiKey: Boolean = false,
    val sdkReady: Boolean = false,
    val registration: RegistrationState = RegistrationState.UNAVAILABLE,
    val cameraOn: Boolean = false,
    val cameraBusy: Boolean = false,
    val continuous: Boolean = true,
    val model: ClaudeModel = ClaudeModel.OPUS,
    val phase: Phase = Phase.IDLE,
    val partial: String = "",
    val messages: List<ChatItem> = emptyList(),
    val notice: String? = null,
    val usingGlassesMic: Boolean = false,
    /** 설정: 안경 마이크로 들을지 (끄면 휴대폰 마이크) */
    val useGlassesMic: Boolean = true,
    /** 안경 모드: 화면이 꺼져도 동작 + 안경 터치로 시작 */
    val glassesMode: Boolean = true,
    /** 카메라 점검 결과 (설정 화면에 표시) */
    val cameraTest: String? = null,
    val cameraTesting: Boolean = false,
    /** 안경 사진 버튼 연결 상태 (설정 화면에 표시) */
    val buttonLink: String = "꺼짐",
    /** 방금 올라온 사진이 "어떻게 할까요?" 답을 기다리는 중 (사진 버튼을 보여 줍니다) */
    val photoPending: Boolean = false,
    /** 연결이 안 될 때 어디서 막혔는지 (null이면 문제 없음) */
    val linkHint: LinkHint? = null,
    /** '처음부터 다시 연결' 진행 중 */
    val reconnecting: Boolean = false,
)

/** 사진 아래에 뜨는 버튼. 누르면 정해 둔 부탁을 사진과 함께 클로드에게 보냅니다. */
enum class PhotoAction(val label: String, val prompt: String) {
  SOLVE("문제 풀기", "이 사진에 있는 문제를 풀어 주세요. 답을 먼저 말하고, 핵심 풀이를 서너 문장으로 말해 주세요."),
  READ("읽어 주기", "이 사진에 적힌 글을 있는 그대로 읽어 주세요. 설명은 덧붙이지 마세요."),
  TRANSLATE("번역", "이 사진에 적힌 글을 한국어로 번역해 주세요. 이미 한국어면 영어로 옮겨 주세요."),
  DESCRIBE("설명", "이 사진에 무엇이 보이는지, 어떤 장면인지 두세 문장으로 설명해 주세요."),
}

/**
 * 앱의 두뇌: 듣기 → Claude에게 묻기 → 읽어 주기.
 * 화면이 꺼져도 계속 동작하도록 화면(Activity)과 분리된 앱 전체 객체로 둡니다.
 */
class Assistant(private val app: Application) {
  companion object {
    private const val TAG = "Assistant"
    private const val PREFS = "settings"
    private const val KEY_API = "anthropic_api_key"
    private const val KEY_CONTINUOUS = "continuous"
    private const val KEY_MODEL = "model"
    private const val KEY_GLASSES_MODE = "glasses_mode"
    /** 올라온 사진은 이 시간 동안만 다음 질문에 붙습니다. */
    private const val PHOTO_KEEP_MS = 5 * 60_000L
    private val VISUAL_WORDS =
        listOf("이거", "이게", "저거", "저게", "이건", "저건", "이것", "저것", "여기", "보여", "보이는", "봐 봐", "봐봐", "좀 봐", "읽어", "사진", "화면", "문제 풀", "이 문제", "무슨 글", "뭐라고 써", "뭐라고 적")
    private val STOP_WORDS = setOf("그만", "끝", "종료", "그만해", "끝내", "대화 끝", "됐어")
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  private val voice = VoiceIO(app, prefs)
  val voiceSettings = voice.settings
  private var lastTrigger = 0L
  private val camera = GlassesCamera()
  private var chat: ClaudeChat? = null
  private var talkJob: Job? = null
  private var cameraJob: Job? = null
  private var tickJob: Job? = null
  private var pendingPhoto: ByteArray? = null
  private var pendingPhotoAt = 0L
  private var pendingExpiry: Job? = null

  /** 방금 찍은 사진을 채팅창에 올리고, 무엇을 할지 답을 기다립니다. */
  private fun holdPhoto(jpeg: ByteArray) {
    pendingPhoto = jpeg
    pendingPhotoAt = System.currentTimeMillis()
    _ui.update {
      it.copy(
          messages = it.messages + ChatItem(true, "안경으로 찍은 사진", true, jpeg),
          photoPending = true,
      )
    }
    pendingExpiry?.cancel()
    pendingExpiry =
        scope.launch {
          kotlinx.coroutines.delay(PHOTO_KEEP_MS)
          dropPhoto()
        }
  }

  private fun dropPhoto() {
    pendingExpiry?.cancel()
    pendingExpiry = null
    pendingPhoto = null
    _ui.update { it.copy(photoPending = false) }
  }

  /** 기다리던 사진을 꺼내 씁니다 (한 번만). 너무 오래된 사진은 버립니다. */
  private fun takePhoto(): ByteArray? {
    val photo = pendingPhoto
    val fresh = System.currentTimeMillis() - pendingPhotoAt < PHOTO_KEEP_MS
    dropPhoto()
    return if (fresh) photo else null
  }

  /** 사진 아래 버튼을 눌렀을 때. */
  fun onPhotoAction(action: PhotoAction) {
    if (pendingPhoto == null) return
    if (_ui.value.phase != Phase.IDLE) stopTalking()
    startTalking(typed = action.prompt, label = action.label)
  }

  private val _ui =
      MutableStateFlow(
          UiState(
              hasApiKey = !prefs.getString(KEY_API, null).isNullOrBlank(),
              continuous = prefs.getBoolean(KEY_CONTINUOUS, true),
              useGlassesMic = prefs.getBoolean(com.trustinhong.claudeglasses.voice.KEY_USE_GLASSES_MIC, true),
              model = ClaudeModel.fromId(prefs.getString(KEY_MODEL, null)),
              glassesMode = prefs.getBoolean(KEY_GLASSES_MODE, true),
          )
      )
  val ui: StateFlow<UiState> = _ui.asStateFlow()

  // ---------- 설정 ----------

  fun saveApiKey(key: String) {
    val trimmed = key.trim()
    prefs.edit().putString(KEY_API, trimmed).apply()
    chat = null
    _ui.update { it.copy(hasApiKey = trimmed.isNotEmpty(), notice = if (trimmed.isNotEmpty()) "API 키를 저장했어요." else null) }
  }

  /** 모델을 바꾸면 새 대화로 시작합니다. */
  fun setModel(model: ClaudeModel) {
    if (model == _ui.value.model) return
    prefs.edit().putString(KEY_MODEL, model.id).apply()
    stopTalking()
    chat = null
    _ui.update { it.copy(model = model, messages = emptyList(), notice = "${model.label}(으)로 바꿨어요. 새 대화로 시작합니다.") }
  }

  fun setGlassesMode(on: Boolean) {
    prefs.edit().putBoolean(KEY_GLASSES_MODE, on).apply()
    _ui.update { it.copy(glassesMode = on) }
    refreshButtonLink()
  }

  private var lastSwipe = 0L

  /**
   * 안경 조작 → 동작 (대표님이 정한 규칙)
   * - 사진 버튼 한 번: 메타가 사진을 찍음. "사진"이라고 알려 줌
   * - 사진 버튼 길게: 메타가 동영상을 찍음. "동영상"이라고 알려 줌
   * - 옆면 두 번 톡톡: 클로드에게 사진 보내기
   * - 옆면 쓸기: 클로드와 대화하기
   */
  private fun onGlassesInput(kind: String) {
    when (kind) {
      "capture_short" -> if (_ui.value.phase == Phase.IDLE) scope.launch { voice.speak("사진") }
      "capture_hold" -> if (_ui.value.phase == Phase.IDLE) scope.launch { voice.speak("동영상") }
      "touch_double" -> onPhotoShortcut()
      "touch_swipe" -> {
        // 한 번 쓸 때 신호가 여러 개 올 수 있어서 1.5초 안의 반복은 무시합니다.
        val now = System.currentTimeMillis()
        if (now - lastSwipe > 1500) {
          lastSwipe = now
          onTalkButton()
        }
      }
    }
  }

  private var linkJob: Job? = null
  @Volatile private var fastRetryUntil = 0L
  private var btReceiverOn = false

  /** 휴대폰 블루투스가 다시 켜지면 30초 동안 자주 안경에 붙어 봅니다 (메타 도구가 연결을 다시 시도하지 않는 문제 대응). */
  private fun watchBluetooth(context: Context) {
    if (btReceiverOn) return
    btReceiverOn = true
    val receiver =
        object : android.content.BroadcastReceiver() {
          override fun onReceive(c: Context, i: android.content.Intent) {
            val st = i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, -1)
            if (st == android.bluetooth.BluetoothAdapter.STATE_ON) {
              fastRetryUntil = System.currentTimeMillis() + 30_000L
              scope.launch {
                kotlinx.coroutines.delay(500)
                linkJob?.cancel()
                linkJob = null
                refreshButtonLink()
              }
            }
          }
        }
    try {
      val filter = android.content.IntentFilter(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
      if (android.os.Build.VERSION.SDK_INT >= 33) {
        context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
      } else {
        context.applicationContext.registerReceiver(receiver, filter)
      }
    } catch (e: Exception) {
      Log.w(TAG, "bt receiver", e)
    }
  }
  private var announcedLive: Boolean? = null
  private var lostJob: Job? = null

  /**
   * 클로드와 안경의 연결 상태가 바뀌면 안경에서 말로 알려 줍니다.
   * 대화할 때마다 연결이 잠깐 끊겼다 다시 붙기 때문에, 20초 넘게 끊겨 있을 때만 "끊겼어요"라고 말합니다.
   */
  private fun announceLink(live: Boolean) {
    if (live) {
      lostJob?.cancel()
      lostJob = null
      if (announcedLive != true) {
        announcedLive = true
        scope.launch { if (_ui.value.phase == Phase.IDLE) voice.speak("클로드 준비됐어요.") }
      }
    } else if (announcedLive == true && lostJob == null) {
      lostJob =
          scope.launch {
            kotlinx.coroutines.delay(20_000)
            lostJob = null
            if (!camera.isButtonLinkAlive() && _ui.value.phase == Phase.IDLE) {
              announcedLive = false
              voice.speak(
                  if (_ui.value.glassesMode) "클로드 연결이 끊겼어요." else "클로드를 껐어요. 이제 메타만 들어요.")
            }
          }
    }
  }

  /**
   * 안경 모드가 켜져 있으면 안경과의 연결을 계속 유지해서, 안경 사진 버튼을 누르면 바로 알 수 있게 합니다.
   * 대화 중(안경 마이크 사용 중)에는 연결이 끊길 수 있어서, 쉬는 동안 알아서 다시 연결합니다.
   */
  private fun refreshButtonLink() {
    val want =
        _ui.value.glassesMode &&
            _ui.value.sdkReady &&
            _ui.value.registration == RegistrationState.REGISTERED
    camera.keepLink = want
    if (!want) {
      linkJob?.cancel()
      linkJob = null
      if (_ui.value.phase == Phase.IDLE && cameraJob == null) camera.shutdown()
      return
    }
    if (linkJob?.isActive == true) return
    camera.onInput = { kind -> onGlassesInput(kind) }
    linkJob =
        scope.launch {
          var wait = 3_000L
          while (true) {
            val idle = _ui.value.phase == Phase.IDLE && cameraJob == null && !_ui.value.cameraTesting && !_ui.value.cameraBusy
            if (idle && !camera.isButtonLinkAlive()) {
              val err =
                  try {
                    camera.startButtonLink()
                  } catch (e: CancellationException) {
                    throw e
                  } catch (e: Exception) {
                    e.message ?: "오류"
                  }
              wait = if (err == null) 3_000L else minOf(wait * 2, 10_000L)
            }
            // 블루투스를 막 다시 켰을 때는 안경이 잠깐 신호를 보내서, 그 사이에 자주 붙어 봅니다.
            kotlinx.coroutines.delay(if (System.currentTimeMillis() < fastRetryUntil) 1_000L else wait)
          }
        }
  }

  fun setUseGlassesMic(on: Boolean) {
    prefs.edit().putBoolean(com.trustinhong.claudeglasses.voice.KEY_USE_GLASSES_MIC, on).apply()
    _ui.update { it.copy(useGlassesMic = on) }
  }

  fun setContinuous(on: Boolean) {
    prefs.edit().putBoolean(KEY_CONTINUOUS, on).apply()
    _ui.update { it.copy(continuous = on) }
  }

  fun showBatteryHint() =
      notice("화면이 꺼지면 멈출 때: 설정 → 애플리케이션 → Claude 안경 → 배터리 → '제한 없음'으로 바꿔 주세요.")

  fun clearNotice() = _ui.update { it.copy(notice = null) }

  private fun notice(msg: String) = _ui.update { it.copy(notice = msg) }

  // ---------- Meta 안경 연결 ----------

  /** 안드로이드 권한이 허용된 뒤 Meta SDK를 시작합니다. */
  fun onAndroidPermissionsGranted(context: Context) {
    if (_ui.value.sdkReady) return
    val result =
        try {
          Wearables.initialize(context)
        } catch (e: Exception) {
          Log.e(TAG, "Wearables.initialize failed", e)
          notice("Meta 안경 도구를 시작하지 못했어요: ${e.message}")
          return
        }
    result
        .onSuccess {
          _ui.update { it.copy(sdkReady = true) }
          scope.launch {
            Wearables.registrationState.collect { state ->
              _ui.update { it.copy(registration = state) }
              onRegistrationChanged(state)
              refreshButtonLink()
            }
          }
          startDiagnosis()
          watchBluetooth(context)
          scope.launch {
            camera.linkStatus.collect { st ->
              _ui.update { it.copy(buttonLink = st) }
              announceLink(st.startsWith("켜짐"))
            }
          }
        }
        .onFailure { e, _ -> notice("Meta 안경 도구를 시작하지 못했어요: ${e.description}") }
  }

  fun onAndroidPermissionsDenied() =
      notice("마이크와 블루투스 권한이 있어야 안경으로 대화할 수 있어요. 앱 설정에서 허용해 주세요.")

  fun connectGlasses(activity: Activity) {
    if (!_ui.value.sdkReady) {
      notice("먼저 권한을 허용해 주세요.")
      return
    }
    // 이미 연결돼 있는데 다시 등록하면 안경이 카메라 연결을 거부하는 문제가 있어서 막습니다.
    // (연결이 망가졌을 때는 '처음부터 다시 연결'을 씁니다.)
    if (_ui.value.registration == RegistrationState.REGISTERED) {
      notice("이미 안경과 연결돼 있어요.")
      return
    }
    Wearables.startRegistration(activity)
  }

  // ---------- 연결 진단과 '처음부터 다시 연결' ----------

  private var resumedActivity: java.lang.ref.WeakReference<Activity>? = null
  /** '처음부터 다시 연결' 중: 해제가 끝나면 바로 다시 등록합니다. */
  private var registerAfterUnregister = false
  private var reconnectJob: Job? = null
  private var sdkReadyAt = 0L

  fun onActivityResumed(activity: Activity) {
    resumedActivity = java.lang.ref.WeakReference(activity)
    maybeRegisterAgain()
    if (!wakingMeta) scheduleMetaWakeCheck()
  }

  fun onActivityPaused() {
    resumedActivity = null
  }

  // ---------- 잠든 Meta AI 앱 깨우기 ----------
  // 클로드 안경 앱은 늘 Meta AI 앱을 거쳐 안경과 이야기합니다. 삼성 폰이 Meta AI 앱을 재우면 연결이 안 돼서,
  // 앱을 열었는데 안경이 안 잡히면 Meta AI 앱을 잠깐 열었다가 자동으로 돌아옵니다.

  private var metaWakeJob: Job? = null
  @Volatile private var wakingMeta = false
  private var lastMetaWake = 0L

  private fun scheduleMetaWakeCheck() {
    metaWakeJob?.cancel()
    metaWakeJob =
        scope.launch {
          kotlinx.coroutines.delay(6_000)
          if (shouldWakeMeta()) wakeMeta()
        }
  }

  private fun shouldWakeMeta(): Boolean {
    val ui = _ui.value
    if (!ui.sdkReady || ui.registration != RegistrationState.REGISTERED || !ui.glassesMode) return false
    if (ui.reconnecting || ui.phase != Phase.IDLE || cameraJob != null) return false
    if (camera.isButtonLinkAlive() || ui.buttonLink.contains("중")) return false
    if (System.currentTimeMillis() - lastMetaWake < 5 * 60_000L) return false
    if (!bluetoothOn()) return false
    val d = firstDevice()
    return d == null || d.linkState != LinkState.CONNECTED || camera.lastSessionError == DeviceSessionError.NO_ELIGIBLE_DEVICE
  }

  private fun wakeMeta() {
    val activity = resumedActivity?.get() ?: return
    val pm = app.packageManager
    val metaIntent =
        listOf("com.facebook.stella", "com.facebook.stella_debug").firstNotNullOfOrNull {
          pm.getLaunchIntentForPackage(it)
        } ?: return
    lastMetaWake = System.currentTimeMillis()
    wakingMeta = true
    android.widget.Toast.makeText(app, "메타 AI 앱을 깨우는 중이에요. 곧 돌아와요.", android.widget.Toast.LENGTH_SHORT).show()
    try {
      activity.startActivity(metaIntent)
    } catch (e: Exception) {
      Log.w(TAG, "Meta AI launch failed", e)
      wakingMeta = false
      return
    }
    scope.launch {
      kotlinx.coroutines.delay(3_000)
      // 클로드 안경 앱을 다시 앞으로 가져옵니다.
      try {
        app.startActivity(
            android.content.Intent(app, MainActivity::class.java)
                .addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
      } catch (e: Exception) {
        Log.w(TAG, "return to app failed", e)
      }
      kotlinx.coroutines.delay(1_500)
      wakingMeta = false
      // 기다리던 재연결을 바로 다시 시도합니다.
      linkJob?.cancel()
      linkJob = null
      refreshButtonLink()
    }
  }

  private fun onRegistrationChanged(state: RegistrationState) {
    if (state == RegistrationState.REGISTERED && !registerAfterUnregister && _ui.value.reconnecting) {
      // 다시 등록까지 끝났습니다.
      reconnectJob?.cancel()
      reconnectJob = null
      _ui.update { it.copy(reconnecting = false) }
      camera.shutdown()
    }
    maybeRegisterAgain()
  }

  private fun maybeRegisterAgain() {
    if (!registerAfterUnregister) return
    if (_ui.value.registration != RegistrationState.AVAILABLE) return
    val activity = resumedActivity?.get() ?: return
    registerAfterUnregister = false
    Wearables.startRegistration(activity)
  }

  /**
   * 연결이 망가졌을 때(메타 쪽 연결 기록이 사라짐 등) 쓰는 버튼.
   * 메타 등록을 해제했다가 바로 다시 등록합니다. 해제가 안 먹히면(메타 쪽 버그) 바로 다시 등록을 시도합니다.
   */
  fun reconnectFromScratch(activity: Activity) {
    if (!_ui.value.sdkReady || _ui.value.reconnecting) return
    setCamera(false) { PermissionStatus.Denied }
    linkJob?.cancel()
    linkJob = null
    camera.keepLink = false
    camera.shutdown()
    announcedLive = null
    _ui.update { it.copy(reconnecting = true, linkHint = LinkHint("메타 AI 앱에서 연결을 다시 하는 중이에요. 메타 화면이 뜨면 '해제', 그다음 '허용'을 눌러 주세요.")) }
    if (_ui.value.registration == RegistrationState.REGISTERED) {
      registerAfterUnregister = true
      Wearables.startUnregistration(activity)
    } else {
      registerAfterUnregister = false
      Wearables.startRegistration(activity)
    }
    reconnectJob?.cancel()
    reconnectJob =
        scope.launch {
          kotlinx.coroutines.delay(20_000)
          if (registerAfterUnregister && _ui.value.registration == RegistrationState.REGISTERED) {
            // 메타 쪽에서 해제가 되지 않았습니다(알려진 메타 버그). 등록을 바로 다시 요청해 봅니다.
            registerAfterUnregister = false
            resumedActivity?.get()?.let { Wearables.startRegistration(it) }
          }
          kotlinx.coroutines.delay(40_000)
          if (_ui.value.reconnecting) {
            _ui.update { it.copy(reconnecting = false) }
            refreshButtonLink()
          }
        }
  }

  /** 안경에 필요한 업데이트 화면(Meta AI 앱)을 엽니다. */
  fun openFix(action: FixAction, activity: Activity) {
    when (action) {
      FixAction.RECONNECT -> reconnectFromScratch(activity)
      FixAction.GLASSES_TOOL_UPDATE ->
          Wearables.openDATGlassesAppUpdate(activity).onFailure { e, _ -> notice("메타 AI 앱을 열지 못했어요: ${e.description}") }
      FixAction.FIRMWARE_UPDATE ->
          Wearables.openFirmwareUpdate(activity).onFailure { e, _ -> notice("메타 AI 앱을 열지 못했어요: ${e.description}") }
      FixAction.RESTART_APP -> restartApp(activity)
    }
  }

  /**
   * 앱을 완전히 껐다가 다시 켭니다. 메타 도구는 안경 연결에 한 번 실패하면 앱이 꺼질 때까지 다시 시도하지 않아서
   * (메타 알려진 문제), 다시 켜면 처음부터 새로 연결합니다.
   */
  private fun restartApp(activity: Activity) {
    val intent =
        android.content.Intent(activity, MainActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
    activity.startActivity(intent)
    activity.finishAffinity()
    try {
      AssistantService.stop(activity)
    } catch (e: Exception) {}
    android.os.Process.killProcess(android.os.Process.myPid())
  }

  private fun bluetoothOn(): Boolean =
      try {
        app.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true
      } catch (e: Exception) {
        true
      }

  /** 메타 도구가 보고 있는 안경 정보 (첫 번째 안경) */
  private fun firstDevice(): com.meta.wearable.dat.core.types.Device? =
      try {
        Wearables.devices.value.firstNotNullOfOrNull { id -> Wearables.devicesMetadata[id]?.value }
      } catch (e: Exception) {
        null
      }

  /** 2초마다 연결 상태를 살펴서, 안 될 때는 어디서 막혔는지 쉬운 말로 화면에 보여 줍니다. */
  private fun startDiagnosis() {
    sdkReadyAt = System.currentTimeMillis()
    scope.launch {
      while (true) {
        val hint = if (_ui.value.reconnecting) _ui.value.linkHint else diagnose()
        if (hint != _ui.value.linkHint) _ui.update { it.copy(linkHint = hint) }
        kotlinx.coroutines.delay(2_000)
      }
    }
  }

  private fun diagnose(): LinkHint? {
    val ui = _ui.value
    if (!ui.sdkReady || ui.registration != RegistrationState.REGISTERED) return null
    if (camera.isButtonLinkAlive() || !ui.glassesMode) return null
    // 앱을 막 켰을 때는 메타 도구가 안경을 찾는 데 몇 초 걸립니다.
    if (System.currentTimeMillis() - sdkReadyAt < 8_000) return null
    if (!bluetoothOn()) return LinkHint("휴대폰 블루투스가 꺼져 있어요. 블루투스를 켜 주세요.")
    val ids =
        try {
          Wearables.devices.value
        } catch (e: Exception) {
          emptySet()
        }
    if (ids.isEmpty()) {
      return LinkHint(
          "메타 AI 앱 쪽에서 이 앱과 안경의 연결 기록이 사라졌어요. (안경을 다른 폰에서 풀고 다시 연결하면 자주 생겨요) 아래 버튼을 눌러 주세요.",
          FixAction.RECONNECT,
      )
    }
    val d = firstDevice()
    val err = camera.lastSessionError
    if (err == DeviceSessionError.DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED || err == DeviceSessionError.DWA_UNAVAILABLE) {
      return LinkHint("안경 속 개발자 도구를 다시 설치해야 해요. 아래 버튼을 누르면 메타 AI 앱이 열려요.", FixAction.GLASSES_TOOL_UPDATE)
    }
    if (d != null) {
      when (d.compatibility) {
        DeviceCompatibility.DEVICE_UPDATE_REQUIRED ->
            return LinkHint("안경 소프트웨어 업데이트가 필요해요. 안경을 충전기에 꽂고 업데이트해 주세요.", FixAction.FIRMWARE_UPDATE)
        DeviceCompatibility.SDK_UPDATE_REQUIRED ->
            return LinkHint("메타 도구가 새로 나와서 클로드 안경 앱을 고쳐야 해요. 이 화면을 찍어 클로드에게 보내 주세요.")
        else -> {}
      }
      when (d.linkState) {
        LinkState.DISCONNECTED ->
            return LinkHint(
                "안경과 연결되지 않았어요.\n① 먼저 메타 AI 앱 첫 화면을 보세요. '연결되지 않음'이면 안경 문제예요: 안경을 케이스에 넣었다 빼고, 아이폰 블루투스는 꺼 주세요.\n② 메타 AI 앱은 '연결됨'인데 여기만 회색이면: 이 앱을 켜 둔 채로 휴대폰 블루투스를 껐다가 3초 뒤 켜거나, 아래 버튼을 눌러 주세요.",
                FixAction.RESTART_APP,
            )
        LinkState.CONNECTING -> return LinkHint("안경과 블루투스로 연결하는 중이에요…")
        else -> {}
      }
      if (d.hingeState == HingeState.CLOSED) return LinkHint("안경 다리가 접혀 있어요. 펴 주세요.")
      if (d.donState == DonState.DOFFED) return LinkHint("안경을 쓰면 연결돼요.")
    }
    return when (err) {
      null -> null
      DeviceSessionError.NO_ELIGIBLE_DEVICE,
      DeviceSessionError.NOT_REGISTERED ->
          LinkHint(
              "안경은 보이는데 클로드가 쓸 수 없대요. 메타 AI 앱 → 설정 → 개발자 모드가 켜져 있는지 봐 주세요. 켜져 있으면 아래 버튼을 눌러 주세요.",
              FixAction.RECONNECT,
          )
      else -> LinkHint("안경 연결이 잘 안 돼요 ($err). 안경을 껐다 켜 보세요. 계속 안 되면 아래 버튼을 눌러 주세요.", FixAction.RECONNECT)
    }
  }

  /** 카메라 점검 화면에 메타 도구가 보는 안경 정보를 그대로 적습니다. */
  private fun deviceReport(): String {
    val ids =
        try {
          Wearables.devices.value
        } catch (e: Exception) {
          emptySet()
        }
    if (ids.isEmpty()) return "메타 도구가 보는 안경: 없음 (연결 기록이 비어 있어요)"
    val d = firstDevice() ?: return "메타 도구가 보는 안경: ${ids.size}개 (정보 없음)"
    return "메타 도구가 보는 안경: ${d.name} / 연결 ${d.linkState} / 호환 ${d.compatibility} / 펌웨어 ${d.firmwareInfo} / 배터리 ${d.batteryLevel}% / 착용 ${d.donState} / 다리 ${d.hingeState}" +
        (camera.lastSessionError?.let { "\n마지막 연결 오류: $it" } ?: "")
  }

  fun disconnectGlasses(activity: Activity) {
    setCamera(false) { PermissionStatus.Denied }
    linkJob?.cancel()
    linkJob = null
    camera.keepLink = false
    camera.shutdown()
    Wearables.startUnregistration(activity)
  }

  fun setCamera(on: Boolean, requestPermission: suspend (Permission) -> PermissionStatus) {
    if (!on) {
      camera.stop()
      _ui.update { it.copy(cameraOn = false, cameraBusy = false) }
      return
    }
    if (_ui.value.registration != RegistrationState.REGISTERED) {
      notice("먼저 '안경 연결' 버튼으로 Meta AI 앱과 연결해 주세요.")
      return
    }
    _ui.update { it.copy(cameraBusy = true) }
    scope.launch {
      // 한 번 켜 보면서 권한과 연결을 확인한 뒤 바로 끕니다. 실제로는 질문할 때만 잠깐 켜집니다.
      val error = camera.start(requestPermission)
      camera.stop()
      _ui.update { it.copy(cameraBusy = false, cameraOn = error == null) }
      notice(error ?: "준비됐어요. 이제 질문할 때만 안경 카메라가 잠깐 켜져요.")
    }
  }

  /** 카메라 점검: 단계마다 무엇이 되고 안 되는지 화면에 적어 줍니다. */
  fun runCameraTest(requestPermission: suspend (Permission) -> PermissionStatus) {
    if (_ui.value.cameraTesting || _ui.value.phase != Phase.IDLE) return
    scope.launch {
      val lines = mutableListOf<String>()
      fun show(done: Boolean = false) =
          _ui.update { it.copy(cameraTest = lines.joinToString("\n"), cameraTesting = !done) }
      lines += "앱 빌드: ${try { app.packageManager.getPackageInfo(app.packageName, 0).longVersionCode } catch (e: Exception) { 0 }}"
      lines += "SDK 준비: ${if (_ui.value.sdkReady) "예" else "아니오"} / 등록 상태: ${_ui.value.registration}"
      lines += "휴대폰 블루투스: ${if (bluetoothOn()) "켜짐" else "꺼짐"}"
      if (_ui.value.sdkReady) lines += deviceReport()
      show()
      val t0 = System.currentTimeMillis()
      val error =
          try {
            camera.start(requestPermission)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            "예외 ${e.javaClass.simpleName}: ${e.message}"
          }
      val sec = (System.currentTimeMillis() - t0) / 1000.0
      if (error != null) {
        lines += "안경 카메라 켜기: 실패 (${sec}초) → $error"
      } else {
        lines += "안경 카메라 켜기: 성공 (${sec}초)"
        show()
        val shot =
            try {
              camera.captureJpeg()
            } catch (e: Exception) {
              lines += "사진 찍기 예외: ${e.message}"
              null
            }
        lines += if (shot != null) "사진 찍기: 성공 (${shot.size / 1024}KB)" else "사진 찍기: 실패"
      }
      camera.stop()
      show(done = true)
    }
  }

  // ---------- 대화 ----------

  fun newConversation() {
    stopTalking()
    chat?.reset()
    dropPhoto()
    _ui.update { it.copy(messages = emptyList(), partial = "") }
  }

  /** 화면에서 글로 입력한 질문을 보냅니다 (올라온 사진에 대해 이어서 물을 때 등). */
  fun sendText(text: String) {
    val q = text.trim()
    if (q.isEmpty()) return
    if (_ui.value.phase != Phase.IDLE) stopTalking()
    startTalking(typed = q)
  }

  /** 큰 버튼: 쉬고 있으면 대화 시작, 대화 중이면 멈춤. */
  fun onTalkButton() {
    if (_ui.value.phase == Phase.IDLE) startTalking() else stopTalking()
  }

  fun stopTalking() {
    val wasActive = _ui.value.phase != Phase.IDLE
    talkJob?.cancel()
    stopTicking()
    cameraJob?.let {
      it.cancel()
      camera.stop()
    }
    cameraJob = null
    talkJob = null
    voice.cancelListening()
    voice.stopSpeaking()
    voice.holdSpeaker(false)
    _ui.update { it.copy(phase = Phase.IDLE, partial = "") }
    if (wasActive) tone(ToneGenerator.TONE_PROP_NACK, 200) // "뚝" 멈췄다는 소리
  }

  private fun ensureChat(): ClaudeChat? {
    chat?.let { return it }
    val key = prefs.getString(KEY_API, null)
    if (key.isNullOrBlank()) {
      notice("먼저 Claude API 키를 입력해 주세요.")
      return null
    }
    return ClaudeChat(key, _ui.value.model).also { chat = it }
  }

  /** 안경을 두 번 톡톡 치거나 화면의 카메라 버튼을 눌렀을 때: 앱이 직접 사진을 찍고, 무엇을 할지 물어봅니다. */
  fun onPhotoShortcut() {
    if (_ui.value.phase != Phase.IDLE) return
    if (_ui.value.registration != RegistrationState.REGISTERED) {
      notice("먼저 안경을 연결해 주세요.")
      return
    }
    _ui.update { it.copy(phase = Phase.THINKING, partial = "") }
    voice.holdSpeaker(true)
    scope.launch { voice.speak("클로드에게 사진") }
    val job =
        scope.launch {
          var jpeg: ByteArray? = null
          var error: String? = null
          try {
            error = camera.start { PermissionStatus.Denied }
            if (error != null) {
              kotlinx.coroutines.delay(1500)
              error = camera.start { PermissionStatus.Denied }
            }
            if (error == null) jpeg = camera.captureJpeg()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            error = e.message
          } finally {
            camera.stop()
          }
          cameraJob = null
          _ui.update { it.copy(phase = Phase.IDLE) }
          if (jpeg != null) {
            holdPhoto(jpeg)
            startTalking(askPhoto = true)
            if (talkJob?.isActive != true) voice.holdSpeaker(false)
          } else {
            notice("안경 사진 실패: ${error ?: "사진을 받지 못했어요"}")
            _ui.update { it.copy(phase = Phase.SPEAKING) }
            voice.speak("안경 카메라를 켜지 못했어요.")
            _ui.update { it.copy(phase = Phase.IDLE) }
            voice.holdSpeaker(false)
          }
        }
    cameraJob = job
  }

  private fun startTalking(typed: String? = null, label: String? = null, askPhoto: Boolean = false) {
    val currentChat = ensureChat() ?: return
    if (!voice.isRecognitionAvailable()) {
      notice("이 폰에서 음성 인식을 쓸 수 없어요. 'Google' 앱이 설치돼 있는지 확인해 주세요.")
      return
    }
    voice.holdSpeaker(true)
    talkJob =
        scope.launch {
          try {
            conversationLoop(currentChat, typed, label, askPhoto)
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Log.e(TAG, "conversation failed", e)
            notice("오류: ${e.message}")
          } finally {
            stopTicking()
            voice.holdSpeaker(false)
            _ui.update { it.copy(phase = Phase.IDLE, partial = "") }
          }
        }
  }

  private suspend fun conversationLoop(
      currentChat: ClaudeChat,
      typed: String? = null,
      label: String? = null,
      askPhoto: Boolean = false,
  ) {
    var firstRound = true
    while (true) {
      // 처음 불렀을 때는 말로 대답해서, 안경 터치가 Claude에게 닿았다는 걸 확실히 알려 줍니다.
      // 사진을 막 찍었을 때는 설명하지 않고 무엇을 할지 물어봅니다.
      if (firstRound && typed == null) {
        _ui.update { it.copy(phase = Phase.SPEAKING, partial = "") }
        voice.speak(if (askPhoto) "어떻게 할까요?" else "네, 말씀하세요.")
      }
      val heard: Heard =
          if (typed != null) {
            Heard.Text(typed) // 화면에서 글로 입력한 질문
          } else {
            _ui.update { it.copy(phase = Phase.LISTENING, partial = "") }
            voice
                .listen(
                    onPartial = { text -> _ui.update { it.copy(partial = text) } },
                    onReady = { beep() },
                )
                .also { _ui.update { it.copy(usingGlassesMic = voice.lastUsedGlassesMic) } }
          }

      val question =
          when (heard) {
            is Heard.Text -> heard.text.trim()
            Heard.Silence -> {
              _ui.update { it.copy(phase = Phase.SPEAKING, partial = "") }
              if (firstRound && askPhoto) voice.speak("사진은 남겨 둘게요. 필요하면 다시 불러 주세요.")
              else if (firstRound) voice.speak("잘 못 들었어요. 다시 톡 치고 말씀해 주세요.")
              else tone(ToneGenerator.TONE_PROP_NACK, 200)
              return
            }
            is Heard.Error -> {
              notice(heard.message)
              return
            }
          }

      if (question.replace(".", "").trim() in STOP_WORDS) {
        _ui.update { it.copy(phase = Phase.SPEAKING, partial = "") }
        voice.speak("네, 필요하면 또 불러 주세요.")
        return
      }

      firstRound = false
      // 생각하는 동안: 카메라가 켜져 있으면 지금 장면을 찍어서 같이 보냅니다.
      _ui.update { it.copy(phase = Phase.THINKING, partial = "") }
      tone(ToneGenerator.TONE_PROP_ACK, 150) // "알아들었어요" 소리
      startTicking()
      // 안경 마이크(블루투스 통화 연결)를 쓰는 동안 카메라를 켜면 안경이 카메라를 끊어 버려서,
      // 다 들은 다음에 카메라를 켭니다. 먼저 방금 안경으로 직접 찍은 사진이 있으면 그걸 씁니다.
      val recent = takePhoto()
      // 스위치가 켜져 있거나, "이거 뭐야"처럼 눈앞의 것을 묻는 말이면 카메라를 씁니다.
      val wantsCamera =
          recent == null && typed == null && (_ui.value.cameraOn ||
              (_ui.value.registration == RegistrationState.REGISTERED &&
                  VISUAL_WORDS.any { question.contains(it) }))
      val cameraWarmup =
          if (recent == null && wantsCamera) {
            scope
                .async {
                  // 안경 마이크 연결이 완전히 끊긴 뒤에 켜야 안경이 카메라를 받아 줍니다.
                  kotlinx.coroutines.delay(800)
                  camera.start { PermissionStatus.Denied }
                      ?.also { kotlinx.coroutines.delay(1500) }
                      ?.let { camera.start { PermissionStatus.Denied } } // 한 번 더 시도
                }
                .also { cameraJob = it }
          } else null
      var camError: String? = null
      val photo =
          if (recent != null) recent
          else if (cameraWarmup != null) {
            // 사진 한 장만 찍고 카메라는 바로 끕니다.
            try {
              camError =
                  withTimeoutOrNull(25_000) { cameraWarmup.await() ?: "" }
                      .let { if (it == null) "안경 카메라가 늦게 켜져요" else it.ifEmpty { null } }
              if (camError == null) camera.captureJpeg() else null
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              Log.e(TAG, "camera failed", e)
              camError = e.message ?: "카메라 오류"
              null
            } finally {
              cameraWarmup.cancel()
              camera.stop()
            }
          } else null
      if (cameraWarmup != null && photo == null) {
        Log.w(TAG, "camera: $camError")
        notice("안경 사진 실패: ${camError ?: "사진을 받지 못했어요"}")
        stopTicking()
        _ui.update { it.copy(phase = Phase.SPEAKING) }
        voice.speak("카메라를 켜지 못해서 말로만 물어볼게요.")
        _ui.update { it.copy(phase = Phase.THINKING) }
        startTicking()
      }
      _ui.update {
        it.copy(
            messages =
                it.messages +
                    ChatItem(
                        true,
                        label ?: question,
                        photo != null,
                        // 이미 채팅창에 올라온 사진은 또 보여 주지 않습니다.
                        if (recent != null) null else photo,
                    ))
      }

      // 답을 받는 대로 문장씩 바로 읽어 줍니다 (다 받을 때까지 기다리지 않아요).
      val sentences = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
      val speaking =
          scope.launch {
            var first = true
            for (sentence in sentences) {
              if (first) {
                first = false
                stopTicking()
                _ui.update { it.copy(phase = Phase.SPEAKING) }
              }
              voice.speak(sentence)
            }
          }
      try {
        val answer =
            try {
              withContext(Dispatchers.IO) {
                // 음성 인식이 헷갈린 다른 후보도 같이 보내면 Claude가 문맥으로 맞는 걸 고릅니다.
                val alts = (heard as? Heard.Text)?.alternatives.orEmpty()
                val q = if (alts.isEmpty()) question else "$question\n(음성 인식 다른 후보: ${alts.joinToString(" / ")})"
                currentChat.askStreaming(q, photo) { sentences.trySend(it) }
              }
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              stopTicking()
              Log.e(TAG, "Claude request failed", e)
              val msg = friendlyError(e)
              _ui.update { it.copy(messages = it.messages + ChatItem(false, "⚠️ $msg")) }
              sentences.trySend(msg)
              sentences.close()
              speaking.join()
              return
            }
        sentences.close()
        _ui.update { it.copy(messages = it.messages + ChatItem(false, answer)) }
        speaking.join()
        stopTicking()
      } finally {
        sentences.close()
        if (!speaking.isCompleted) speaking.cancel()
      }

      if (typed != null || !_ui.value.continuous) return
    }
  }

  private fun friendlyError(e: Exception): String =
      when {
        e is ClaudeApiException && e.status == 401 -> "API 키가 올바르지 않아요. 키를 다시 확인해 주세요."
        e is ClaudeApiException && e.status == 403 -> "이 API 키로는 사용할 수 없는 기능이에요."
        e is ClaudeApiException && e.status == 429 -> "요청이 너무 많아요. 잠시 후 다시 해 주세요."
        e is ClaudeApiException && e.status == 529 -> "Claude 서버가 바빠요. 잠시 후 다시 해 주세요."
        e is ClaudeApiException && e.message?.contains("credit", ignoreCase = true) == true ->
            "API 크레딧이 부족해요. 콘솔에서 충전해 주세요."
        e is ClaudeApiException -> "Claude 오류 ${e.status}: ${e.message}"
        e is java.io.IOException -> "인터넷 연결을 확인해 주세요."
        else -> "Claude에게 묻지 못했어요: ${e.message}"
      }

  /** 답을 기다리는 동안 3초마다 작은 "똑" 소리로 생각 중임을 알려 줍니다. */
  private fun startTicking() {
    tickJob?.cancel()
    tickJob =
        scope.launch {
          while (true) {
            kotlinx.coroutines.delay(3000)
            if (_ui.value.phase != Phase.THINKING) break
            tone(ToneGenerator.TONE_PROP_BEEP, 40, volume = 30)
          }
        }
  }

  private fun stopTicking() {
    tickJob?.cancel()
    tickJob = null
  }

  /** "이제 말하세요" 신호: 높은 소리 두 번. */
  private fun beep() {
    tone(ToneGenerator.TONE_PROP_BEEP2, 250, volume = 100)
  }

  private fun tone(type: Int, durationMs: Int, volume: Int = 90) {
    try {
      // 듣는 중에는 안경 마이크(통화 경로)가 켜져 있어서 통화 소리 경로로 내야 안경에서 들립니다.
      val stream =
          if (_ui.value.phase == Phase.LISTENING) AudioManager.STREAM_VOICE_CALL
          else AudioManager.STREAM_MUSIC
      ToneGenerator(stream, volume).apply {
        startTone(type, durationMs)
        scope.launch {
          kotlinx.coroutines.delay(durationMs + 300L)
          release()
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "tone failed", e)
    }
  }

  // ---------- 목소리 설정 ----------

  fun setTtsEngine(pkg: String) = voice.setEngine(pkg)

  fun setTtsVoice(name: String) = voice.setVoice(name)

  fun setTtsRate(rate: Float) = voice.setRate(rate)

  fun previewVoice() {
    if (_ui.value.phase != Phase.IDLE) return
    scope.launch { voice.speak("안녕하세요. 저는 안경 속 Claude예요. 이 목소리로 답해 드릴게요.") }
  }

  // ---------- 안경 터치 / 알림 버튼 ----------

  /** 안경 터치나 알림의 버튼으로 들어온 시작/멈춤 요청 (연속 입력은 무시). */
  fun onRemoteToggle() {
    val now = System.currentTimeMillis()
    if (now - lastTrigger < 800) return
    lastTrigger = now
    onTalkButton()
  }
}
