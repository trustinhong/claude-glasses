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
 * Meta AI 앱이 안경 사진을 휴대폰 갤러리로 가져오면, 2분 안에 새로 들어온 사진 한 장을 질문에 같이 보냅니다.
 * 같은 사진은 한 번만 씁니다.
 */
object RecentPhoto {
  private const val TAG = "RecentPhoto"
  private const val MAX_AGE_SEC = 120L
  private const val MAX_SIDE = 1280
  private var lastUsedId = -1L

  fun take(context: Context): ByteArray? {
    if (context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) !=
        PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) !=
            PackageManager.PERMISSION_GRANTED) {
      return null
    }
    return try {
      val since = System.currentTimeMillis() / 1000 - MAX_AGE_SEC
      context.contentResolver
          .query(
              MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
              arrayOf(MediaStore.Images.Media._ID),
              "${MediaStore.Images.Media.DATE_ADDED} >= ?",
              arrayOf(since.toString()),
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
