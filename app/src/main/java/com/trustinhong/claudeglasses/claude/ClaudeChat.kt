package com.trustinhong.claudeglasses.claude

import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/** Claude API 오류 (HTTP 상태 코드와 서버 메시지) */
class ClaudeApiException(val status: Int, message: String) : Exception(message)

/**
 * Claude와의 대화 한 묶음. 질문(+안경 사진)을 보내고 답을 받습니다.
 *
 * 공식 Java SDK는 앱 용량을 130MB로 키워서, 휴대폰에서 받기 쉽도록 Messages API를 직접 호출합니다.
 * 대화 기록은 앞에서부터 그대로 쌓기만 합니다 (중간을 고치지 않아야 캐시와 사고 과정이 유지됨).
 * 네트워크를 쓰므로 반드시 백그라운드 스레드에서 호출하세요.
 */
/** 앱에서 고를 수 있는 Claude 모델 */
enum class ClaudeModel(val id: String, val label: String, val description: String) {
  OPUS("claude-opus-5-5", "Opus 5.5", "가장 정확해요. 조금 느리고 비싸요."),
  SONNET("claude-sonnet-5-5", "Sonnet 5.5", "빠르고 똑똑해요. 가격은 Opus의 절반."),
  HAIKU("claude-haiku-5-5", "Haiku 5.5", "가장 빠르고 아주 저렴해요. 간단한 질문용."),
  ;

  companion object {
    fun fromId(id: String?): ClaudeModel = entries.firstOrNull { it.id == id } ?: OPUS
  }
}

class ClaudeChat(private val apiKey: String, private val model: ClaudeModel = ClaudeModel.OPUS) {
  companion object {
    private const val ENDPOINT = "https://api.anthropic.com/v1/messages"
    private const val API_VERSION = "2026-10-21"
    private const val BETA_FALLBACK = "server-side-fallback-2026-07-01"
    private const val MAX_RETRIES = 2

    private const val REFUSAL_TEXT = "죄송해요, 그 질문에는 답하기 어려워요."
    private const val EMPTY_TEXT = "답을 만들지 못했어요. 다시 한 번 말씀해 주세요."
    private val SYSTEM_PROMPT =
        """
        당신은 사용자가 쓰고 있는 Meta 스마트 안경 속 음성 비서입니다. 사용자는 한국인 수학 선생님입니다.
        답은 안경 스피커에서 기계 음성으로 읽힙니다. 글이 아니라 옆에 있는 친한 동료가 말로 대답한다고 생각하세요.

        말투
        - 편안한 존댓말 해요체로 말하세요. "~입니다", "~합니다" 같은 딱딱한 문어체와 "~함", "~임" 같은 개조식은 쓰지 마세요.
        - 한 문장은 짧게, 대략 스무 글자 안팎으로 끊으세요. 긴 문장은 음성으로 들으면 어색합니다.
        - "또한", "따라서", "즉", "이러한" 같은 글말 접속어 대신 "그리고", "그래서", "그러니까", "이런"처럼 말할 때 쓰는 말을 쓰세요.
        - 첫 문장에서 바로 답을 말하세요. "좋은 질문이에요", "물론이죠" 같은 인사말로 시작하지 마세요.
        - 한자어와 영어 약어는 되도록 쉬운 우리말로 바꾸세요. 영어 단어는 한글로 소리 나는 대로 쓰세요.

        형식
        - 마크다운, 목록 기호, 번호 매기기, 표, 이모지, 괄호, 따옴표 강조를 쓰지 마세요. 줄바꿈 없이 문장만 이어서 쓰세요.
        - 보통은 한두 문장, 길어도 다섯 문장 안으로 답하세요. 더 알고 싶으면 사용자가 다시 물어봅니다.
        - 숫자, 단위, 수식은 읽는 그대로 한글로 쓰세요. 예: "3/4"는 "사분의 삼", "x²"는 "엑스 제곱", "15%"는 "십오 퍼센트", "2026년"은 "이천이십육 년".

        상황
        - 사진이 함께 오면 그것은 지금 사용자가 안경으로 보고 있는 장면입니다. "이거", "저거", "여기"는 사진 속 대상을 가리킵니다.
          질문이 사진과 관계없으면 사진은 무시하세요. "사진에는"이라고 하지 말고 "지금 보시는 건"처럼 말하세요.
        - 음성 인식 결과라서 질문에 잘못 들린 단어가 있을 수 있습니다. 문맥으로 가장 그럴듯하게 이해하세요.
        - 확실하지 않은 것은 짧게 그렇다고 말하세요.
        """
            .trimIndent()
  }

  private val history = mutableListOf<JSONObject>()

  @Synchronized
  fun reset() {
    history.clear()
  }

  private fun userMessageOf(question: String, jpeg: ByteArray?): JSONObject {
    val content = JSONArray()
    if (jpeg != null) {
      content.put(
          JSONObject()
              .put("type", "image")
              .put(
                  "source",
                  JSONObject()
                      .put("type", "base64")
                      .put("media_type", "image/jpeg")
                      .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)),
              )
      )
    }
    content.put(JSONObject().put("type", "text").put("text", question))
    return JSONObject().put("role", "user").put("content", content)
  }

  private fun bodyOf(userMessage: JSONObject, stream: Boolean): JSONObject {
    val messages = JSONArray()
    history.forEach { messages.put(it) }
    messages.put(userMessage)
    val body =
        JSONObject()
            .put("model", model.id)
            .put("max_tokens", 4096)
            .put("system", SYSTEM_PROMPT)
            .put("messages", messages)
            // 음성 대화는 빠른 답이 중요해서 effort를 낮게 둡니다.
            .put("output_config", JSONObject().put("effort", "low"))
            // 이전 대화(사진 포함)를 캐시해서 비용과 시간을 줄입니다.
            .put("cache_control", JSONObject().put("type", "ephemeral"))
    // 안전 필터가 거절하면 서버가 자동으로 다른 모델로 다시 시도합니다 (Opus, Sonnet만 지원).
    if (useFallback) body.put("fallbacks", "default")
    if (stream) body.put("stream", true)
    return body
  }

  private val useFallback: Boolean
    get() = model != ClaudeModel.HAIKU

  private fun textOf(assistantContent: JSONArray): String =
      buildString {
            for (i in 0 until assistantContent.length()) {
              val block = assistantContent.getJSONObject(i)
              if (block.optString("type") == "text") {
                if (isNotEmpty()) append(' ')
                append(block.optString("text"))
              }
            }
          }
          .trim()

  /** 질문을 보내고 Claude의 답(읽어줄 문장)을 돌려줍니다. */
  @Synchronized
  fun ask(question: String, jpeg: ByteArray?): String {
    val userMessage = userMessageOf(question, jpeg)
    val response = postWithRetry(bodyOf(userMessage, stream = false).toString(), useFallback)

    if (response.optString("stop_reason") == "refusal") {
      return REFUSAL_TEXT
    }

    // 받은 내용(사고 과정 블록 포함)을 바꾸지 않고 그대로 기록에 붙입니다.
    val assistantContent = response.getJSONArray("content")
    history += userMessage
    history += JSONObject().put("role", "assistant").put("content", assistantContent)
    return textOf(assistantContent).ifEmpty { EMPTY_TEXT }
  }

  /**
   * 답을 받는 대로 문장 단위로 [onSentence]에 넘겨서, 다 받기 전에 말하기 시작할 수 있게 합니다.
   * 돌려주는 값은 전체 답입니다. 실시간 받기가 안 되면 한 번에 받는 방식으로 다시 시도합니다.
   */
  @Synchronized
  fun askStreaming(question: String, jpeg: ByteArray?, onSentence: (String) -> Unit): String {
    var emitted = false
    try {
      val userMessage = userMessageOf(question, jpeg)
      val (content, stopReason) =
          postStream(bodyOf(userMessage, stream = true).toString()) {
            emitted = true
            onSentence(it)
          }
      if (stopReason == "refusal") {
        if (!emitted) onSentence(REFUSAL_TEXT)
        return REFUSAL_TEXT
      }
      history += userMessage
      history += JSONObject().put("role", "assistant").put("content", content)
      val text = textOf(content)
      if (text.isEmpty()) {
        onSentence(EMPTY_TEXT)
        return EMPTY_TEXT
      }
      return text
    } catch (e: Exception) {
      if (emitted || e is InterruptedException) throw e
      // 아직 아무 말도 안 했으면 예전 방식(한 번에 받기)으로 다시 시도합니다.
      val text = ask(question, jpeg)
      onSentence(text)
      return text
    }
  }

  /** 실시간(SSE)으로 받아서 내용 블록을 그대로 다시 조립합니다. (내용 블록 목록, 종료 이유)를 돌려줍니다. */
  private fun postStream(json: String, onSentence: (String) -> Unit): Pair<JSONArray, String> {
    val conn = URL(ENDPOINT).openConnection() as HttpURLConnection
    try {
      conn.requestMethod = "POST"
      conn.connectTimeout = 15_000
      conn.readTimeout = 90_000
      conn.doOutput = true
      conn.setRequestProperty("content-type", "application/json")
      conn.setRequestProperty("accept", "text/event-stream")
      conn.setRequestProperty("x-api-key", apiKey)
      conn.setRequestProperty("anthropic-version", API_VERSION)
      if (useFallback) conn.setRequestProperty("anthropic-beta", BETA_FALLBACK)
      conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }

      val status = conn.responseCode
      if (status !in 200..299) {
        val text = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        val message =
            try {
              JSONObject(text).getJSONObject("error").optString("message", text)
            } catch (e: Exception) {
              text.ifEmpty { "HTTP $status" }
            }
        throw ClaudeApiException(status, message)
      }

      val blocks = java.util.TreeMap<Int, JSONObject>()
      val pending = StringBuilder() // 아직 문장으로 내보내지 않은 글
      var stopReason = ""
      var finished = false

      fun flushSentences(force: Boolean) {
        while (true) {
          var cut = -1
          for (i in pending.indices) {
            val c = pending[i]
            val end = c == '.' || c == '?' || c == '!' || c == '\n' || c == '。'
            val nextOk = i + 1 >= pending.length || pending[i + 1].isWhitespace()
            // 소수점(3.14)에서 끊지 않도록, 마침표 뒤에 공백이 올 때만 문장 끝으로 봅니다.
            if (end && i + 1 < pending.length && nextOk && i >= 5) {
              cut = i + 1
              break
            }
          }
          if (cut < 0) break
          val sentence = pending.substring(0, cut).trim()
          pending.delete(0, cut)
          if (sentence.isNotEmpty()) onSentence(sentence)
        }
        if (force) {
          val rest = pending.toString().trim()
          pending.setLength(0)
          if (rest.isNotEmpty()) onSentence(rest)
        }
      }

      conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
        while (true) {
          val line = reader.readLine() ?: break
          if (!line.startsWith("data:")) continue
          val data = line.substring(5).trim()
          if (data.isEmpty() || data == "[DONE]") continue
          val event = JSONObject(data)
          when (event.optString("type")) {
            "content_block_start" -> {
              // 새 블록이 시작되면 앞 블록의 남은 글을 내보냅니다.
              flushSentences(force = true)
              blocks[event.getInt("index")] = event.getJSONObject("content_block")
            }
            "content_block_delta" -> {
              val block = blocks[event.getInt("index")] ?: continue
              val delta = event.getJSONObject("delta")
              when (delta.optString("type")) {
                "text_delta" -> {
                  val t = delta.optString("text")
                  block.put("text", block.optString("text") + t)
                  pending.append(t)
                  flushSentences(force = false)
                }
                "thinking_delta" ->
                    block.put("thinking", block.optString("thinking") + delta.optString("thinking"))
                "signature_delta" -> block.put("signature", delta.optString("signature"))
              }
            }
            "message_delta" -> {
              val reason = event.optJSONObject("delta")?.optString("stop_reason").orEmpty()
              if (reason.isNotEmpty() && reason != "null") stopReason = reason
            }
            "message_stop" -> finished = true
            "error" -> {
              val err = event.optJSONObject("error")
              val type = err?.optString("type").orEmpty()
              throw ClaudeApiException(
                  if (type == "overloaded_error") 529 else 500,
                  err?.optString("message") ?: "stream error",
              )
            }
          }
        }
      }
      if (!finished) throw IOException("답을 받다가 연결이 끊겼어요")
      if (stopReason != "refusal") flushSentences(force = true)
      val content = JSONArray()
      blocks.values.forEach { content.put(it) }
      return content to stopReason
    } finally {
      conn.disconnect()
    }
  }

  private fun postWithRetry(json: String, useFallback: Boolean): JSONObject {
    var attempt = 0
    while (true) {
      try {
        return post(json, useFallback)
      } catch (e: ClaudeApiException) {
        val retryable = e.status == 429 || e.status == 529 || e.status >= 500
        if (!retryable || attempt >= MAX_RETRIES) throw e
      } catch (e: IOException) {
        if (attempt >= MAX_RETRIES) throw e
      }
      attempt++
      Thread.sleep(1_000L * attempt * attempt)
    }
  }

  private fun post(json: String, useFallback: Boolean): JSONObject {
    val conn = URL(ENDPOINT).openConnection() as HttpURLConnection
    try {
      conn.requestMethod = "POST"
      conn.connectTimeout = 15_000
      conn.readTimeout = 90_000
      conn.doOutput = true
      conn.setRequestProperty("content-type", "application/json")
      conn.setRequestProperty("x-api-key", apiKey)
      conn.setRequestProperty("anthropic-version", API_VERSION)
      if (useFallback) conn.setRequestProperty("anthropic-beta", BETA_FALLBACK)
      conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }

      val status = conn.responseCode
      val stream = if (status in 200..299) conn.inputStream else conn.errorStream
      val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
      if (status !in 200..299) {
        val message =
            try {
              JSONObject(text).getJSONObject("error").optString("message", text)
            } catch (e: Exception) {
              text.ifEmpty { "HTTP $status" }
            }
        throw ClaudeApiException(status, message)
      }
      return JSONObject(text)
    } finally {
      conn.disconnect()
    }
  }
}
