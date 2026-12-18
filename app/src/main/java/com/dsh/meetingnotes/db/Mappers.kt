package com.dsh.meetingnotes.db

import com.dsh.meetingnotes.data.TranscriptSegment

/**
 * 数据库行 <-> 领域模型 的转换。
 *
 * 放在这里而不是让 UI 直接吃 Room 的行对象，是为了让界面层继续只认识
 * [TranscriptSegment] —— 换数据库、加缓存的时候 UI 不用改。
 */
object Mappers {

    /**
     * 领域模型 -> 数据库行。
     *
     * 注意 [TranscriptSegment] 里的时间是**相对偏移**，而数据库存的是**绝对时刻**，
     * 所以必须把会话起点加回去。这个转换错了时间戳就会全乱。
     */
    fun toEntity(
        sessionId: String,
        seq: Int,
        segment: TranscriptSegment,
        sessionStartedAtElapsed: Long
    ): SegmentEntity = SegmentEntity(
        id = "${sessionId}_$seq",
        sessionId = sessionId,
        seq = seq,
        startMs = sessionStartedAtElapsed + segment.startMs,
        endMs = sessionStartedAtElapsed + segment.endMs,
        text = segment.text,
        isFinal = segment.isFinal,
        source = segment.source
    )
}
