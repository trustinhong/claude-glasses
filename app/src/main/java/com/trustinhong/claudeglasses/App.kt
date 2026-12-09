package com.trustinhong.claudeglasses

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** 앱이 갑자기 꺼지면 오류 내용을 파일에 남겨 두었다가, 다음 실행 때 화면에 보여 줍니다. */
class App : Application() {
  /** 화면과 상관없이 앱 전체에서 하나만 쓰는 대화 엔진 */
  val assistant: Assistant by lazy { Assistant(this) }
  val updater: com.trustinhong.claudeglasses.update.Updater by lazy {
    com.trustinhong.claudeglasses.update.Updater(this)
  }

  companion object {
    private const val CRASH_FILE = "last_crash.txt"

    fun crashFile(context: Context) = File(context.filesDir, CRASH_FILE)
  }

  override fun onCreate() {
    super.onCreate()
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
      try {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val info =
            "앱 버전: ${packageManager.getPackageInfo(packageName, 0).versionName}\n" +
                "Android: ${Build.VERSION.RELEASE} (${Build.MODEL})\n" +
                "스레드: ${thread.name}\n\n" + sw.toString()
        crashFile(this).writeText(info.take(20_000))
      } catch (_: Throwable) {}
      previous?.uncaughtException(thread, error)
    }
  }
}
