package com.trustinhong.claudeglasses.voice

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 음성 인식 결과 */
sealed interface Heard {
  data class Text(val text: String) : Heard

  /** 아무 말도 안 들렸음 (조용히 대화 종료) */
  data object Silence : Heard

  data class Error(val message: String) : Heard
}

/**
 * 귀와 입: 안경 마이크(블루투스)로 한국어를 듣고, 답을 한국어로 읽어 줍니다.
 * - 듣는 동안에는 안경을 "통화용 마이크(SCO)"로 연결합니다. 안 되면 폰 마이크를 씁니다.
 * - 읽어 줄 때는 통화 연결을 풀어서 음악 경로(더 좋은 음질)로 안경 스피커에 나갑니다.
 */
class VoiceIO(context: Context) {
  companion object {
    private const val TAG = "VoiceIO"
  }

  private val appContext = context.applicationContext
  private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
  private var recognizer: SpeechRecognizer? = null
  private var tts: TextToSpeech? = null
  @Volatile private var ttsReady = false

  /** 마지막 듣기에서 안경 마이크를 썼는지 */
  @Volatile
  var lastUsedGlassesMic = false
    private set

  init {
    tts =
        TextToSpeech(appContext) { status ->
          if (status == TextToSpeech.SUCCESS) {
            val result = tts?.setLanguage(Locale.KOREAN)
            ttsReady =
                result != TextToSpeech.LANG_MISSING_DATA &&
                    result != TextToSpeech.LANG_NOT_SUPPORTED
            tts?.setSpeechRate(1.05f)
          }
          Log.i(TAG, "TTS ready=$ttsReady")
        }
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
    lastUsedGlassesMic = withContext(Dispatchers.Main) { routeToGlassesMic() }
    try {
      return withContext(Dispatchers.Main) { listenOnce(onPartial, onReady) }
    } finally {
      withContext(Dispatchers.Main) { releaseGlassesMic() }
    }
  }

  private suspend fun listenOnce(onPartial: (String) -> Unit, onReady: () -> Unit): Heard =
      suspendCancellableCoroutine { cont ->
        val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(appContext).also { recognizer = it }
        val intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
              putExtra(
                  RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                  RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
              )
              putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
              putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
              putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
              putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
              // 말을 잠깐 멈춰도 바로 끊기지 않도록
              putExtra(
                  RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                  1500L,
              )
              putExtra(
                  RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                  1500L,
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
                val text =
                    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                finish(if (text.isNullOrBlank()) Heard.Silence else Heard.Text(text))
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
    suspendCancellableCoroutine { cont ->
      val id = "u" + System.nanoTime()
      engine.setOnUtteranceProgressListener(
          object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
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

  fun stopSpeaking() {
    tts?.stop()
  }

  fun release() {
    recognizer?.destroy()
    recognizer = null
    tts?.shutdown()
    tts = null
    releaseGlassesMic()
  }
}
