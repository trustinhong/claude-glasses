package com.trustinhong.claudeglasses.voice

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 음성 인식 결과 */
sealed interface Heard {
  data class Text(val text: String, val alternatives: List<String> = emptyList()) : Heard

  /** 아무 말도 안 들렸음 (조용히 대화 종료) */
  data object Silence : Heard

  data class Error(val message: String) : Heard
}

data class TtsEngineOption(val pkg: String, val label: String)

data class TtsVoiceOption(val name: String, val label: String, val online: Boolean)

/** 목소리 설정 화면에 보여 줄 정보 */
data class VoiceSettings(
    val engines: List<TtsEngineOption> = emptyList(),
    val engine: String = "",
    val voices: List<TtsVoiceOption> = emptyList(),
    val voice: String = "",
    val rate: Float = 1.0f,
    val ready: Boolean = false,
)

/**
 * 귀와 입: 안경 마이크(블루투스)로 한국어를 듣고, 답을 한국어로 읽어 줍니다.
 * - 듣는 동안에는 안경을 "통화용 마이크(SCO)"로 연결합니다. 안 되면 폰 마이크를 씁니다.
 * - 읽어 줄 때는 통화 연결을 풀어서 음악 경로(더 좋은 음질)로 안경 스피커에 나갑니다.
 */
const val KEY_USE_GLASSES_MIC = "use_glasses_mic"

class VoiceIO(context: Context, private val prefs: SharedPreferences) {
  companion object {
    private const val TAG = "VoiceIO"
    private const val KEY_ENGINE = "tts_engine"
    private const val KEY_VOICE = "tts_voice"
    private const val KEY_RATE = "tts_rate"
    const val SAMSUNG_TTS = "com.samsung.SMT"
    /** 잠든 블루투스 스피커가 깨어나는 데 걸리는 시간 */
    private const val WAKE_MS = 1_600L
  }

  private val _settings = MutableStateFlow(VoiceSettings(rate = prefs.getFloat(KEY_RATE, 1.0f)))
  val settings: StateFlow<VoiceSettings> = _settings.asStateFlow()

  private val appContext = context.applicationContext
  private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private var recognizer: SpeechRecognizer? = null
  private var tts: TextToSpeech? = null
  @Volatile private var ttsReady = false
  /** 마지막으로 스피커에서 소리가 끝난 시각 */
  @Volatile private var lastOutputAt = 0L

  /** 마지막 듣기에서 안경 마이크를 썼는지 */
  @Volatile
  var lastUsedGlassesMic = false
    private set

  init {
    // 처음에는 삼성 TTS를 씁니다 (설치돼 있으면).
    val saved = prefs.getString(KEY_ENGINE, null)
    val samsungInstalled =
        try {
          appContext.packageManager.getPackageInfo(SAMSUNG_TTS, 0)
          true
        } catch (e: Exception) {
          false
        }
    createTts(saved ?: if (samsungInstalled) SAMSUNG_TTS else null)
  }

  /** 음성 엔진을 (다시) 만듭니다. pkg가 null이면 폰의 기본 엔진. */
  private fun createTts(pkg: String?) {
    ttsReady = false
    _settings.value = _settings.value.copy(ready = false)
    tts?.shutdown()
    var created: TextToSpeech? = null
    val listener =
        TextToSpeech.OnInitListener { status ->
          val engine = created ?: return@OnInitListener
          if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS init failed for $pkg")
            return@OnInitListener
          }
          engine.setAudioAttributes(
              AudioAttributes.Builder()
                  .setUsage(AudioAttributes.USAGE_MEDIA)
                  .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                  .build()
          )
          val result = engine.setLanguage(Locale.KOREAN)
          ttsReady =
              result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
          val voices =
              try {
                engine.voices
                    ?.filter { it.locale.language == "ko" && !it.features.contains("notInstalled") }
                    ?.sortedWith(compareBy<Voice>({ it.isNetworkConnectionRequired }, { it.name }))
                    .orEmpty()
              } catch (e: Exception) {
                emptyList()
              }
          val saved = prefs.getString(KEY_VOICE, null)
          voices.firstOrNull { it.name == saved }?.let { engine.voice = it }
          engine.setSpeechRate(prefs.getFloat(KEY_RATE, 1.0f))
          _settings.value =
              _settings.value.copy(
                  engines = engine.engines.map { TtsEngineOption(it.name, it.label) },
                  engine = engine.defaultEngine.takeIf { pkg == null } ?: pkg ?: "",
                  voices =
                      voices.mapIndexed { i, v ->
                        TtsVoiceOption(
                            v.name,
                            "목소리 ${i + 1}" + if (v.isNetworkConnectionRequired) " (온라인 고음질)" else "",
                            v.isNetworkConnectionRequired,
                        )
                      },
                  voice = engine.voice?.name ?: "",
                  ready = ttsReady,
              )
          Log.i(TAG, "TTS ready=$ttsReady engine=$pkg voices=${voices.size}")
        }
    created = if (pkg.isNullOrEmpty()) TextToSpeech(appContext, listener) else TextToSpeech(appContext, listener, pkg)
    tts = created
  }

  fun setEngine(pkg: String) {
    prefs.edit().putString(KEY_ENGINE, pkg).remove(KEY_VOICE).apply()
    createTts(pkg)
  }

  fun setVoice(name: String) {
    val engine = tts ?: return
    val v = engine.voices?.firstOrNull { it.name == name } ?: return
    engine.voice = v
    prefs.edit().putString(KEY_VOICE, name).apply()
    _settings.value = _settings.value.copy(voice = name)
  }

  fun setRate(rate: Float) {
    tts?.setSpeechRate(rate)
    prefs.edit().putFloat(KEY_RATE, rate).apply()
    _settings.value = _settings.value.copy(rate = rate)
  }

  fun isRecognitionAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

  // ---------- 듣기 ----------

  /** 안경을 블루투스 통화 마이크로 연결 (가능하면). */
  private suspend fun routeToGlassesMic(): Boolean {
    val sco =
        audioManager.availableCommunicationDevices.firstOrNull {
          it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } ?: return false
    if (!audioManager.setCommunicationDevice(sco)) return false
    val ok =
        withTimeoutOrNull(3_000) {
          while (audioManager.communicationDevice?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            delay(100)
          }
          true
        } ?: false
    if (ok) delay(300) // 연결 직후 첫 소리가 잘리는 것 방지
    return ok
  }

  private fun releaseGlassesMic() {
    try {
      audioManager.clearCommunicationDevice()
    } catch (e: Exception) {
      Log.w(TAG, "clearCommunicationDevice", e)
    }
  }

  /** 한 번 듣고 결과를 돌려줍니다. onPartial로 듣는 중인 문장을 실시간으로 알려 줍니다. */
  suspend fun listen(onPartial: (String) -> Unit, onReady: () -> Unit): Heard {
    lastUsedGlassesMic =
        if (prefs.getBoolean(KEY_USE_GLASSES_MIC, true)) withContext(Dispatchers.Main) { routeToGlassesMic() }
        else false
    try {
      return withContext(Dispatchers.Main) { listenOnce(onPartial, onReady) }
    } finally {
      lastOutputAt = 0L // 통화 연결을 풀면 스피커가 다시 잠들어서, 다음에 말할 때 깨워야 합니다.
      withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { releaseGlassesMic() }
    }
  }

  private suspend fun listenOnce(onPartial: (String) -> Unit, onReady: () -> Unit): Heard =
      suspendCancellableCoroutine { cont ->
        val sr = recognizer ?: createRecognizer().also { recognizer = it }
        val intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
              putExtra(
                  RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                  RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
              )
              putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
              putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
              putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
              putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
              // 말을 잠깐 멈춰도 바로 끊기지 않도록
              putExtra(
                  RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                  2000L,
              )
              putExtra(
                  RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                  2000L,
              )
            }
        sr.setRecognitionListener(
            object : RecognitionListener {
              private var done = false

              private fun finish(result: Heard) {
                if (done) return
                done = true
                if (cont.isActive) cont.resume(result)
              }

              override fun onReadyForSpeech(params: Bundle?) = onReady()

              override fun onBeginningOfSpeech() {}

              override fun onRmsChanged(rmsdB: Float) {}

              override fun onBufferReceived(buffer: ByteArray?) {}

              override fun onEndOfSpeech() {}

              override fun onPartialResults(partialResults: Bundle?) {
                partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.let { if (it.isNotBlank()) onPartial(it) }
              }

              override fun onResults(results: Bundle?) {
                val all =
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.filter { it.isNotBlank() }
                        .orEmpty()
                finish(
                    if (all.isEmpty()) Heard.Silence
                    else Heard.Text(all.first(), all.drop(1).distinct().filter { it != all.first() }))
              }

              override fun onError(error: Int) {
                Log.w(TAG, "recognizer error $error")
                finish(
                    when (error) {
                      SpeechRecognizer.ERROR_NO_MATCH,
                      SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Heard.Silence
                      SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                          Heard.Error("마이크 권한이 필요해요.")
                      SpeechRecognizer.ERROR_NETWORK,
                      SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                      SpeechRecognizer.ERROR_SERVER -> Heard.Error("음성 인식 서버에 연결하지 못했어요.")
                      SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> Heard.Error("음성 인식이 바빠요. 잠시 후 다시 눌러 주세요.")
                      else -> Heard.Error("음성 인식 오류 ($error)")
                    }
                )
              }

              override fun onEvent(eventType: Int, params: Bundle?) {}
            }
        )
        sr.startListening(intent)
        cont.invokeOnCancellation {
          // 취소는 메인 스레드에서 처리
          android.os.Handler(android.os.Looper.getMainLooper()).post { sr.cancel() }
        }
      }

  /** 삼성 폰에서는 기본 음성 인식이 삼성 것일 수 있어서, 한국어를 더 잘 알아듣는 Google 음성 인식을 먼저 씁니다. */
  private fun createRecognizer(): SpeechRecognizer {
    val google =
        appContext.packageManager
            .queryIntentServices(Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0)
            .map { it.serviceInfo }
            .firstOrNull { it.packageName == "com.google.android.googlequicksearchbox" }
    return if (google != null) {
      Log.i(TAG, "using Google recognizer ${google.name}")
      SpeechRecognizer.createSpeechRecognizer(
          appContext, android.content.ComponentName(google.packageName, google.name))
    } else {
      SpeechRecognizer.createSpeechRecognizer(appContext)
    }
  }

  fun cancelListening() {
    recognizer?.cancel()
  }

  // ---------- 말하기 ----------

  /** 문장을 한국어로 읽고, 다 읽을 때까지 기다립니다. */
  suspend fun speak(text: String) {
    val engine = tts ?: return
    if (!ttsReady) {
      // TTS 초기화가 아직이면 잠깐 기다림
      withTimeoutOrNull(3_000) { while (!ttsReady) delay(100) } ?: return
    }
    wakeSpeaker()
    suspendCancellableCoroutine { cont ->
      val id = "u" + System.nanoTime()
      engine.setOnUtteranceProgressListener(
          object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
              lastOutputAt = android.os.SystemClock.elapsedRealtime()
              if (utteranceId == id && cont.isActive) cont.resume(Unit)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
              if (utteranceId == id && cont.isActive) cont.resume(Unit)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
              if (utteranceId == id && cont.isActive) cont.resume(Unit)
            }
          }
      )
      engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
      cont.invokeOnCancellation { engine.stop() }
    }
  }

  /**
   * 블루투스 안경 스피커는 쉬고 있다가 소리가 나오면 앞부분 1초쯤을 잘라 먹습니다.
   * 그래서 말하기 전에 귀에 안 들리는 아주 작은 소리를 실제로 흘려서 스피커를 먼저 깨웁니다.
   * (TTS의 "무음"은 실제 소리를 내보내지 않아서 스피커를 깨우지 못합니다.)
   */
  private suspend fun wakeSpeaker() {
    // 대화 중에는 holdSpeaker가 스피커를 계속 깨워 두고 있습니다. 깨어날 시간만 채워서 기다립니다.
    val heldFor = if (holdTrack != null) android.os.SystemClock.elapsedRealtime() - holdStartedAt else -1L
    if (heldFor >= 0) {
      if (heldFor < WAKE_MS) delay(WAKE_MS - heldFor)
      return
    }
    if (android.os.SystemClock.elapsedRealtime() - lastOutputAt < 2_000) return
    val track = faintTrack(loop = false) ?: return
    try {
      delay(WAKE_MS) // 스피커가 깨어날 시간. 남은 소리는 말소리가 시작될 때까지 이어 줍니다.
    } finally {
      android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ releaseTrack(track) }, 900)
    }
  }

  private var holdTrack: android.media.AudioTrack? = null
  private var holdStartedAt = 0L

  /**
   * 대화하는 동안 귀에 안 들리는 아주 작은 소리를 계속 흘려서 안경 스피커가 잠들지 않게 합니다.
   * 이렇게 해야 짧은 안내 말("네, 말씀하세요")과 답의 첫 마디가 잘리지 않습니다.
   */
  fun holdSpeaker(on: Boolean) {
    if (on) {
      if (holdTrack != null) return
      holdTrack = faintTrack(loop = true)
      holdStartedAt = android.os.SystemClock.elapsedRealtime()
    } else {
      holdTrack?.let { releaseTrack(it) }
      holdTrack = null
    }
  }

  private fun faintTrack(loop: Boolean): android.media.AudioTrack? =
      try {
        val sampleRate = 16_000
        val samples = ShortArray(sampleRate * 5 / 2) { if (it % 2 == 0) 6 else -6 } // 2.5초
        val track =
            android.media.AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
        track.write(samples, 0, samples.size)
        if (loop) track.setLoopPoints(0, samples.size, -1)
        track.play()
        track
      } catch (e: Exception) {
        Log.w(TAG, "faintTrack failed", e)
        null
      }

  private fun releaseTrack(track: android.media.AudioTrack) {
    try {
      track.stop()
    } catch (e: Exception) {}
    try {
      track.release()
    } catch (e: Exception) {}
  }

  fun stopSpeaking() {
    tts?.stop()
  }

  fun release() {
    recognizer?.destroy()
    recognizer = null
    tts?.shutdown()
    tts = null
    holdSpeaker(false)
    releaseGlassesMic()
  }
}
