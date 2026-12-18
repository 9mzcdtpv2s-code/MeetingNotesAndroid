package com.dsh.meetingnotes.data

import java.util.Locale

/**
 * 时间轴上的一个转写片段。
 *
 * 系统语音识别引擎每"说一段、停一下"就会产出一条 final 结果，整场会议会产出几十条，
 * 靠 [startMs]/[endMs] 把它们串成一条连续时间轴。
 */
data class TranscriptSegment(
    /** 相对本次转写开始的毫秒偏移 */
    val startMs: Long,
    /** 结束毫秒偏移；partial 片段会不断被刷新 */
    val endMs: Long,
    val text: String,
    /** 引擎已定稿（true）还是临时预览（false） */
    val isFinal: Boolean,
    /** system = 手机系统识别引擎；deepseek = 经 DeepSeek 整理后的结果 */
    val source: String = SOURCE_SYSTEM
) {
    companion object {
        const val SOURCE_SYSTEM = "system"
        const val SOURCE_CLEANED = "deepseek"
        /** 录音文件会后转写（FileTranscriber 产出） */
        const val SOURCE_FILE = "file"

        /** 把毫秒格式化成 mm:ss（超过一小时变 h:mm:ss） */
        fun stamp(ms: Long): String {
            val total = (ms / 1000).coerceAtLeast(0)
            val h = total / 3600
            val m = (total % 3600) / 60
            val s = total % 60
            return if (h > 0) {
                String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%02d:%02d", m, s)
            }
        }

        /** SRT 字幕要求 hh:mm:ss,mmm */
        fun srtStamp(ms: Long): String {
            val t = ms.coerceAtLeast(0)
            val h = t / 3_600_000
            val m = (t % 3_600_000) / 60_000
            val s = (t % 60_000) / 1000
            val mil = t % 1000
            return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, mil)
        }
    }
}

/** 导出格式 */
enum class ExportFormat {
    /** 带时间戳的纯文本，适合贴进任何笔记软件 */
    PLAIN_TEXT,

    /** Markdown，已经是纪要结构就用这个 */
    MARKDOWN,

    /** SRT 字幕，可以配着录音回放 */
    SRT
}

/** 一次会议会话的元信息 */
data class MeetingSession(
    val title: String,
    val startedAt: Long,
    val endedAt: Long,
    val segments: List<TranscriptSegment>
) {
    val durationMs: Long get() = (endedAt - startedAt).coerceAtLeast(0)
}
