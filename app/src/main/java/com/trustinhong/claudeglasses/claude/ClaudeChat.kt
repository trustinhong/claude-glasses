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

  /** 질문을 보내고 Claude의 답(읽어줄 문장)을 돌려줍니다. */
  @Synchronized
  fun ask(question: String, jpeg: ByteArray?): String {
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
    val userMessage = JSONObject().put("role", "user").put("content", content)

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
    val useFallback = model != ClaudeModel.HAIKU
    if (useFallback) body.put("fallbacks", "default")

    val response = postWithRetry(body.toString(), useFallback)

    if (response.optString("stop_reason") == "refusal") {
      return "죄송해요, 그 질문에는 답하기 어려워요."
    }

    // 받은 내용(사고 과정 블록 포함)을 바꾸지 않고 그대로 기록에 붙입니다.
    val assistantContent = response.getJSONArray("content")
    history += userMessage
    history += JSONObject().put("role", "assistant").put("content", assistantContent)

    val text = buildString {
      for (i in 0 until assistantContent.length()) {
        val block = assistantContent.getJSONObject(i)
        if (block.optString("type") == "text") {
          if (isNotEmpty()) append(' ')
          append(block.optString("text"))
        }
      }
    }
    return text.trim().ifEmpty { "답을 만들지 못했어요. 다시 한 번 말씀해 주세요." }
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
