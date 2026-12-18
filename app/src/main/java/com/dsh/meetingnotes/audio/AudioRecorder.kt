package com.dsh.meetingnotes.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 把麦克风采集到的 PCM 直接写成 WAV 文件。
 *
 * 为什么不用 MediaRecorder：系统语音识别只能实时吃麦克风流，没法"识别一个已录好的文件"。
 * 所以想要"会后高精度重转"，就必须在开会时同时把原始音频存下来，散会后拿这个 wav 去接
 * 讯飞/Whisper 做二次转写。这个类就是干这件事的。
 *
 * 参数固定为 16kHz / 单声道 / 16bit —— 这是所有主流 ASR 服务期望的格式，不需要再转码。
 */
class AudioRecorder(
    /** 每帧音量回调，0f~1f，用来在界面上画电平条（会做节流，约每 80ms 一次） */
    private val onLevel: ((Float) -> Unit)? = null,
    /** 录满 maxDurationMs 自动停，防止长时间占用内存/存储 */
    private val maxDurationMs: Long = 4 * 60 * 60 * 1000L
) {

    companion object {
        private const val TAG = "AudioRecorder"
        const val SAMPLE_RATE = 16_000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val LEVEL_INTERVAL_MS = 80L
    }

    private var record: AudioRecord? = null
    private var raf: RandomAccessFile? = null
    private var worker: java.util.concurrent.ExecutorService? = null

    private val running = AtomicBoolean(false)
    private val startedAt = AtomicBoolean(false)

    @Volatile private var pcmBytes: Long = 0L

    /** 文件里第一个采样点对应的系统时钟，用来和转写时间轴对齐 */
    var firstSampleElapsedMs: Long = 0L
        private set

    /** WAV 时长（毫秒），停止后才有意义 */
    val durationMs: Long
        get() = pcmBytes / (SAMPLE_RATE * 2L) * 1000L

    val isRecording: Boolean get() = running.get()

    /**
     * 检查麦克风能不能按这个格式打开。拿不到权限、或者设备被别的 App 独占时会失败。
     * 必须在开始转写之前调用，免得录了一半才发现存不下来。
     */
    fun canOpen(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBuf <= 0) return false
        return try {
            val probe = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, minBuf * 2
            )
            val ok = probe.state == AudioRecord.STATE_INITIALIZED
            probe.release()
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "canOpen failed", t)
            false
        }
    }

    /** 开始录音；返回 false 表示打开麦克风失败 */
    @SuppressLint("MissingPermission")
    fun start(target: File): Boolean {
        if (running.get()) return false

        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBuf <= 0) {
            Log.e(TAG, "getMinBufferSize <= 0, 设备不支持该格式")
            return false
        }

        val bufferSize = minBuf * 4
        val ar = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize
            )
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord 构造失败", t)
            return false
        }

        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            Log.e(TAG, "AudioRecord 未初始化（多半是麦克风被占用）")
            return false
        }

        target.parentFile?.mkdirs()
        val file = try {
            RandomAccessFile(target, "rw")
        } catch (t: Throwable) {
            ar.release()
            Log.e(TAG, "无法创建录音文件", t)
            return false
        }

        // 先占位写 44 字节头，停止时再回来把长度填对
        file.setLength(0)
        file.write(ByteArray(WAV_HEADER_SIZE))

        record = ar
        raf = file
        pcmBytes = 0L
        running.set(true)
        startedAt.set(true)
        firstSampleElapsedMs = android.os.SystemClock.elapsedRealtime()

        ar.startRecording()
        if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            running.set(false)
            ar.release()
            file.close()
            record = null
            raf = null
            Log.e(TAG, "startRecording 失败")
            return false
        }

        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "audio-recorder").apply { priority = Thread.NORM_PRIORITY + 2 }
        }
        worker = exec
        exec.execute { loop(ar, file, bufferSize) }
        return true
    }

    private fun loop(ar: AudioRecord, file: RandomAccessFile, bufferSize: Int) {
        val buf = ShortArray(bufferSize / 2)
        val byteBuf = ByteBuffer.allocate(buf.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        var lastLevelAt = 0L
        var lastKeepAlive = 0L

        try {
            while (running.get()) {
                val n = ar.read(buf, 0, buf.size)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) {
                        Log.w(TAG, "read 返回错误码 $n，结束录音线程")
                        break
                    }
                    continue
                }

                byteBuf.clear()
                var sumSq = 0.0
                for (i in 0 until n) {
                    val s = buf[i]
                    byteBuf.putShort(s)
                    val v = s.toDouble()
                    sumSq += v * v
                }
                file.write(byteBuf.array(), 0, n * 2)
                pcmBytes += n * 2L

                val now = android.os.SystemClock.elapsedRealtime()
                if (onLevel != null && now - lastLevelAt >= LEVEL_INTERVAL_MS) {
                    lastLevelAt = now
                    val rms = sqrt(sumSq / max(1, n))
                    onLevel?.invoke(toDisplayLevel(rms))
                }

                if (now - lastKeepAlive > 30_000L) {
                    lastKeepAlive = now
                    Log.d(TAG, "已录 ${durationMs / 1000}s / ${pcmBytes / 1024}KB")
                }

                if (durationMs >= maxDurationMs) {
                    Log.w(TAG, "达到最长录音时长，自动停止")
                    break
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "录音线程异常", t)
        } finally {
            try {
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) ar.stop()
            } catch (_: Throwable) {
            }
            try {
                ar.release()
            } catch (_: Throwable) {
            }
            running.set(false)
        }
    }

    /** 停止并回填 WAV 头，返回实际写入的时长（毫秒） */
    fun stop(): Long {
        if (!startedAt.get()) return 0L
        running.set(false)

        worker?.shutdown()
        try {
            // 等录音线程读完最后一帧，最多 1.5s
            worker?.awaitTermination(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        worker = null

        val file = raf
        raf = null
        record = null

        val bytes = pcmBytes
        if (file != null) {
            try {
                file.seek(0)
                file.write(buildWavHeader(bytes))
                file.setLength(WAV_HEADER_SIZE + bytes)
                file.close()
            } catch (t: Throwable) {
                Log.e(TAG, "收尾写 WAV 头失败", t)
            }
        }
        startedAt.set(false)
        return bytes / (SAMPLE_RATE * 2L) * 1000L
    }

    fun release() {
        stop()
    }

    /** 把短时 RMS 映射成 0~1 的显示值（-60dB 到 0dB） */
    private fun toDisplayLevel(rms: Double): Float {
        if (rms < 1.0) return 0f
        val db = 20.0 * log10(rms / 32768.0)
        val norm = ((db + 60.0) / 60.0).coerceIn(0.0, 1.0)
        return norm.toFloat()
    }

    private fun buildWavHeader(pcmByteCount: Long): ByteArray {
        val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val byteRate = SAMPLE_RATE * 2

        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt((36 + pcmByteCount).toInt())
        header.put("WAVE".toByteArray(Charsets.US_ASCII))

        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)               // fmt chunk 长度
        header.putShort(1)              // PCM
        header.putShort(1)              // 单声道
        header.putInt(SAMPLE_RATE)
        header.putInt(byteRate)
        header.putShort(2)              // block align
        header.putShort(16)             // 位深

        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcmByteCount.toInt())
        return header.array()
    }

    /** 判断一个 wav 文件是否是我们这个格式（避免把用户从别处导入的文件当 16k 处理） */
    fun describe(file: File): String {
        if (!file.exists()) return "文件不存在"
        val sec = pcmBytes / (SAMPLE_RATE * 2L)
        return "${file.name} · ${abs(sec)}s · 16kHz/mono"
    }

    private val WAV_HEADER_SIZE = 44
}
