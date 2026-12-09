package com.trustinhong.claudeglasses.update

import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 앱 업데이트 화면에 보여 줄 상태 */
data class UpdateState(
    val currentBuild: Long = 0,
    val latestBuild: Long? = null,
    val checking: Boolean = false,
    val downloading: Boolean = false,
    /** 설치 화면을 띄운 뒤: 버튼을 다시 보여 주지 않아 두 번 설치되는 일을 막습니다. */
    val installing: Boolean = false,
    val progress: Int = 0,
    val message: String? = null,
    val hasToken: Boolean = false,
) {
  val available: Boolean
    get() = latestBuild != null && latestBuild > currentBuild
}

/**
 * GitHub Releases의 'latest'에 올라간 새 APK를 찾아서 내려받고 설치 화면을 띄웁니다.
 * 저장소가 비공개면 설정에 넣은 GitHub 토큰(읽기 전용)을 씁니다.
 */
class Updater(private val context: Context) {
  private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val _state =
      MutableStateFlow(
          UpdateState(
              currentBuild = currentBuild(),
              hasToken = !prefs.getString(KEY_TOKEN, null).isNullOrBlank(),
          ))
  val state: StateFlow<UpdateState> = _state.asStateFlow()
  private var assetApiUrl: String? = null
  private var installStartedAt = 0L

  private fun currentBuild(): Long =
      try {
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
      } catch (e: Exception) {
        0
      }

  fun saveToken(token: String) {
    prefs.edit().putString(KEY_TOKEN, token.trim()).apply()
    _state.update { it.copy(hasToken = token.isNotBlank(), message = null) }
    check(manual = true)
  }

  fun clearMessage() = _state.update { it.copy(message = null) }

  /** 새 버전이 있는지 확인합니다. manual=true면 결과를 문장으로 알려 줍니다. */
  fun check(manual: Boolean = false) {
    if (_state.value.checking || _state.value.downloading) return
    // 설치 화면에서 '취소'하고 돌아온 경우 등: 1분이 지나면 다시 업데이트 버튼을 보여 줍니다.
    if (_state.value.installing && System.currentTimeMillis() - installStartedAt < 60_000) return
    _state.update { it.copy(installing = false) }
    _state.update { it.copy(checking = true, message = null) }
    scope.launch {
      val result = withContext(Dispatchers.IO) { runCatching { fetchLatest() } }
      result
          .onSuccess { build ->
            _state.update {
              it.copy(
                  checking = false,
                  latestBuild = build,
                  message =
                      if (!manual) null
                      else if (build > it.currentBuild) "새 버전(빌드 $build)이 있어요."
                      else "지금이 최신 버전이에요.")
            }
          }
          .onFailure { e ->
            Log.w(TAG, "update check failed", e)
            _state.update {
              it.copy(checking = false, message = if (manual) friendly(e) else null)
            }
          }
    }
  }

  private fun friendly(e: Throwable): String =
      when {
        e is HttpError && (e.code == 404 || e.code == 401 || e.code == 403) ->
            if (_state.value.hasToken) "GitHub 토큰이 맞지 않아요. 다시 넣어 주세요."
            else "업데이트를 확인하려면 GitHub 토큰이 필요해요."
        e is NeedsPermission -> "'이 출처 허용'을 켜고 돌아와서 업데이트를 다시 눌러 주세요."
        e is java.io.IOException -> "인터넷 연결을 확인해 주세요."
        else -> "업데이트 실패: ${e.message}"
      }

  private class HttpError(val code: Int) : Exception("HTTP $code")

  private fun open(url: String, accept: String, auth: Boolean): HttpURLConnection =
      (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        instanceFollowRedirects = false
        setRequestProperty("Accept", accept)
        setRequestProperty("User-Agent", "ClaudeGlasses")
        val token = prefs.getString(KEY_TOKEN, null)
        if (auth && !token.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $token")
      }

  private fun fetchLatest(): Long {
    val conn = open(API_RELEASE, "application/vnd.github+json", auth = true)
    try {
      if (conn.responseCode != 200) throw HttpError(conn.responseCode)
      val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
      val text = json.optString("name") + " " + json.optString("body")
      val build =
          Regex("""(?:빌드\s*#?|versionCode=)(\d+)""").find(text)?.groupValues?.get(1)?.toLong()
              ?: throw IllegalStateException("버전 정보를 찾지 못했어요")
      val assets = json.optJSONArray("assets")
      assetApiUrl = null
      if (assets != null) {
        for (i in 0 until assets.length()) {
          val a = assets.getJSONObject(i)
          if (a.optString("name").endsWith(".apk")) assetApiUrl = a.optString("url")
        }
      }
      return build
    } finally {
      conn.disconnect()
    }
  }

  /** 새 APK를 내려받고 설치 화면을 띄웁니다. */
  fun downloadAndInstall() {
    val url = assetApiUrl ?: return check(manual = true)
    if (_state.value.downloading || _state.value.installing) return
    _state.update { it.copy(downloading = true, progress = 0, message = null) }
    scope.launch {
      val result =
          runCatching {
            val file = File(context.cacheDir, "update.apk")
            withContext(Dispatchers.IO) { download(url, file) }
            installStartedAt = System.currentTimeMillis()
            install(file)
          }
      _state.update {
        it.copy(
            downloading = false,
            installing = result.isSuccess,
            message =
                result.exceptionOrNull()?.let { e ->
                  Log.w(TAG, "update failed", e)
                  friendly(e)
                } ?: "설치 화면이 뜨면 '업데이트'를 눌러 주세요.")
      }
    }
  }

  private fun download(apiUrl: String, file: File) {
    // GitHub는 실제 파일 주소로 한 번 넘겨 줍니다. 넘겨받은 주소에는 토큰을 보내지 않습니다.
    var conn = open(apiUrl, "application/octet-stream", auth = true)
    var hops = 0
    while (conn.responseCode in 300..399 && hops < 5) {
      val next = conn.getHeaderField("Location") ?: break
      conn.disconnect()
      conn = open(next, "application/octet-stream", auth = false)
      hops++
    }
    try {
      if (conn.responseCode != 200) throw HttpError(conn.responseCode)
      val total = conn.contentLengthLong
      conn.inputStream.use { input ->
        file.outputStream().use { out ->
          val buf = ByteArray(64 * 1024)
          var done = 0L
          while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            if (total > 0) {
              val p = (done * 100 / total).toInt()
              if (p != _state.value.progress) _state.update { it.copy(progress = p) }
            }
          }
        }
      }
    } finally {
      conn.disconnect()
    }
  }

  /** 안드로이드 기본 설치 화면으로 새 APK를 엽니다 (브라우저에서 받은 파일을 누르는 것과 같은 방식). */
  private fun install(file: File) {
    // 처음 한 번은 "이 앱에서 설치 허용"이 필요해요.
    if (!context.packageManager.canRequestPackageInstalls()) {
      context.startActivity(
          Intent(
                  android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                  android.net.Uri.parse("package:${context.packageName}"))
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      throw NeedsPermission()
    }
    val uri =
        androidx.core.content.FileProvider.getUriForFile(
            context, "${context.packageName}.files", file)
    context.startActivity(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
  }

  private class NeedsPermission : Exception("설치 허용 필요")

  companion object {
    private const val TAG = "Updater"
    private const val KEY_TOKEN = "github_token"
    private const val API_RELEASE =
        "https://api.github.com/repos/trustinhong/claude-glasses/releases/tags/latest"
  }
}
