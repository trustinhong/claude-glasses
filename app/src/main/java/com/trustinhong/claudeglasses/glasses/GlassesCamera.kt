package com.trustinhong.claudeglasses.glasses

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.removeCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.DeviceSessionError
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.inputs.Inputs
import com.meta.wearable.dat.inputs.addInputs
import com.meta.wearable.dat.inputs.removeInputs
import com.meta.wearable.dat.inputs.types.CapturePressType
import com.meta.wearable.dat.inputs.types.InputEvent
import com.meta.wearable.dat.inputs.types.InputSource
import com.meta.wearable.dat.inputs.types.InputsConfiguration
import com.meta.wearable.dat.inputs.types.InputsState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 안경 카메라 연결: 세션 시작 → 카메라 스트림 시작 → 질문할 때마다 사진 한 장 찍기.
 * Meta 공식 예제(CameraAccess)의 흐름을 그대로 따릅니다.
 */
class GlassesCamera {
  companion object {
    private const val TAG = "GlassesCamera"
    private const val MAX_SIDE = 1280
  }

  // Meta SDK가 초기화된 뒤에 만들어야 해서 처음 쓸 때 만듭니다.
  private val selector by lazy { AutoDeviceSelector() }
  private var session: DeviceSession? = null
  private var camera: Camera? = null
  private var stream: Stream? = null

  /** 마지막으로 안경 연결(세션)에 실패한 이유. 화면에 "어디서 막혔는지" 보여 줄 때 씁니다. 성공하면 null. */
  @Volatile var lastSessionError: DeviceSessionError? = null
    private set

  private val _isReady = MutableStateFlow(false)
  val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

  // ---------- 안경 버튼 듣기 (연결을 계속 유지) ----------

  /** true면 카메라를 꺼도 안경과의 연결은 유지해서 사진 버튼 누름을 계속 받습니다. */
  @Volatile var keepLink = false

  /** 안경 조작이 들어오면 불립니다: "capture_short", "capture_hold", "touch_double", "touch_swipe" */
  @Volatile var onInput: ((String) -> Unit)? = null

  /** 점검 화면에 보여 줄 버튼 연결 상태 */
  private val _linkStatus = MutableStateFlow("꺼짐")
  val linkStatus: StateFlow<String> = _linkStatus.asStateFlow()

  private val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var inputsJob: Job? = null
  private var inputsSession: DeviceSession? = null

  /** 연결된 세션을 돌려줍니다. 없거나 끊겼으면 새로 만듭니다. */
  private suspend fun ensureSession(): Pair<DeviceSession?, String?> {
    session?.let { current ->
      when (current.state.value) {
        DeviceSessionState.STARTED -> return current to null
        DeviceSessionState.PAUSED -> {
          current.resume()
          val resumed =
              withTimeoutOrNull(3_000) {
                current.state.first { it == DeviceSessionState.STARTED || it == DeviceSessionState.STOPPED }
              }
          if (resumed == DeviceSessionState.STARTED) return current to null
        }
        else -> {}
      }
    }
    shutdown()
    var error: String? = null
    val newSession =
        Wearables.createSession(selector)
            .onFailure { e, _ ->
              lastSessionError = e
              error = friendlySessionError(e)
            }
            .getOrNull() ?: return null to (error ?: "안경을 찾지 못했어요.")
    session = newSession
    newSession.start()
    val state =
        withTimeoutOrNull(20_000) {
          newSession.state.first {
            it == DeviceSessionState.STARTED || it == DeviceSessionState.STOPPED
          }
        }
    if (state == DeviceSessionState.STARTED) lastSessionError = null
    if (state != DeviceSessionState.STARTED) {
      shutdown()
      return null to "안경과 연결되지 않았어요. 안경을 쓰고(또는 케이스에서 꺼내고) Meta AI 앱에 연결돼 있는지 확인해 주세요."
    }
    return newSession to null
  }

  /**
   * 안경 사진 버튼 듣기를 켭니다. 이미 켜져 있으면 아무것도 하지 않습니다.
   * 실패하면 오류 문장을, 성공하면 null을 돌려줍니다.
   */
  suspend fun startButtonLink(): String? {
    val current = session
    if (current != null &&
        current === inputsSession &&
        current.state.value == DeviceSessionState.STARTED &&
        inputsJob?.isActive == true) {
      return null
    }
    _linkStatus.value = "연결 중"
    val (s, err) = ensureSession()
    if (s == null) {
      _linkStatus.value = "실패: $err"
      return err
    }
    inputsJob?.cancel()
    try {
      s.removeInputs()
    } catch (e: Exception) {}
    var error: String? = null
    val inputs: Inputs? =
        s.addInputs(InputsConfiguration(setOf(InputSource.CAPTURE_BUTTON, InputSource.CAPTOUCH), false))
            .onFailure { e, _ -> error = "버튼 연결 실패: ${e.description}" }
            .getOrNull()
    if (inputs == null) {
      _linkStatus.value = "실패: $error"
      return error ?: "버튼 연결 실패"
    }
    inputsSession = s
    _linkStatus.value = "버튼 준비 중"
    inputsJob =
        linkScope.launch {
          launch {
            inputs.state.collect {
              _linkStatus.value =
                  when (it) {
                    InputsState.ACTIVE -> "켜짐"
                    InputsState.ACTIVATING -> "버튼 준비 중"
                    else -> "꺼짐 ($it)"
                  }
            }
          }
          launch {
            inputs.errors.collect { e -> if (e != null) _linkStatus.value = "오류: ${e.description}" }
          }
          launch {
            s.state.collect { st ->
              if (st == DeviceSessionState.PAUSED) {
                // 안경 옆면을 한 번 치면 연결이 잠깐 멈춥니다. 바로 다시 이어 줍니다.
                delay(800)
                try {
                  s.resume()
                } catch (e: Exception) {}
              } else if (st == DeviceSessionState.STOPPED) {
                _linkStatus.value = "끊김"
              }
            }
          }
          inputs.events.collect { event ->
            Log.i(TAG, "input event $event")
            val kind =
                when (event) {
                  is InputEvent.Capture ->
                      when (event.pressType) {
                        CapturePressType.SHORT_PRESS -> "capture_short"
                        CapturePressType.HOLD -> "capture_hold"
                        else -> null
                      }
                  is InputEvent.Select ->
                      if (event.source == InputSource.CAPTOUCH) "touch_double" else null
                  is InputEvent.Nav -> if (event.source == InputSource.CAPTOUCH) "touch_swipe" else null
                  else -> null
                }
            if (kind != null) onInput?.invoke(kind)
          }
        }
    return null
  }

  /** 버튼 연결이 살아 있는지 */
  fun isButtonLinkAlive(): Boolean =
      session?.state?.value == DeviceSessionState.STARTED &&
          session === inputsSession &&
          inputsJob?.isActive == true

  // ---------- 카메라 ----------

  /** 카메라를 켭니다. 실패하면 사용자에게 보여줄 오류 문장을, 성공하면 null을 돌려줍니다. */
  suspend fun start(requestPermission: suspend (Permission) -> PermissionStatus): String? {
    if (stream != null && _isReady.value) return null
    releaseCamera()

    // 1) 세션 (버튼 연결이 이미 있으면 그대로 씁니다)
    var error: String? = null
    val (newSession, sessionError) = ensureSession()
    if (newSession == null) return sessionError

    // 2) 카메라 권한 (처음 한 번은 Meta AI 앱으로 넘어가서 허용)
    var status: PermissionStatus? = null
    Wearables.checkPermissionStatus(Permission.CAMERA)
        .onSuccess { status = it }
        .onFailure { e, _ -> Log.w(TAG, "permission check failed: ${e.description}") }
    if (status != PermissionStatus.Granted) {
      status = requestPermission(Permission.CAMERA)
    }
    if (status != PermissionStatus.Granted) {
      stop()
      return "안경 카메라 권한이 허용되지 않았어요."
    }

    // 3) 카메라 스트림 시작
    val addedCamera =
        newSession
            .addCamera(
                StreamConfiguration(
                    videoQuality = VideoQuality.MEDIUM,
                    frameRate = 24,
                    compressVideo = true,
                )
            )
            .onFailure { e, _ -> error = "카메라 시작 실패: ${e.description}" }
            .getOrNull()
    if (addedCamera == null) {
      stop()
      return error ?: "카메라를 시작하지 못했어요."
    }
    camera = addedCamera
    val newStream = addedCamera.stream
    stream = newStream
    newStream.start().onFailure { e, _ -> error = "카메라 시작 실패: ${e.description}" }
    if (error != null) {
      stop()
      return error
    }
    val streaming =
        withTimeoutOrNull(15_000) {
          newStream.state.first {
            it == StreamState.STREAMING || it == StreamState.STOPPED || it == StreamState.CLOSED
          }
        }
    if (streaming != StreamState.STREAMING) {
      stop()
      return "안경 카메라 화면을 받지 못했어요. 잠시 후 다시 켜 주세요."
    }
    _isReady.value = true
    return null
  }

  private fun releaseCamera() {
    _isReady.value = false
    val hadCamera = camera != null
    try {
      camera?.close()
    } catch (e: Exception) {
      Log.w(TAG, "camera close", e)
    }
    camera = null
    stream = null
    if (hadCamera) {
      try {
        session?.removeCamera()
      } catch (e: Exception) {
        Log.w(TAG, "removeCamera", e)
      }
    }
  }

  /** 카메라를 끕니다. 버튼 듣기가 켜져 있으면 안경과의 연결은 남겨 둡니다. */
  fun stop() {
    releaseCamera()
    if (!keepLink) shutdown()
  }

  /** 카메라와 안경 연결을 모두 끊습니다. */
  fun shutdown() {
    releaseCamera()
    inputsJob?.cancel()
    inputsJob = null
    inputsSession = null
    try {
      session?.stop()
    } catch (e: Exception) {
      Log.w(TAG, "session stop", e)
    }
    session = null
    _linkStatus.value = "꺼짐"
  }

  /** 지금 안경이 보는 장면을 JPEG로 찍어 돌려줍니다. 카메라가 꺼져 있거나 실패하면 null. */
  suspend fun captureJpeg(): ByteArray? {
    val current = stream ?: return null
    if (current.state.value != StreamState.STREAMING) {
      _isReady.value = false
      return null
    }
    var photo: PhotoData? = null
    current
        .capturePhoto()
        .onSuccess { photo = it }
        .onFailure { e, _ -> Log.w(TAG, "capturePhoto failed: ${e.description}") }
    val captured = photo ?: return null
    return withContext(Dispatchers.Default) { toJpeg(captured) }
  }

  private fun toJpeg(photo: PhotoData): ByteArray? {
    val bitmap =
        when (photo) {
          is PhotoData.Bitmap -> photo.bitmap
          is PhotoData.HEIC -> decodeWithOrientation(photo.data)
          else -> null
        } ?: return null
    val scale = MAX_SIDE.toFloat() / maxOf(bitmap.width, bitmap.height)
    val scaled =
        if (scale < 1f) {
          Bitmap.createScaledBitmap(
              bitmap,
              (bitmap.width * scale).toInt(),
              (bitmap.height * scale).toInt(),
              true,
          )
        } else bitmap
    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
    return out.toByteArray()
  }

  // 안경 사진(HEIC)의 회전 정보를 반영합니다 (Meta 예제와 동일).
  private fun decodeWithOrientation(data: ByteBuffer): Bitmap? {
    val buffer = data.duplicate().apply { rewind() }
    val bytes = ByteArray(buffer.remaining())
    buffer.get(bytes)
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    val orientation =
        try {
          ByteArrayInputStream(bytes).use {
            ExifInterface(it)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
          }
        } catch (e: Exception) {
          ExifInterface.ORIENTATION_NORMAL
        }
    val degrees =
        when (orientation) {
          ExifInterface.ORIENTATION_ROTATE_90 -> 90f
          ExifInterface.ORIENTATION_ROTATE_180 -> 180f
          ExifInterface.ORIENTATION_ROTATE_270 -> 270f
          else -> 0f
        }
    if (degrees == 0f) return bitmap
    val matrix = Matrix().apply { postRotate(degrees) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
  }

  /** 메타 도구의 영어 오류를 쉬운 우리말로 바꿉니다. */
  private fun friendlySessionError(e: DeviceSessionError): String =
      when (e) {
        DeviceSessionError.NO_ELIGIBLE_DEVICE -> "연결할 안경을 찾지 못했어요."
        DeviceSessionError.NOT_REGISTERED -> "메타 AI 앱에 이 앱이 등록돼 있지 않아요."
        DeviceSessionError.DEVICE_DISCONNECTED -> "안경과 블루투스 연결이 끊겼어요."
        DeviceSessionError.DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED,
        DeviceSessionError.DWA_UNAVAILABLE -> "안경 속 개발자 도구를 다시 설치해야 해요."
        DeviceSessionError.INSUFFICIENT_SDK_VERSION -> "클로드 안경 앱을 새 메타 도구에 맞게 고쳐야 해요."
        DeviceSessionError.BATTERY_CRITICAL -> "안경 배터리가 너무 적어요. 충전해 주세요."
        DeviceSessionError.THERMAL_CRITICAL,
        DeviceSessionError.THERMAL_EMERGENCY -> "안경이 너무 뜨거워요. 잠시 식혀 주세요."
        else -> "안경 연결 실패: ${e.description}"
      }
}
