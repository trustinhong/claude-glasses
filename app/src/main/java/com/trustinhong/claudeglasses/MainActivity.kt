package com.trustinhong.claudeglasses

import android.Manifest.permission.BLUETOOTH
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.INTERNET
import android.Manifest.permission.RECORD_AUDIO
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.viewModels
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.trustinhong.claudeglasses.ui.MainScreen
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MainActivity : ComponentActivity() {
  companion object {
    private val PERMISSIONS = arrayOf(BLUETOOTH, BLUETOOTH_CONNECT, INTERNET, RECORD_AUDIO)
  }

  private val viewModel: MainViewModel by viewModels()

  private val androidPermissionLauncher =
      registerForActivityResult(RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) {
          viewModel.onAndroidPermissionsGranted(this)
        } else {
          viewModel.onAndroidPermissionsDenied()
        }
      }

  // 안경 카메라 권한은 Meta AI 앱을 통해 요청합니다 (Meta 예제와 같은 방식).
  private var wearablesContinuation: CancellableContinuation<PermissionStatus>? = null
  private val wearablesMutex = Mutex()
  private val wearablesPermissionLauncher =
      registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        wearablesContinuation?.resume(result.getOrDefault(PermissionStatus.Denied))
        wearablesContinuation = null
      }

  private suspend fun requestWearablesPermission(permission: Permission): PermissionStatus =
      wearablesMutex.withLock {
        suspendCancellableCoroutine { cont ->
          wearablesContinuation = cont
          cont.invokeOnCancellation { wearablesContinuation = null }
          wearablesPermissionLauncher.launch(permission)
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    // 대화 중 화면이 꺼지면 연결이 끊길 수 있어서 앱을 켜 둔 동안은 화면을 유지합니다.
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    setContent {
      MainScreen(
          viewModel = viewModel,
          onConnectGlasses = { viewModel.connectGlasses(this) },
          onDisconnectGlasses = { viewModel.disconnectGlasses(this) },
          onCameraToggle = { on -> viewModel.setCamera(on, ::requestWearablesPermission) },
      )
    }
  }

  override fun onStart() {
    super.onStart()
    androidPermissionLauncher.launch(PERMISSIONS)
  }
}
