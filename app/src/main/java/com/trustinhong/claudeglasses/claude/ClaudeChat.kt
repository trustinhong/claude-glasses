package com.trustinhong.claudeglasses.claude

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaMessageParam
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import java.time.Duration
import java.util.Base64

/**
 * Claude와의 대화 한 묶음. 질문(+안경 사진)을 보내고 답을 받습니다.
 * 대화 기록은 앞에서부터 그대로 쌓기만 합니다 (중간을 고치지 않아야 캐시와 사고 과정이 유지됨).
 * 네트워크를 쓰므로 반드시 백그라운드 스레드에서 호출하세요.
 */
class ClaudeChat(apiKey: String) {
  companion object {
    const val MODEL = "claude-opus-5-5"

    private val SYSTEM_PROMPT =
        """
        당신은 사용자가 쓰고 있는 Meta 스마트 안경 속 음성 비서입니다. 사용자는 한국인 수학 선생님입니다.
        - 답은 안경 스피커에서 한국어 음성으로 읽힙니다. 마크다운, 목록 기호, 표, 이모지, 괄호 속 영어 병기는 쓰지 마세요.
        - 말하듯 자연스럽게, 보통은 한두 문장에서 길어도 다섯 문장 안으로 답하세요. 더 알고 싶으면 사용자가 다시 물어봅니다.
        - 숫자, 단위, 수식은 소리 내어 읽기 쉽게 한국어로 풀어 쓰세요. 예: "3/4"는 "사분의 삼", "x²"는 "엑스 제곱".
        - 사진이 함께 오면 그것은 지금 사용자가 안경으로 보고 있는 장면입니다. "이거", "저거", "여기"는 사진 속 대상을 가리킵니다.
          질문이 사진과 관계없으면 사진은 무시하세요. 사진에 대해 말할 때 "사진에는"이라고 하지 말고 "지금 보시는 건"처럼 말하세요.
        - 음성 인식 결과라서 질문에 오타나 잘못 들린 단어가 있을 수 있습니다. 문맥으로 가장 그럴듯하게 이해하세요.
        - 확실하지 않은 것은 짧게 그렇다고 말하세요.
        """
            .trimIndent()
  }

  private val client: AnthropicClient =
      AnthropicOkHttpClient.builder().apiKey(apiKey).timeout(Duration.ofSeconds(90)).build()

  private val history = mutableListOf<BetaMessageParam>()

  @Synchronized
  fun reset() {
    history.clear()
  }

  /** 질문을 보내고 Claude의 답(읽어줄 문장)을 돌려줍니다. */
  @Synchronized
  fun ask(question: String, jpeg: ByteArray?): String {
    val blocks = mutableListOf<BetaContentBlockParam>()
    if (jpeg != null) {
      blocks +=
          BetaContentBlockParam.ofImage(
              BetaImageBlockParam.builder()
                  .source(
                      BetaBase64ImageSource.builder()
                          .data(Base64.getEncoder().encodeToString(jpeg))
                          .mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
                          .build()
                  )
                  .build()
          )
    }
    blocks += BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(question).build())
    val userMessage = BetaMessageParam.ofUserOfContentBlockParams(blocks)

    val params =
        MessageCreateParams.builder()
            .model(MODEL)
            .maxTokens(4096L)
            .system(SYSTEM_PROMPT)
            .messages(history + userMessage)
            // 음성 대화는 빠른 답이 중요해서 effort를 낮게 둡니다.
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
            // 이전 대화(사진 포함)를 캐시해서 비용과 시간을 줄입니다.
            .cacheControl(BetaCacheControlEphemeral.builder().build())
            // 안전 필터가 거절하면 서버가 자동으로 다른 모델로 다시 시도합니다.
            .fallbacksDefault()
            .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
            .build()

    val response = client.beta().messages().create(params)

    if (response.stopReason().orElse(null) == BetaStopReason.REFUSAL) {
      return "죄송해요, 그 질문에는 답하기 어려워요."
    }

    history += userMessage
    history += response.toParam()

    val text =
        response.content().mapNotNull { block -> block.text().orElse(null)?.text() }.joinToString(" ").trim()
    return text.ifEmpty { "답을 만들지 못했어요. 다시 한 번 말씀해 주세요." }
  }
}
