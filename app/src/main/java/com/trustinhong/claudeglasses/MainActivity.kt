package com.trustinhong.claudeglasses

import android.Manifest.permission.BLUETOOTH
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.INTERNET
import android.Manifest.permission.POST_NOTIFICATIONS
import android.Manifest.permission.RECORD_AUDIO
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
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
    private val PERMISSIONS =
        arrayOf(
            BLUETOOTH,
            BLUETOOTH_CONNECT,
            INTERNET,
            RECORD_AUDIO,
            POST_NOTIFICATIONS,
            android.Manifest.permission.READ_MEDIA_IMAGES,
        )
    private val REQUIRED = setOf(BLUETOOTH_CONNECT, RECORD_AUDIO)
  }

  private val viewModel: Assistant
    get() = (application as App).assistant

  private val androidPermissionLauncher =
      registerForActivityResult(RequestMultiplePermissions()) { result ->
        val granted = REQUIRED.all { p -> result[p] ?: (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) }
        if (granted) {
          viewModel.onAndroidPermissionsGranted(this)
          if (viewModel.ui.value.glassesMode) {
            AssistantService.start(this)
            askBatteryExemption()
          }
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

  private var showingCrash = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (showCrashReportIfAny()) return
    enableEdgeToEdge()
    setContent {
      MainScreen(
          viewModel = viewModel,
          updater = (application as App).updater,
          onConnectGlasses = { viewModel.connectGlasses(this) },
          onDisconnectGlasses = { viewModel.disconnectGlasses(this) },
          onCameraToggle = { on -> viewModel.setCamera(on, ::requestWearablesPermission) },
          onCameraTest = { viewModel.runCameraTest(::requestWearablesPermission) },
          onGlassesModeToggle = { on ->
            viewModel.setGlassesMode(on)
            if (on) {
              AssistantService.start(this)
              askBatteryExemption()
            } else {
              AssistantService.stop(this)
            }
          },
      )
    }
  }

  override fun onStart() {
    super.onStart()
    if (showingCrash) return
    androidPermissionLauncher.launch(PERMISSIONS)
  }

  /** 지난번에 앱이 꺼졌다면 그 오류 내용을 보여 줍니다 (캡처해서 보내 주시면 고칠 수 있어요). */
  override fun onResume() {
    super.onResume()
    // 앱을 열 때마다 새 버전이 있는지 조용히 확인합니다.
    (application as App).updater.check()
  }

  /** 화면이 꺼져도 삼성 절전 기능이 앱을 멈추지 않도록 "배터리 제한 없음"을 요청합니다. */
  @android.annotation.SuppressLint("BatteryLife")
  private fun askBatteryExemption() {
    val pm = getSystemService(android.os.PowerManager::class.java)
    if (pm.isIgnoringBatteryOptimizations(packageName)) return
    try {
      startActivity(
          android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
              .setData(android.net.Uri.parse("package:$packageName")))
    } catch (e: Exception) {
      android.util.Log.w("MainActivity", "battery exemption request failed", e)
    }
  }

  private fun showCrashReportIfAny(): Boolean {
    val file = App.crashFile(this)
    if (!file.exists()) return false
    val report = file.readText()
    showingCrash = true
    val pad = (16 * resources.displayMetrics.density).toInt()
    val text =
        TextView(this).apply {
          setTextIsSelectable(true)
          textSize = 12f
          setTextColor(Color.BLACK)
          this.text = "앱이 지난번에 오류로 꺼졌어요.\n이 화면을 캡처하거나 '복사'를 눌러 Claude에게 보내 주세요.\n\n$report"
        }
    val copy =
        Button(this).apply {
          this.text = "오류 내용 복사"
          setOnClickListener {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("crash", report))
          }
        }
    val restart =
        Button(this).apply {
          this.text = "지우고 다시 시작"
          setOnClickListener {
            file.delete()
            recreate()
          }
        }
    val column =
        LinearLayout(this).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(pad, pad * 3, pad, pad * 3)
          setBackgroundColor(Color.WHITE)
          addView(copy)
          addView(restart)
          addView(text)
        }
    setContentView(ScrollView(this).apply { addView(column) })
    return true
  }
}
