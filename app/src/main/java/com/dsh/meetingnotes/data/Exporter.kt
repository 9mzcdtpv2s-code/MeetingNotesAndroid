package com.dsh.meetingnotes.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 导出器。纯函数，不做 IO，方便单测和复用。
 */
object Exporter {

    private val fileNameFormat = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US)
    private val humanFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    /** 给文件起名：会议记录_20250611_1430.txt */
    fun fileName(session: MeetingSession, ext: String): String =
        "会议记录_${fileNameFormat.format(Date(session.startedAt))}.$ext"

    /** 人可读的时间 */
    fun humanTime(epochMs: Long): String = humanFormat.format(Date(epochMs))

    /** 带时间戳的纯文本，适合贴到任何笔记工具里 */
    fun toPlainText(session: MeetingSession): String {
        val sb = StringBuilder()
        sb.append(session.title).append('\n')
        sb.append("时间：").append(humanTime(session.startedAt))
        sb.append("    时长：").append(TranscriptSegment.stamp(session.durationMs)).append('\n')
        sb.append("来源：手机端自动语音转写（实时识别或录音文件转写，可能有误，可编辑校对）\n")
        sb.append("=".repeat(32)).append("\n\n")

        if (session.segments.isEmpty()) {
            sb.append("（无内容）\n")
        } else {
            for (seg in session.segments) {
                sb.append('[').append(TranscriptSegment.stamp(seg.startMs)).append("] ")
                sb.append(seg.text).append('\n')
            }
        }
        return sb.toString()
    }

    /**
     * Markdown。如果已经用 DeepSeek 生成过纪要，[minutesMarkdown] 直接拼在转写前面，
     * 形成"纪要在上、原始转写在附录"的结构。
     */
    fun toMarkdown(session: MeetingSession, minutesMarkdown: String? = null): String {
        val sb = StringBuilder()
        sb.append("# ").append(session.title).append("\n\n")
        sb.append("- **时间**：").append(humanTime(session.startedAt)).append('\n')
        sb.append("- **时长**：").append(TranscriptSegment.stamp(session.durationMs)).append('\n')
        sb.append("- **来源**：手机系统语音识别自动转写（未经人工校对）\n\n")

        if (!minutesMarkdown.isNullOrBlank()) {
            sb.append("---\n\n")
            sb.append(minutesMarkdown.trim()).append("\n\n")
        }

        sb.append("---\n\n## 附录：原始转写\n\n")
        if (session.segments.isEmpty()) {
            sb.append("（无内容）\n")
        } else {
            for (seg in session.segments) {
                sb.append("**").append(TranscriptSegment.stamp(seg.startMs)).append("**  ")
                sb.append(seg.text).append("\n\n")
            }
        }
        return sb.toString()
    }

    /**
     * SRT 字幕。配着录音文件回放用。
     * 注意两条字幕不能时间重叠，这里用下一段的起点裁剪当前段的终点。
     */
    fun toSrt(session: MeetingSession): String {
        val sb = StringBuilder()
        val segs = session.segments.filter { it.text.isNotBlank() }
        segs.forEachIndexed { index, seg ->
            val nextStart = segs.getOrNull(index + 1)?.startMs
            var end = if (seg.endMs > seg.startMs) seg.endMs else seg.startMs + 2000
            if (nextStart != null && nextStart in (seg.startMs + 1) until end) {
                end = nextStart
            }
            sb.append(index + 1).append('\n')
            sb.append(TranscriptSegment.srtStamp(seg.startMs))
                .append(" --> ")
                .append(TranscriptSegment.srtStamp(end))
                .append('\n')
            sb.append(seg.text.trim()).append("\n\n")
        }
        return sb.toString()
    }

    /** 生成默认的会议标题 */
    fun defaultTitle(epochMs: Long): String =
        "会议记录 " + humanFormat.format(Date(epochMs))
}
