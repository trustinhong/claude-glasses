package com.trustinhong.claudeglasses

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * "안경 모드" 백그라운드 서비스.
 * - 화면이 꺼지거나 폰이 주머니에 있어도 마이크와 안경 연결을 유지합니다 (알림이 떠 있는 동안).
 * - 안경 옆면 터치(재생/일시정지 신호)를 받아서 대화를 시작하거나 멈춥니다.
 * - 알림의 "말하기" 버튼으로도 시작할 수 있습니다.
 */
class AssistantService : Service() {
  companion object {
    private const val TAG = "AssistantService"
    private const val CHANNEL_ID = "glasses_mode"
    private const val NOTIFICATION_ID = 1
    private const val ACTION_TOGGLE = "com.trustinhong.claudeglasses.TOGGLE"
    private const val ACTION_STOP = "com.trustinhong.claudeglasses.STOP"

    fun start(context: Context) {
      try {
        context.startForegroundService(Intent(context, AssistantService::class.java))
      } catch (e: Exception) {
        Log.w(TAG, "cannot start service", e)
      }
    }

    fun stop(context: Context) {
      context.stopService(Intent(context, AssistantService::class.java))
    }
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var mediaSession: MediaSession? = null
  private var wakeLock: android.os.PowerManager.WakeLock? = null
  private val handler = android.os.Handler(android.os.Looper.getMainLooper())
  private val photoArrived = Runnable { assistant.onGlassesPhotoArrived() }

  /** 휴대폰 갤러리에 새 사진이 들어오는지 지켜봅니다 (안경 버튼으로 찍은 사진을 Meta AI가 가져올 때). */
  private val photoObserver =
      object : android.database.ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
          // 파일이 다 저장될 때까지 잠깐 기다렸다가 한 번만 처리합니다.
          handler.removeCallbacks(photoArrived)
          handler.postDelayed(photoArrived, 1500)
        }
      }
  private val assistant
    get() = (application as App).assistant

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createChannel()
    startInForeground(Phase.IDLE)
    setupMediaSession()
    try {
      contentResolver.registerContentObserver(
          android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, photoObserver)
    } catch (e: Exception) {
      Log.w(TAG, "photo observer failed", e)
    }
    scope.launch {
      assistant.ui.map { it.phase }.distinctUntilChanged().collect { phase ->
        updatePlaybackState(phase)
        // 상태 문구만 바꿉니다. (백그라운드에서 startForeground를 다시 부르면 안드로이드가 막을 수 있어요.)
        try {
          getSystemService(NotificationManager::class.java)
              .notify(NOTIFICATION_ID, buildNotification(phase))
        } catch (e: Exception) {
          Log.w(TAG, "notify failed", e)
        }
        holdCpu(phase != Phase.IDLE)
        // 대화가 끝날 때마다 "마지막으로 소리를 낸 앱"이 되어 안경 터치를 받을 수 있게 합니다.
        if (phase == Phase.IDLE) claimMediaButtons()
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_TOGGLE -> assistant.onRemoteToggle()
      ACTION_STOP -> {
        assistant.stopTalking()
        assistant.setGlassesMode(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
      }
    }
    return START_STICKY
  }

  override fun onDestroy() {
    handler.removeCallbacks(photoArrived)
    try {
      contentResolver.unregisterContentObserver(photoObserver)
    } catch (e: Exception) {}
    holdCpu(false)
    mediaSession?.release()
    mediaSession = null
    scope.cancel()
    super.onDestroy()
  }

  /** 대화하는 동안에는 화면이 꺼져 있어도 휴대폰이 잠들지 않게 붙잡아 둡니다. */
  private fun holdCpu(on: Boolean) {
    if (on) {
      if (wakeLock?.isHeld == true) return
      val pm = getSystemService(android.os.PowerManager::class.java)
      wakeLock =
          pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ClaudeGlasses:talk").apply {
            setReferenceCounted(false)
            acquire(5 * 60 * 1000L)
          }
    } else {
      wakeLock?.let { if (it.isHeld) it.release() }
      wakeLock = null
    }
  }

  // ---------- 알림 ----------

  private fun createChannel() {
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "안경 모드", NotificationManager.IMPORTANCE_LOW).apply {
          description = "화면이 꺼져도 안경으로 Claude와 대화할 수 있게 유지합니다."
          setShowBadge(false)
        }
    )
  }

  private fun buildNotification(phase: Phase): Notification {
    val openApp =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
    val toggle =
        PendingIntent.getService(
            this,
            1,
            Intent(this, AssistantService::class.java).setAction(ACTION_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE,
        )
    val stop =
        PendingIntent.getService(
            this,
            2,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
    val status =
        when (phase) {
          Phase.IDLE -> "안경 옆면을 톡 치거나 '말하기'를 누르세요"
          Phase.LISTENING -> "듣는 중…"
          Phase.THINKING -> "생각 중…"
          Phase.SPEAKING -> "말하는 중…"
        }
    return Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setContentTitle("Claude 안경 모드")
        .setContentText(status)
        .setContentIntent(openApp)
        .setOngoing(true)
        .addAction(
            Notification.Action.Builder(
                    null,
                    if (phase == Phase.IDLE) "말하기" else "멈추기",
                    toggle,
                )
                .build()
        )
        .addAction(Notification.Action.Builder(null, "안경 모드 끄기", stop).build())
        .build()
  }

  private fun startInForeground(phase: Phase) {
    try {
      startForeground(
          NOTIFICATION_ID,
          buildNotification(phase),
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
              ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
      )
    } catch (e: Exception) {
      Log.w(TAG, "startForeground(mic) failed, retrying without mic", e)
      // 앱이 화면에 없을 때 시스템이 서비스를 되살리면 마이크 유형이 거부됩니다. 연결 유형만으로 다시 시도.
      try {
        startForeground(
            NOTIFICATION_ID,
            buildNotification(phase),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
      } catch (e2: Exception) {
        Log.w(TAG, "startForeground failed", e2)
      }
    }
  }

  // ---------- 안경 터치 (미디어 버튼) ----------

  private fun setupMediaSession() {
    val session = MediaSession(this, "ClaudeGlasses")
    session.setCallback(
        object : MediaSession.Callback() {
          override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
            val event =
                mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            if (event != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
              when (event.keyCode) {
                KeyEvent.KEYCODE_HEADSETHOOK,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                  Log.i(TAG, "media button ${event.keyCode}")
                  assistant.onRemoteToggle()
                  return true
                }
                // 안경 두 번 톡톡 (다음 곡 신호) → 사진 찍어 바로 물어보기
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                  Log.i(TAG, "media next → photo")
                  assistant.onPhotoShortcut()
                  return true
                }
              }
            }
            return super.onMediaButtonEvent(mediaButtonIntent)
          }

          override fun onPlay() = assistant.onRemoteToggle()

          override fun onPause() = assistant.onRemoteToggle()

          override fun onSkipToNext() = assistant.onPhotoShortcut()
        }
    )
    session.isActive = true
    mediaSession = session
    updatePlaybackState(Phase.IDLE)
    claimMediaButtons()
  }

  private fun updatePlaybackState(phase: Phase) {
    val state = if (phase == Phase.IDLE) PlaybackState.STATE_PAUSED else PlaybackState.STATE_PLAYING
    mediaSession?.setPlaybackState(
        PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_STOP
            )
            .setState(state, 0, 1f)
            .build()
    )
  }

  /** 아주 짧은 무음을 재생해서 안드로이드가 미디어 버튼(안경 터치)을 이 앱으로 보내게 합니다. */
  private fun claimMediaButtons() {
    scope.launch(Dispatchers.IO) {
      try {
        val sampleRate = 16_000
        val samples = ShortArray(sampleRate / 4) // 0.25초
        val track =
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
        track.write(samples, 0, samples.size)
        track.play()
        Thread.sleep(400)
        track.stop()
        track.release()
      } catch (e: Exception) {
        Log.w(TAG, "claimMediaButtons failed", e)
      }
    }
  }
}
