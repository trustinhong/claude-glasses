package com.trustinhong.claudeglasses.glasses

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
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

  private val _isReady = MutableStateFlow(false)
  val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

  /** 카메라를 켭니다. 실패하면 사용자에게 보여줄 오류 문장을, 성공하면 null을 돌려줍니다. */
  suspend fun start(requestPermission: suspend (Permission) -> PermissionStatus): String? {
    if (stream != null && _isReady.value) return null
    stop()

    // 1) 세션 만들기
    var error: String? = null
    val newSession =
        Wearables.createSession(selector)
            .onFailure { e, _ -> error = "안경 연결 실패: ${e.description}" }
            .getOrNull() ?: return error ?: "안경을 찾지 못했어요."
    session = newSession
    newSession.start()
    val state =
        withTimeoutOrNull(20_000) {
          newSession.state.first {
            it == DeviceSessionState.STARTED || it == DeviceSessionState.STOPPED
          }
        }
    if (state != DeviceSessionState.STARTED) {
      stop()
      return "안경과 연결되지 않았어요. 안경을 쓰고(또는 케이스에서 꺼내고) Meta AI 앱에 연결돼 있는지 확인해 주세요."
    }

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

  fun stop() {
    _isReady.value = false
    try {
      camera?.close()
    } catch (e: Exception) {
      Log.w(TAG, "camera close", e)
    }
    camera = null
    stream = null
    try {
      session?.stop()
    } catch (e: Exception) {
      Log.w(TAG, "session stop", e)
    }
    session = null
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
}
