package com.dsh.meetingnotes.net

import android.util.Log
import com.dsh.meetingnotes.data.AppPrefs
import com.dsh.meetingnotes.data.TranscriptSegment
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.google.gson.annotations.SerializedName
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * DeepSeek Chat API 客户端。
 *
 * 职责边界要先说清楚：DeepSeek **不做语音识别**（它的开放 API 只有对话模型）。
 * 语音转文字全部由手机系统识别引擎完成，这个类负责后面那一步——
 * 把粗糙的、带口水和错字的转写文本，整理成一份能直接发群里的会议纪要。
 */
class DeepSeekClient(private val prefs: AppPrefs) {

    sealed interface Result {
        data class Ok(val content: String, val usage: Usage?) : Result
        data class Fail(val message: String, val httpCode: Int = -1) : Result
    }

    data class Usage(
        @SerializedName("prompt_tokens") val promptTokens: Int = 0,
        @SerializedName("completion_tokens") val completionTokens: Int = 0,
        @SerializedName("total_tokens") val totalTokens: Int = 0
    )

    // ---------- 请求体 ----------

    private data class ChatRequest(
        val model: String,
        val messages: List<Msg>,
        val temperature: Double,
        @SerializedName("max_tokens") val maxTokens: Int,
        val stream: Boolean = false
    )

    private data class Msg(val role: String, val content: String)

    // ---------- 响应体 ----------

    private data class ChatResponse(
        val id: String? = null,
        val model: String? = null,
        val choices: List<Choice>? = null,
        val usage: Usage? = null,
        val error: ApiError? = null
    )

    private data class Choice(
        val index: Int = 0,
        val message: Msg? = null,
        @SerializedName("finish_reason") val finishReason: String? = null
    )

    private data class ApiError(val message: String? = null, val type: String? = null)

    private val gson = Gson()

    private val http: OkHttpClient = OkHttpClient.Builder()
        // 长会议纪要是一次性生成，输出可能几千字，读超时要给足
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * 生成会议纪要。**这是阻塞调用，请放在 IO 线程**。
     *
     * @param segments 转写时间轴
     * @param meetingTitle 会议标题（可空）
     * @param extraInstruction 用户在界面上补充的要求，比如"重点标出风险项"
     */
    fun generateMinutes(
        segments: List<TranscriptSegment>,
        meetingTitle: String? = null,
        extraInstruction: String? = null
    ): Result {
        val key = prefs.apiKey
        if (key.isBlank()) {
            return Result.Fail("没有配置 DeepSeek API Key。请到「设置」里填写。")
        }

        val transcript = buildTranscript(segments)
        if (transcript.isBlank()) {
            return Result.Fail("转写内容为空，先开会记录点内容吧。")
        }

        val userPrompt = buildUserPrompt(transcript, meetingTitle, extraInstruction)

        val body = ChatRequest(
            model = prefs.model,
            messages = listOf(
                Msg("system", SYSTEM_PROMPT),
                Msg("user", userPrompt)
            ),
            // 纪要要忠实原文，温度压低
            temperature = 0.3,
            maxTokens = 4096
        )

        val payload = gson.toJson(body)
        val request = Request.Builder()
            .url(ENDPOINT)
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON))
            .build()

        return try {
            http.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val hint = parseApiError(raw)
                    Log.w(TAG, "HTTP ${resp.code}: $raw")
                    return Result.Fail(humanizeHttpError(resp.code, hint), resp.code)
                }

                val parsed = try {
                    gson.fromJson(raw, ChatResponse::class.java)
                } catch (e: JsonSyntaxException) {
                    Log.e(TAG, "响应解析失败", e)
                    return Result.Fail("返回内容解析失败：${e.message}")
                }

                val content = parsed?.choices?.firstOrNull()?.message?.content
                if (content.isNullOrBlank()) {
                    val err = parsed?.error?.message
                    Result.Fail(err ?: "模型返回了空内容（finish_reason=${parsed?.choices?.firstOrNull()?.finishReason}）")
                } else {
                    Result.Ok(content.trim(), parsed.usage)
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "网络错误", e)
            Result.Fail("网络错误：${e.message ?: "连接失败"}。检查手机网络，或确认能访问 api.deepseek.com。")
        } catch (t: Throwable) {
            Log.e(TAG, "请求异常", t)
            Result.Fail("请求异常：${t.javaClass.simpleName} ${t.message.orEmpty()}")
        }
    }

    /** 设置页的"测试连接"用：发一个最小请求验证 Key 和网络 */
    fun testConnection(): Result {
        val key = prefs.apiKey
        if (key.isBlank()) return Result.Fail("还没填 API Key")

        val body = ChatRequest(
            model = prefs.model,
            messages = listOf(Msg("user", "回复两个字：正常")),
            temperature = 0.0,
            maxTokens = 16
        )

        val request = Request.Builder()
            .url(ENDPOINT)
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(gson.toJson(body).toRequestBody(JSON))
            .build()

        return try {
            http.newCall(request).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return Result.Fail(
                        humanizeHttpError(resp.code, parseApiError(raw)),
                        resp.code
                    )
                }
                val parsed = gson.fromJson(raw, ChatResponse::class.java)
                val content = parsed?.choices?.firstOrNull()?.message?.content
                if (content.isNullOrBlank()) Result.Fail("连接成功但没返回内容") else Result.Ok(content.trim(), parsed.usage)
            }
        } catch (e: IOException) {
            Result.Fail("网络不通：${e.message ?: "连接失败"}")
        } catch (t: Throwable) {
            Result.Fail("异常：${t.javaClass.simpleName} ${t.message.orEmpty()}")
        }
    }

    // ---------- 提示词 ----------

    private fun buildTranscript(segments: List<TranscriptSegment>): String {
        val sb = StringBuilder()
        for (seg in segments) {
            if (seg.text.isBlank()) continue
            sb.append('[').append(TranscriptSegment.stamp(seg.startMs)).append("] ")
            sb.append(seg.text).append('\n')
        }
        return sb.toString().trim()
    }

    private fun buildUserPrompt(
        transcript: String,
        title: String?,
        extra: String?
    ): String {
        val sb = StringBuilder()
        if (!title.isNullOrBlank()) {
            sb.append("会议主题（人工填写，可能不准确）：").append(title).append("\n\n")
        }
        sb.append("以下是手机语音识别引擎产出的原始转写，带 [mm:ss] 时间戳，")
        sb.append("必然存在同音错字、漏字、重复和口语废话。请据此整理纪要：\n\n")
        sb.append("---- 转写开始 ----\n")
        sb.append(transcript)
        sb.append("\n---- 转写结束 ----")
        if (!extra.isNullOrBlank()) {
            sb.append("\n\n额外要求：").append(extra)
        }
        return sb.toString()
    }

    private fun parseApiError(raw: String): String? = try {
        gson.fromJson(raw, ChatResponse::class.java)?.error?.message
    } catch (t: Throwable) {
        null
    }

    private fun humanizeHttpError(code: Int, apiMessage: String?): String = when (code) {
        400 -> "请求被拒绝（400）：${apiMessage ?: "参数有问题，试试换一个模型"}"
        401 -> "API Key 无效（401）。检查是否复制完整、有没有多余空格。"
        402 -> "账户余额不足（402），去 DeepSeek 控制台充值。"
        422 -> "参数不合法（422）：${apiMessage ?: "可能是模型名写错了"}"
        429 -> "请求太频繁（429），等几秒再试。"
        500, 502, 503 -> "DeepSeek 服务端异常（$code），稍后重试。"
        else -> "请求失败（$code）：${apiMessage ?: "未知错误"}"
    }

    companion object {
        private const val TAG = "DeepSeekClient"
        private const val ENDPOINT = "https://api.deepseek.com/chat/completions"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * 系统提示词。
         *
         * 写法上有几个刻意的地方：
         *  - 明确禁止编造：ASR 错字很容易让模型"顺着猜"，必须钉死"不确定就标注"
         *  - 要求保留时间戳：方便回听录音定位
         *  - 明确要求输出 Markdown：后面导出直接就是格式化文档
         */
        private val SYSTEM_PROMPT = """
你是一名专业的中文会议记录员。你会收到一段由手机语音识别引擎生成的会议原始转写，
它带有 [mm:ss] 时间戳，并且一定包含同音字错误、漏字、断句错误、重复语句和口语废话。

你的任务是把它整理成一份可以直接发送给参会者的会议纪要。

整理规则：
1. 忠实原文。只做「修复」不做「创作」：修正明显的同音字/错别字、去掉"嗯""那个""就是说"
   这类口头语、合并被切断的重复句子。绝对不要添加转写里没有的信息、数字、人名或结论。
2. 如果某处因为识别错误而无法确定原意，用 [听不清] 标出，不要猜。
3. 按议题分段。识别出话题切换的地方，用小标题概括该段主题（例如"## 一、Q3 排期确认"）。
   无法概括时就按时间顺序自然分段。
4. 如果从内容能明确判断出不同说话人，用「说话人A」「说话人B」标注；无法判断就不要编造，
   直接按段落呈现。
5. 保留关键时间戳，格式为 (12:34)，放在对应内容后面，方便回听录音核对。
6. 最后必须给出以下三节（没有内容就写"无"）：
   - ## 待办事项：每条形如 "- [ ] 事项内容（负责人，截止时间）"，用 Markdown 复选框
   - ## 关键决议
   - ## 待确认问题
7. 输出使用 Markdown。不要写任何开场白、客套话或"以下是整理结果"之类的引导语，
    直接从纪要正文开始。
""".trimIndent()
    }
}
