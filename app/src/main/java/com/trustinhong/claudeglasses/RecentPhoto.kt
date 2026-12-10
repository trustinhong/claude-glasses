package com.trustinhong.claudeglasses

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * 안경의 사진 버튼으로 방금 찍은 사진을 찾아 줍니다.
 * Meta AI 앱이 안경 사진을 휴대폰 갤러리로 가져오면, 5분 안에 새로 들어온 사진 한 장을 질문에 같이 보냅니다.
 * 같은 사진은 한 번만 씁니다.
 */
object RecentPhoto {
  private const val TAG = "RecentPhoto"
  private const val MAX_AGE_SEC = 300L
  private const val MAX_SIDE = 1280
  @Volatile private var lastUsedId = -1L

  /** 점검 화면용: 갤러리 권한과 가장 최근 사진 정보를 한 줄로 알려 줍니다. */
  fun describe(context: Context): String {
    val full = context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) ==
        PackageManager.PERMISSION_GRANTED
    val partial = context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
        PackageManager.PERMISSION_GRANTED
    if (!full && !partial) return "갤러리 권한: 없음 (설정 → 애플리케이션 → Claude 안경 → 권한 → 사진 및 동영상 → 모두 허용)"
    val perm = if (full) "모두 허용" else "일부만 허용 (모두 허용으로 바꿔 주세요)"
    return try {
      context.contentResolver
          .query(
              MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
              arrayOf(MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.RELATIVE_PATH),
              null,
              null,
              "${MediaStore.Images.Media.DATE_ADDED} DESC",
          )
          ?.use { c ->
            if (!c.moveToFirst()) return "갤러리 권한: $perm / 사진 없음"
            val ago = System.currentTimeMillis() / 1000 - c.getLong(0)
            val agoText = if (ago < 120) "${ago}초 전" else if (ago < 7200) "${ago / 60}분 전" else "${ago / 3600}시간 전"
            "갤러리 권한: $perm / 가장 최근 사진: $agoText, ${c.getString(1)}"
          } ?: "갤러리 권한: $perm / 조회 실패"
    } catch (e: Exception) {
      "갤러리 확인 실패: ${e.message}"
    }
  }

  fun take(context: Context, maxAgeSec: Long = MAX_AGE_SEC): ByteArray? {
    if (context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) !=
        PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) !=
            PackageManager.PERMISSION_GRANTED) {
      return null
    }
    return try {
      val since = System.currentTimeMillis() / 1000 - maxAgeSec
      context.contentResolver
          .query(
              MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
              arrayOf(MediaStore.Images.Media._ID),
              // 화면 캡처나 다른 사진이 아니라, Meta AI 앱이 가져온 안경 사진만 씁니다.
              "${MediaStore.Images.Media.DATE_ADDED} >= ? AND ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
              arrayOf(since.toString(), "%Meta%"),
              "${MediaStore.Images.Media.DATE_ADDED} DESC",
          )
          ?.use { c ->
            if (!c.moveToFirst()) return null
            val id = c.getLong(0)
            if (id == lastUsedId) return null
            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
            val bitmap =
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) {
                    decoder,
                    info,
                    _ ->
                  val w = info.size.width
                  val h = info.size.height
                  val scale = MAX_SIDE.toFloat() / maxOf(w, h)
                  if (scale < 1f) decoder.setTargetSize((w * scale).toInt(), (h * scale).toInt())
                  decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
            lastUsedId = id
            out.toByteArray()
          }
    } catch (e: Exception) {
      Log.w(TAG, "recent photo failed", e)
      null
    }
  }
}
