package com.dsh.meetingnotes.speech

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.dsh.meetingnotes.data.TranscriptSegment
import com.dsh.meetingnotes.util.TextCleaner
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.WaveReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.sqrt

/**
 * sherpa-onnx 离线识别引擎（k2-fsa，v1.13.8 对应 JNI）。
 *
 * 解决什么：系统 SpeechRecognizer 的质量完全取决于手机厂商的语音服务，
 * 在教室这种远场大空间里往往很差。sherpa-onnx 的中英双语流式模型
 * （Zipformer Transducer，int8 量化）是内置在 App 里的，不依赖厂商、
 * 不联网、不要钱，实时转写和录音文件转写共用同一个模型。
 *
 * 实时路径：自己开 AudioRecord（16k/单声道/16bit）读麦克风，喂给
 * [OnlineRecognizer] 的流，端点检测（静音 1.4s 或最长 20s）触发一句定稿。
 *
 * 文件路径：[transcribeFile] 用 [WaveReader] 读 WAV，同样按端点切成
 * 一句一句，时间戳按采样位置换算（16k 下是准确的）。
 *
 * 模型：打进 APK 的 assets（约 200MB），首次启动拷到 filesDir 后从磁盘加载，
 * 和官方 Demo 的加载路径保持一致（更稳）。
 */
class SherpaEngine(
    private val context: Context,
    private val listener: Listener
) {

    enum class State { IDLE, LOADING, LISTENING, STOPPED, ERROR }

    interface Listener {
        fun onPartial(text: String)
        fun onSegment(segment: TranscriptSegment)
        fun onState(state: State, detail: String)
        fun onLevel(level: Float)
    }

    private val appContext = context.applicationContext

    @Volatile
    private var running = false

    private var thread: Thread? = null
    private var recognizer: OnlineRecognizer? = null

    /** 中英双语模型固定，无需按语言配置；热词等后续可扩展 */
    fun configure(languageTag: String, preferOffline: Boolean) = Unit

    /** 启动实时识别。模型加载在后台线程做，界面先显示"加载中"。 */
    fun start(): Boolean {
        if (running) return true
        running = true
        thread = Thread({ runRealtime() }, "sherpa-recognition").apply { start() }
        return true
    }

    fun stop() {
        // 关键：后台识别线程可能正卡在 audioRecord.read 或 decode 上，
        // 如果主线程直接 release() 识别器，后台线程下一步就会用到已释放的
        // 原生对象 → C++ 段错误（表现为点停止秒退、且没有任何错误弹窗）。
        running = false
        waitThread()
        // 线程已退出、不再触碰原生对象，此时释放才安全
        safeReleaseRecognizer()
        listener.onState(State.STOPPED, "已暂停")
    }

    fun release() {
        running = false
        waitThread()
        safeReleaseRecognizer()
    }

    /** 等后台识别线程真正结束（最多等 1.5 秒），避免与原生对象抢用 */
    private fun waitThread() {
        val t = thread ?: return
        if (t == Thread.currentThread()) return
        try {
            t.join(1500)
        } catch (_: InterruptedException) {
        }
        thread = null
    }

    private fun safeReleaseRecognizer() {
        try {
            recognizer?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "release recognizer 出错", t)
        }
        recognizer = null
    }

    // ---------------- 实时路径 ----------------

    private fun runRealtime() {
        try {
            if (!ensureModel()) {
                listener.onState(State.ERROR, "离线模型缺失或损坏，无法启动")
                running = false
                return
            }
            listener.onState(State.LOADING, "正在加载离线识别模型（约 200MB）…")

            val rec = createRecognizer()
            recognizer = rec
            runAudioLoop(rec)
        } catch (t: Throwable) {
            Log.e(TAG, "sherpa 实时识别失败", t)
            running = false
            listener.onState(State.ERROR, "离线识别启动失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun runAudioLoop(rec: OnlineRecognizer) {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            listener.onState(State.ERROR, "无法初始化麦克风")
            running = false
            return
        }

        val audioRecord = AudioRecord(
            // 用 VOICE_RECOGNITION 而不是默认 MIC：
            // MIC 会叠加为"打电话"调的降噪/自动增益，远场小声（比如电脑外放）反而被压掉；
            // VOICE_RECOGNITION 是给离线 ASR 用的原始人声通道，更干净。
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, sampleRate / 10 * 2)
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            listener.onState(State.ERROR, "打不开麦克风（可能被占用）")
            running = false
            return
        }

        val stream = rec.createStream("")
        val buf = ShortArray(sampleRate / 10) // 100ms
        val baseElapsed = SystemClock.elapsedRealtime()
        var lastEndMs = 0L

        audioRecord.startRecording()
        listener.onState(State.LISTENING, "正在聆听（离线引擎）…")

        try {
            while (running) {
                val n = audioRecord.read(buf, 0, buf.size)
                if (n <= 0) {
                    Thread.sleep(5)
                    continue
                }

                // 远场（电脑外放、教室后排）声音小，乘一个温和增益；
                // 再做软限幅，防止大声说话时削波失真。
                val samples = FloatArray(n) {
                    var s = (buf[it] / 32768.0f) * 2.2f
                    if (s > 1f) s = 1f else if (s < -1f) s = -1f
                    s
                }
                stream.acceptWaveform(samples, sampleRate)
                while (rec.isReady(stream)) rec.decode(stream)

                if (rec.isEndpoint(stream)) {
                    // 句尾补 0.8s 尾音，避免吞掉最后几个字
                    stream.acceptWaveform(FloatArray((sampleRate * 0.8).toInt()), sampleRate)
                    while (rec.isReady(stream)) rec.decode(stream)

                    val text = rec.getResult(stream).text
                    rec.reset(stream)

                    val endMs = SystemClock.elapsedRealtime() - baseElapsed
                    if (text.isNotBlank()) {
                        listener.onSegment(
                            TranscriptSegment(
                                startMs = lastEndMs,
                                endMs = endMs,
                                text = TextCleaner.cleanSegment(text),
                                isFinal = true,
                                source = TranscriptSegment.SOURCE_SYSTEM
                            )
                        )
                        lastEndMs = endMs
                    }
                    listener.onPartial("")
                } else {
                    val partial = rec.getResult(stream).text
                    if (partial.isNotBlank()) {
                        listener.onPartial(TextCleaner.cleanSegment(partial))
                    }
                }
                listener.onLevel(levelOf(buf, n))
            }
        } finally {
            try {
                audioRecord.stop()
            } catch (_: Throwable) {
            }
            audioRecord.release()
            try {
                stream.release()
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------- 文件转写路径 ----------------

    /**
     * 把 WAV 录音转成带时间戳的文字段落（流式模型 + 端点切句）。
     * @param onProgress done/total 为采样点数进度，partial 为当前句预览
     */
    suspend fun transcribeFile(
        file: File,
        onProgress: (done: Int, total: Int, partial: String) -> Unit
    ): List<TranscriptSegment> = withContext(Dispatchers.IO) {
        val out = mutableListOf<TranscriptSegment>()
        if (!file.exists() || file.length() < 44L) return@withContext out
        if (!ensureModel()) return@withContext out

        val rec = createRecognizer()
        try {
            val wave = WaveReader.readWave(file.absolutePath)
            if (wave.sampleRate != 16_000) {
                Log.w(TAG, "录音采样率 ${wave.sampleRate}，需要 16k")
                return@withContext out
            }

            val stream = rec.createStream("")
            try {
                val chunk = 3200 // 0.2s 一段喂入
                var i = 0
                var lastEndMs = 0L
                val totalSamples = wave.samples.size

                while (i < totalSamples && running) {
                    val end = min(i + chunk, totalSamples)
                    val seg = wave.samples.copyOfRange(i, end)
                    stream.acceptWaveform(seg, wave.sampleRate)
                    while (rec.isReady(stream)) rec.decode(stream)

                    if (rec.isEndpoint(stream)) {
                        val text = rec.getResult(stream).text
                        rec.reset(stream)
                        val endMs = end.toLong() * 1000L / wave.sampleRate
                        if (text.isNotBlank()) {
                            val seg = TranscriptSegment(
                                startMs = lastEndMs,
                                endMs = endMs,
                                text = TextCleaner.cleanSegment(text),
                                isFinal = true,
                                source = TranscriptSegment.SOURCE_FILE
                            )
                            out.add(seg)
                            // 和实时路径一样，每段立即回调，调用方可以边转边落库
                            listener.onSegment(seg)
                            lastEndMs = endMs
                        }
                    } else {
                        val partial = rec.getResult(stream).text
                        onProgress(
                            end, totalSamples,
                            if (partial.isNotBlank()) TextCleaner.cleanSegment(partial) else ""
                        )
                    }
                    i = end
                }

                // 收尾：把剩余内容刷出来
                stream.inputFinished()
                while (rec.isReady(stream)) rec.decode(stream)
                val tail = rec.getResult(stream).text
                if (tail.isNotBlank()) {
                    val seg = TranscriptSegment(
                        startMs = lastEndMs,
                        endMs = totalSamples.toLong() * 1000L / wave.sampleRate,
                        text = TextCleaner.cleanSegment(tail),
                        isFinal = true,
                        source = TranscriptSegment.SOURCE_FILE
                    )
                    out.add(seg)
                    listener.onSegment(seg)
                }
            } finally {
                try {
                    stream.release()
                } catch (_: Throwable) {
                }
            }
        } finally {
            rec.release()
        }
        out
    }

    // ---------------- 模型与识别器 ----------------

    private fun ensureModel(): Boolean {
        val outDir = File(appContext.filesDir, MODEL_DIR)
        if (outDir.exists()) {
            val allPresent = MODEL_FILES.all {
                val f = File(outDir, it)
                f.exists() && f.length() > 1000
            }
            if (allPresent) return true
        }
        return try {
            outDir.mkdirs()
            for (name in MODEL_FILES) {
                appContext.assets.open("$MODEL_DIR/$name").use { input ->
                    File(outDir, name).outputStream().use { output -> input.copyTo(output) }
                }
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "模型拷贝失败", t)
            false
        }
    }

    private fun createRecognizer(): OnlineRecognizer {
        val dir = File(appContext.filesDir, MODEL_DIR).absolutePath
        val config = OnlineRecognizerConfig(
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$dir/encoder.int8.onnx",
                    decoder = "$dir/decoder.onnx",
                    joiner = "$dir/joiner.int8.onnx"
                ),
                tokens = "$dir/tokens.txt",
                numThreads = 2,
                modelType = "zipformer"
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0f),
                rule2 = EndpointRule(true, 1.4f, 0f),
                rule3 = EndpointRule(false, 0f, 20f)
            ),
            enableEndpoint = true
        )
        // assetManager 传 null = 从文件系统加载
        return OnlineRecognizer(null, config)
    }

    /** 从 16bit PCM 算一个 0..1 的电平，给界面波形条用 */
    private fun levelOf(buf: ShortArray, n: Int): Float {
        if (n <= 0) return 0f
        var sum = 0f
        for (i in 0 until n) sum += buf[i] * buf[i].toFloat()
        val rms = sqrt(sum / n)
        return min(1f, (rms / 32768f) * 10f)
    }

    companion object {
        private const val TAG = "SherpaEngine"

        /** 打进 APK 的模型目录名（assets 与 filesDir 下同名） */
        const val MODEL_DIR = "sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30"

        private val MODEL_FILES = listOf(
            "encoder.int8.onnx",
            "decoder.onnx",
            "joiner.int8.onnx",
            "tokens.txt"
        )

        /** 模型是否已内置在 APK 里 */
        fun isBundled(context: Context): Boolean = try {
            val names = context.assets.list(MODEL_DIR)
            !names.isNullOrEmpty() && names.size >= MODEL_FILES.size
        } catch (t: Throwable) {
            false
        }
    }
}
