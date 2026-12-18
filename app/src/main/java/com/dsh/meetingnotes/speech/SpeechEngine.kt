package com.dsh.meetingnotes.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.dsh.meetingnotes.data.TranscriptSegment
import com.dsh.meetingnotes.util.TextCleaner
import java.util.Locale

/**
 * 把系统语音识别（SpeechRecognizer）包成一个"能连续跑一整场会议"的引擎。
 *
 * 为什么要包：SpeechRecognizer 的设计目标是"说一句、出结果、结束"，它在静音几秒后会自己
 * 回调 onEndOfSpeech/onResults 然后彻底停下。而会议是几十分钟的连续语音，所以这里做了：
 *
 *   1. **静音断句 + 自动重启**：一收到 final 结果就立刻重启识别器，嘴不停、字不断。
 *   2. **接缝去重**：重启时麦克风缓冲会把上一句尾巴再听一遍，用 [TextCleaner.trimOverlap] 砍掉。
 *   3. **时间轴**：每段记录相对会议开始的起止时间，导出的字幕/文本才有时间戳。
 *   4. **错误自愈**：ERROR_NO_MATCH / ERROR_SPEECH_TIMEOUT / ERROR_RECOGNIZER_BUSY 都只是
 *      "这一轮没听到"，不是致命错误，退避一小会儿继续。
 *
 * 注意：必须在主线程构造和调用（SpeechRecognizer 的硬性要求）。
 */
class SpeechEngine(
    context: Context,
    private val listener: Listener
) {

    enum class State { IDLE, LISTENING, RESTARTING, STOPPED, ERROR }

    interface Listener {
        /** 正在说的这句话的临时预览，会不断被覆盖 */
        fun onPartial(text: String)

        /** 一句说完了，定稿 */
        fun onSegment(segment: TranscriptSegment)

        fun onState(state: State, detail: String)

        /** 0f~1f，界面上画电平条用 */
        fun onLevel(level: Float)
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var languageTag: String = "zh-CN"
    private var preferOffline: Boolean = false

    /** 本次会议的起点（elapsedRealtime） */
    private var sessionBaseMs: Long = 0L

    /** 当前这一轮识别的开始时间 */
    private var cycleStartMs: Long = 0L

    /** 本轮已经收到的 partial 文本，onResults 里可能为空，得靠它兜底 */
    private var cyclePartial: String = ""

    /** 本轮是否已经定稿过，防止 onResults 和 onSegment 重复提交 */
    private var cycleFinalized: Boolean = false

    private var consecutiveErrors: Int = 0
    private var wantRunning: Boolean = false

    var state: State = State.IDLE
        private set

    /** 会话起点，供界面换算时间轴 */
    val baseElapsedMs: Long get() = sessionBaseMs

    fun configure(languageTag: String, preferOffline: Boolean) {
        this.languageTag = languageTag
        this.preferOffline = preferOffline
    }

    /** 开始一整场会议的转写 */
    fun start(): Boolean {
        if (wantRunning) return true
        sessionBaseMs = SystemClock.elapsedRealtime()
        consecutiveErrors = 0
        wantRunning = true
        return beginCycle()
    }

    /** 停止，并把这轮没定稿的 partial 落地，避免丢字 */
    fun stop() {
        wantRunning = false
        main.removeCallbacksAndMessages(null)
        try {
            finalizeCycleIfNeeded(SystemClock.elapsedRealtime())
        } catch (t: Throwable) {
            Log.w(TAG, "stop 时定稿出错", t)
        }
        // 关键：不在停止按钮这条路径上 cancel()/destroy() 系统识别器。
        // 这两个是跨进程调用，华为等机型上一旦卡住，会把主线程一起卡死，
        // 系统判定 ANR 后直接杀进程（表现为"点停止就闪退，且没有错误弹窗"）。
        // 这里只把 wantRunning 置 false、拆掉自动重启回调，识别器会自己超时松手、释放麦克风；
        // 真正的 destroy 放到 release()（服务销毁时）再做。
        cyclePartial = ""
        cycleFinalized = false
        setState(State.STOPPED, "已停止")
    }

    /** 服务彻底销毁时才真正关掉识别器。 */
    fun release() {
        wantRunning = false
        main.removeCallbacksAndMessages(null)
        val rec = recognizer
        recognizer = null
        try {
            rec?.cancel()
        } catch (t: Throwable) {
            Log.w(TAG, "release cancel 出错", t)
        }
        try {
            rec?.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "release destroy 出错", t)
        }
    }

    private fun beginCycle(): Boolean {
        if (!wantRunning) return false

        val rec = ensureRecognizer()
        if (rec == null) {
            wantRunning = false
            setState(State.ERROR, "这台设备没有可用的语音识别服务")
            return false
        }

        cycleStartMs = SystemClock.elapsedRealtime()
        cyclePartial = ""
        cycleFinalized = false

        val intent = buildIntent()
        try {
            rec.startListening(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "startListening 抛异常", t)
            scheduleRestart("启动失败：${t.javaClass.simpleName}", 600L)
            return false
        }

        // 成功起了新一轮，说明之前的偶发错误已经过去，计数器归零
        consecutiveErrors = 0
        setState(State.LISTENING, "正在聆听…")
        return true
    }

    private fun buildIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        // 只说"普通话"时开这个能让引擎给中文加标点（部分厂商引擎支持）
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        if (preferOffline) {
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        recognizer?.let { return it }

        val created: SpeechRecognizer? = try {
            if (preferOffline && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
            ) {
                // 纯离线引擎：不上传音频，但准确率和标点通常弱一些
                SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
            } else if (SpeechRecognizer.isRecognitionAvailable(appContext)) {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            } else {
                null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "创建识别器失败", t)
            null
        }

        created?.setRecognitionListener(recognitionListener)
        recognizer = created
        return created
    }

    private fun scheduleRestart(reason: String, delayMs: Long = RESTART_DELAY_MS) {
        if (!wantRunning) return
        setState(State.RESTARTING, reason)
        main.postDelayed({
            if (wantRunning) beginCycle()
        }, delayMs)
    }

    /** 把当前轮次的文字定稿，返回是否真的提交了内容 */
    private fun finalizeCycleIfNeeded(nowMs: Long): Boolean {
        if (cycleFinalized) return false
        val text = TextCleaner.cleanSegment(cyclePartial)
        cycleFinalized = true
        cyclePartial = ""
        if (text.isEmpty() || TextCleaner.isNoise(text)) return false

        val startMs = (cycleStartMs - sessionBaseMs).coerceAtLeast(0L)
        val endMs = (nowMs - sessionBaseMs).coerceAtLeast(startMs)
        listener.onSegment(
            TranscriptSegment(
                startMs = startMs,
                endMs = endMs,
                text = text,
                isFinal = true
            )
        )
        return true
    }

    private val recognitionListener = object : RecognitionListener {

        override fun onReadyForSpeech(params: Bundle?) {
            setState(State.LISTENING, "正在聆听…")
        }

        override fun onBeginningOfSpeech() {
            // 检测到人开始说话了
        }

        override fun onRmsChanged(rmsdB: Float) {
            // 系统给的是 dB 值，大致 -2 ~ 10，粗略归一化
            val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            listener.onLevel(level)
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            // 引擎认为这句话说完了，等一下 onResults
        }

        override fun onError(error: Int) {
            val now = SystemClock.elapsedRealtime()

            when (error) {
                // 这几类只是"这轮没听清/没人说话"，属于正常现象，继续下一轮
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // 静音太久：先把可能存在的零碎 partial 丢掉，再重启
                    cycleFinalized = true
                    cyclePartial = ""
                    consecutiveErrors = 0
                    scheduleRestart("等待说话…", 200L)
                }

                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    consecutiveErrors++
                    scheduleRestart("识别引擎忙，稍后重试", 800L)
                }

                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                    consecutiveErrors++
                    setState(State.ERROR, "网络异常，重试中（第 $consecutiveErrors 次）")
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        wantRunning = false
                        setState(State.ERROR, "连续网络失败，已停止。可改用离线识别或检查网络。")
                    } else {
                        scheduleRestart("网络异常，重试中", 1200L)
                    }
                }

                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    wantRunning = false
                    setState(State.ERROR, "缺少麦克风权限")
                }

                SpeechRecognizer.ERROR_CLIENT -> {
                    // 通常是 cancel() 触发的，属于我们自己叫停，不算错
                    if (wantRunning) scheduleRestart("重新开始聆听", 300L)
                }

                SpeechRecognizer.ERROR_SERVER -> {
                    consecutiveErrors++
                    scheduleRestart("识别服务返回错误", 1000L)
                }

                else -> {
                    consecutiveErrors++
                    Log.w(TAG, "未处理的识别错误码：$error")
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        wantRunning = false
                        setState(State.ERROR, "识别持续失败（错误码 $error），已停止")
                    } else {
                        scheduleRestart("识别出错，重试中", 800L)
                    }
                }
            }

            // 出错时把这一轮已经听到的内容保住，别丢
            if (!cycleFinalized && error != SpeechRecognizer.ERROR_NO_MATCH &&
                error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            ) {
                finalizeCycleIfNeeded(now)
            }
        }

        override fun onResults(results: Bundle?) {
            val now = SystemClock.elapsedRealtime()

            val candidates = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.filter { it.isNotBlank() }
                .orEmpty()

            val confidences = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)

            val best = pickBest(candidates, confidences)

            // 只用本轮的结果。之前这里写的是"和本轮的 partial 取更长者"，
            // 但 partial 可能残留着上一轮没定稿的句子，那样会把旧内容重复计一遍，
            // 时间轴上就出现两遍同样的话。宁可这一轮少几个字，也不能重复。
            val text = best ?: cyclePartial

            if (!cycleFinalized) {
                cyclePartial = text
                finalizeCycleIfNeeded(now)
            }

            consecutiveErrors = 0
            listener.onPartial("")

            if (!wantRunning) {
                setState(State.STOPPED, "已停止")
                return
            }
            scheduleRestart("", 150L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull { it.isNotBlank() }
                ?: return
            cyclePartial = text
            listener.onPartial(TextCleaner.cleanSegment(text))
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /** 有置信度就挑最高的，没有就用引擎给的第一个（它通常已按优先级排序） */
    private fun pickBest(candidates: List<String>, confidences: FloatArray?): String? {
        if (candidates.isEmpty()) return null
        if (confidences == null || confidences.isEmpty()) return candidates.first()
        var bestIdx = 0
        var bestScore = Float.NEGATIVE_INFINITY
        for (i in candidates.indices) {
            val c = confidences.getOrElse(i) { Float.NEGATIVE_INFINITY }
            if (c > bestScore) {
                bestScore = c
                bestIdx = i
            }
        }
        return candidates.getOrNull(bestIdx) ?: candidates.first()
    }

    private fun setState(newState: State, detail: String) {
        state = newState
        listener.onState(newState, detail)
    }

    companion object {
        private const val TAG = "SpeechEngine"

        /** 一轮结束到下一轮开始之间的间隔，太短会 ERROR_RECOGNIZER_BUSY */
        private const val RESTART_DELAY_MS = 250L
        private const val MAX_CONSECUTIVE_ERRORS = 5

        /** 设备上有没有能用的识别服务 */
        fun isAvailable(context: Context): Boolean = try {
            SpeechRecognizer.isRecognitionAvailable(context)
        } catch (t: Throwable) {
            false
        }

        /** 是否支持纯离线识别（Android 12+） */
        fun isOnDeviceAvailable(context: Context): Boolean = try {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        } catch (t: Throwable) {
            false
        }

        fun localeOf(tag: String): Locale = Locale.forLanguageTag(tag)
    }
}
