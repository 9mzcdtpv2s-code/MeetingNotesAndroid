package com.dsh.meetingnotes.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.dsh.meetingnotes.data.TranscriptSegment
import com.dsh.meetingnotes.util.TextCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.coroutines.resume

/**
 * 把 App 自己录下的 WAV 会议录音，在手机里直接转成文字（会后批量转写）。
 *
 * 背景：系统 [SpeechRecognizer] 的设计目标是"实时吃麦克风流"，不能直接拿一个录好的
 * 文件来识别。Android 13（API 33）起，Google 的识别服务支持
 * [RecognizerIntent.EXTRA_AUDIO_SOURCE] —— 把一个音频文件的句柄塞给识别器，就能离线/在线
 * 识别这段文件。这个类就是围绕这个接口做的封装。
 *
 * 为什么按 60 秒分块、而不是把整个文件一次塞进去：
 *  - 一场会议录下来是几十上百 MB，一次性识别对识别服务的长度/内存都不友好，失败就得整个重来；
 *  - 分块之后每一块有真实的起止时间，时间轴、SRT 字幕、回听定位都是准的；
 *  - 某一两段有噪音识别失败，只跳过那一段，其余照常出字。
 *
 * 兼容性说明（必须诚实）：EXTRA_AUDIO_SOURCE 是系统识别服务决定的，各厂商支持程度不同。
 * 本工程录音格式固定为 16kHz / 单声道 / 16bit，正是该接口最期望的格式；但仍可能出现
 * "整块报错/不出字"的机型，此时会给出明确提示，录音文件本身不受影响（可走电脑端转写）。
 *
 * 线程要求：本类在主线程调用（SpeechRecognizer 的硬性要求），内部 IO 用 Dispatchers.IO 切走。
 */
class FileTranscriber(
    private val context: Context,
    private val listener: Listener
) {

    enum class State { IDLE, TRANSCRIBING, STOPPED, ERROR }

    interface Listener {
        /** 进度：done/total 块已处理完，partial 是当前块的实时预览 */
        fun onProgress(done: Int, total: Int, partial: String)

        /** 一个分块定稿成一段文字（带真实起止时间） */
        fun onSegment(segment: TranscriptSegment)

        /** 状态变化；ERROR 表示已中止并给出原因，STOPPED 表示正常跑完 */
        fun onState(state: State, detail: String)
    }

    private val appContext = context.applicationContext

    /** 用户取消后，当前分块尽快收尾，循环不再继续 */
    private var wantRunning = true

    fun cancel() {
        wantRunning = false
    }

    /**
     * 转写一个 WAV 文件。挂起直到全部块处理完（或出错中止）。
     * @return true = 正常跑完（可能中途有块失败被跳过）；false = 因不可恢复错误中止
     */
    suspend fun transcribe(file: File, languageTag: String): Boolean {
        if (Build.VERSION.SDK_INT < MIN_API) {
            fail("需要 Android 13（API 33）及以上才能在手机内直接转写录音文件")
            return false
        }
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            fail("这台设备没有可用的语音识别服务")
            return false
        }
        if (!file.exists() || file.length() < 44) {
            fail("录音文件不存在或已损坏")
            return false
        }

        listener.onState(State.TRANSCRIBING, "解析录音文件…")

        val info = withContext(Dispatchers.IO) { WavParser.parse(file) }
        if (info == null) {
            fail("无法解析录音文件（不是标准的 WAV）")
            return false
        }
        // 本工程录音固定 16k/mono/16bit，正好是识别服务最期望的格式；别的格式不保证
        if (info.sampleRate != SAMPLE_RATE || info.channels != 1 || info.bits != 16) {
            fail("录音格式不是 16kHz/单声道/16bit，无法在手机内转写")
            return false
        }
        if (info.durationMs <= 0) {
            fail("录音文件时长为空，无法转写")
            return false
        }

        listener.onState(State.TRANSCRIBING, "准备转写 ${TranscriptSegment.stamp(info.durationMs)} 的录音…")
        val chunks = withContext(Dispatchers.IO) { splitWav(file, info) }
        if (chunks.isEmpty()) {
            fail("录音分块失败")
            return false
        }
        val total = chunks.size

        var consecutiveErrors = 0
        for ((index, chunk) in chunks.withIndex()) {
            if (!wantRunning) break

            val result = transcribeChunk(chunk, languageTag) { partial ->
                listener.onProgress(index, total, partial)
            }

            // 分块是临时文件，用完即删；但整块直接转写时 chunks 里就是原文件本身，
            // 绝对不能删用户录好的录音
            if (chunk.absolutePath != file.absolutePath) {
                try {
                    chunk.delete()
                } catch (_: Throwable) {
                }
            }

            listener.onProgress(index + 1, total, "")

            if (result.text.isNotBlank()) {
                consecutiveErrors = 0
                val startMs = index * CHUNK_MS
                val endMs = (startMs + CHUNK_MS).coerceAtMost(info.durationMs)
                listener.onSegment(
                    TranscriptSegment(
                        startMs = startMs,
                        endMs = endMs,
                        text = result.text,
                        isFinal = true,
                        source = TranscriptSegment.SOURCE_FILE
                    )
                )
            } else if (result.error != null) {
                consecutiveErrors++
                Log.w(TAG, "第 ${index + 1}/$total 块识别失败：${result.error}")
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    fail("连续 ${MAX_CONSECUTIVE_ERRORS} 块识别失败（${result.error}），已停止。" +
                        "已转出的文字都在时间轴上。")
                    return false
                }
                listener.onState(
                    State.TRANSCRIBING,
                    "第 ${index + 1}/$total 块没识别出来（${result.error}），继续…"
                )
            }
        }

        listener.onState(State.STOPPED, "完成")
        return true
    }

    /** 通知失败并标记状态；调用方负责 return false */
    private fun fail(message: String) {
        wantRunning = false
        Log.w(TAG, message)
        listener.onState(State.ERROR, message)
    }

    /**
     * 用系统识别器转写一个分块文件。
     *
     * 用 suspendCancellableCoroutine 把"监听器回调"包成挂起函数：
     * startListening 之后挂起，onResults/onError 到达时恢复。
     * 必须精确恢复一次，所以用 [finished] 标志位 + [finish] 统一收口。
     */
    private suspend fun transcribeChunk(
        chunk: File,
        languageTag: String,
        onPartial: (String) -> Unit
    ): ChunkResult = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { cont ->
            if (!cont.isActive) {
                cont.resume(ChunkResult("", "已取消"))
                return@suspendCancellableCoroutine
            }

            val recognizer = try {
                SpeechRecognizer.createSpeechRecognizer(appContext)
            } catch (t: Throwable) {
                Log.w(TAG, "创建识别器失败", t)
                cont.resume(ChunkResult("", "无法创建识别器：${t.javaClass.simpleName}"))
                return@suspendCancellableCoroutine
            }
            val pfd = try {
                ParcelFileDescriptor.open(chunk, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (t: Throwable) {
                Log.w(TAG, "打开分块文件失败", t)
                try {
                    recognizer.destroy()
                } catch (_: Throwable) {
                }
                cont.resume(ChunkResult("", "无法打开录音分块"))
                return@suspendCancellableCoroutine
            }

            var finished = false

            fun finish(text: String, error: String?) {
                if (finished) return
                finished = true
                try {
                    recognizer.cancel()
                } catch (_: Throwable) {
                }
                try {
                    recognizer.destroy()
                } catch (_: Throwable) {
                }
                try {
                    pfd.close()
                } catch (_: Throwable) {
                }
                cont.resume(ChunkResult(text, error))
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                // 关键：把录音文件句柄交给识别器，识别这段文件而不是麦克风
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: android.os.Bundle?) = Unit

                override fun onBeginningOfSpeech() = Unit

                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() = Unit

                override fun onPartialResults(partialResults: android.os.Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull { it.isNotBlank() }
                        ?: return
                    onPartial(TextCleaner.cleanSegment(text))
                }

                override fun onResults(results: android.os.Bundle?) {
                    val candidates = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        .orEmpty()
                    val best = candidates.firstOrNull { it.isNotBlank() }.orEmpty()
                    onPartial("")
                    finish(TextCleaner.cleanSegment(best), null)
                }

                override fun onError(error: Int) {
                    onPartial("")
                    // 这几种是"这一块没人说话/太短"，不算错误，静默跳过
                    if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) {
                        finish("", null)
                        return
                    }
                    val msg = when (error) {
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别引擎忙"
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络异常"

                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少麦克风权限"
                        SpeechRecognizer.ERROR_CLIENT -> "识别引擎出错"
                        SpeechRecognizer.ERROR_SERVER -> "识别服务错误"
                        else -> "识别失败（错误码 $error）"
                    }
                    finish("", msg)
                }

                override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit
            })

            // 协程被取消（用户离开界面）时也要把识别器收掉，避免泄漏
            cont.invokeOnCancellation {
                finish("", "已取消")
            }

            try {
                recognizer.startListening(intent)
            } catch (t: Throwable) {
                Log.e(TAG, "startListening 抛异常", t)
                finish("", "启动识别失败：${t.javaClass.simpleName}")
            }
        }
    }

    private data class ChunkResult(val text: String, val error: String?)

    // ---------------- WAV 解析与分块 ----------------

    private data class WavInfo(
        val sampleRate: Int,
        val channels: Int,
        val bits: Int,
        val dataOffset: Long,
        val dataSize: Long
    ) {
        val durationMs: Long
            get() {
                val bytesPerSample = (bits / 8) * channels
                if (sampleRate <= 0 || bytesPerSample <= 0) return 0L
                return dataSize / (sampleRate * bytesPerSample.toLong()) * 1000L
            }

        val byteRate: Long
            get() = sampleRate * (bits / 8).toLong() * channels
    }

    /** 解析 RIFF/WAVE 头：校验文件类型，取 fmt 和 data 两个 chunk 的信息 */
    private object WavParser {
        fun parse(file: File): WavInfo? = try {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 12) return null
                val head = ByteArray(12)
                raf.readFully(head)
                if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                    String(head, 8, 4, Charsets.US_ASCII) != "WAVE"
                ) {
                    return null
                }

                var sampleRate = 0
                var channels = 0
                var bits = 0
                var dataOffset = -1L
                var dataSize = 0L

                var pos = 12L
                val fileLen = raf.length()
                while (pos + 8 <= fileLen) {
                    raf.seek(pos)
                    val idb = ByteArray(4)
                    raf.readFully(idb)
                    val id = String(idb, Charsets.US_ASCII)
                    val sizeBytes = ByteArray(4)
                    raf.readFully(sizeBytes)
                    val size = ByteBuffer.wrap(sizeBytes).order(ByteOrder.LITTLE_ENDIAN)
                        .int.toLong() and 0xFFFFFFFFL

                    when (id) {
                        "fmt " -> {
                            val payload = ByteArray(size.toInt().coerceAtMost(64))
                            raf.readFully(payload)
                            val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
                            if (bb.remaining() >= 16) {
                                bb.short // format tag（1 = PCM）
                                channels = bb.short.toInt()
                                sampleRate = bb.int
                                bb.int // byte rate
                                bb.short // block align
                                bits = bb.short.toInt()
                            }
                        }

                        "data" -> {
                            dataOffset = pos + 8
                            dataSize = size
                            break
                        }
                    }
                    // RIFF chunk 按偶数偏移对齐
                    pos = pos + 8 + size + (size % 2)
                }

                if (dataOffset < 0 || dataSize <= 0 || sampleRate <= 0 ||
                    channels <= 0 || bits <= 0
                ) {
                    return null
                }
                WavInfo(sampleRate, channels, bits, dataOffset, dataSize)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "解析 WAV 失败", t)
            null
        }
    }

    /**
     * 把整个 WAV 切成若干 ≤60 秒的小块，返回块文件列表。
     * 小块统一写成 16k/mono/16bit 的标准 WAV（与识别接口期望一致）。
     * 文件本来就小于一块时，直接用原文件，不做拷贝。
     */
    private fun splitWav(source: File, info: WavInfo): List<File> {
        val totalBytes = info.dataSize
        val chunkBytes = info.byteRate * CHUNK_MS / 1000
        if (totalBytes <= chunkBytes) return listOf(source)

        val outDir = File(appContext.cacheDir, "transcribe_chunks").apply { mkdirs() }
        // 清掉上次残留的临时块
        outDir.listFiles()?.forEach { f ->
            try {
                f.delete()
            } catch (_: Throwable) {
            }
        }

        val result = mutableListOf<File>()
        RandomAccessFile(source, "r").use { raf ->
            var offset = info.dataOffset
            var index = 0
            while (offset < info.dataOffset + totalBytes) {
                val len = minOf(chunkBytes, info.dataOffset + totalBytes - offset).toInt()
                val target = File(outDir, String.format(Locale.US, "chunk_%04d.wav", index))

                RandomAccessFile(target, "rw").use { w ->
                    w.write(buildWavHeader(0L))
                    val buf = ByteArray(minOf(len, 1 shl 20))
                    var written = 0
                    raf.seek(offset)
                    while (written < len) {
                        val n = raf.read(buf, 0, minOf(buf.size, len - written))
                        if (n <= 0) break
                        w.write(buf, 0, n)
                        written += n
                    }
                    // 以实际写入的字节数回填头（尾部块可能不足 60 秒）
                    w.seek(0)
                    w.write(buildWavHeader(written.toLong()))
                    w.setLength((WAV_HEADER_SIZE + written).toLong())
                }

                result.add(target)
                offset += len
                index++
            }
        }
        return result
    }

    private fun buildWavHeader(pcmByteCount: Long): ByteArray {
        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val byteRate = SAMPLE_RATE * 2
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((36 + pcmByteCount).toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(SAMPLE_RATE)
        header.putInt(byteRate)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmByteCount.toInt())
        return header.array()
    }

    companion object {
        private const val TAG = "FileTranscriber"

        /** EXTRA_AUDIO_SOURCE 是 Android 13（API 33）才有的接口 */
        const val MIN_API = 33

        const val SAMPLE_RATE = 16_000

        /** 每个分块的时长（毫秒）。60 秒在"句子完整度"和"调用次数"之间比较平衡 */
        private const val CHUNK_MS = 60_000L

        /** 连续多少块失败就整体停止，避免一场坏录音干耗几十分钟 */
        private const val MAX_CONSECUTIVE_ERRORS = 3

        private const val WAV_HEADER_SIZE = 44

        /** 本机是否支持"录音文件直接转写" */
        fun isSupported(context: Context): Boolean =
            Build.VERSION.SDK_INT >= MIN_API &&
                SpeechRecognizer.isRecognitionAvailable(context)

        /** 从 WAV 头读时长（毫秒），供界面显示；解析不了返回 0 */
        fun wavDurationMs(file: File): Long = WavParser.parse(file)?.durationMs ?: 0L
    }
}
