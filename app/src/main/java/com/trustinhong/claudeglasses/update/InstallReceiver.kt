package com.trustinhong.claudeglasses.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log

/** 설치 진행 결과를 받습니다. 사용자 확인이 필요하면 설치 확인 화면을 띄웁니다. */
class InstallReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
      val confirm =
          if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
          } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_INTENT)
          }
      confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      if (confirm != null) context.startActivity(confirm)
    } else if (status != PackageInstaller.STATUS_SUCCESS) {
      Log.w("InstallReceiver", "install failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
    }
  }
}
