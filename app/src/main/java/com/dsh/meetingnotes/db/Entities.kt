package com.dsh.meetingnotes.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey

/**
 * 一场会议。
 *
 * [endedAt] 为 null 表示"还在进行中"。App 启动时靠这个字段找出上次没正常结束的会议，
 * 提示用户恢复 —— 这是前台服务之外的第二道保险：即使进程被系统杀掉，文字也还在库里。
 */
@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey
    val id: String,

    val title: String,

    /** 开始时刻（墙钟，Unix 毫秒），用于显示和导出 */
    @ColumnInfo(name = "startedAtWall")
    val startedAtWall: Long,

    /** 开始时刻（elapsedRealtime），转写片段的时间轴以此为基准 */
    @ColumnInfo(name = "startedAtElapsed")
    val startedAtElapsed: Long,

    /** 结束时刻（墙钟）；null = 进行中 */
    @ColumnInfo(name = "endedAt")
    val endedAt: Long? = null,

    /** DeepSeek 生成的纪要 Markdown，可能为空 */
    @ColumnInfo(name = "minutesMarkdown")
    val minutesMarkdown: String? = null,

    /** 录音存档文件名，可空 */
    @ColumnInfo(name = "recordingFile")
    val recordingFile: String? = null
)

/**
 * 时间轴上的一个转写片段。
 *
 * 主键是 "会话ID_序号" 这种确定性字符串，配合 [OnConflictStrategy.REPLACE] 使用：
 * 同一个片段重复写入只会覆盖，不会产生重复行。用自增主键做不到这一点
 * （插入前拿不到 rowid，没法 upsert）。
 */
@Entity(
    tableName = "segments",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["sessionId", "seq"], unique = true)
    ]
)
data class SegmentEntity(
    @PrimaryKey
    val id: String,

    @ColumnInfo(name = "sessionId")
    val sessionId: String,

    /** 段内序号，决定时间轴顺序 */
    val seq: Int,

    /** 相对会议开始的毫秒偏移 */
    @ColumnInfo(name = "startMs")
    val startMs: Long,

    @ColumnInfo(name = "endMs")
    val endMs: Long,

    val text: String,

    /** 引擎已定稿为 1，预览中为 0。只有定稿的才会落库 */
    @ColumnInfo(name = "isFinal")
    val isFinal: Boolean,

    /** system = 手机系统识别；deepseek = 经整理 */
    val source: String
)

/**
 * 会话 + 该会话的全部片段。UI 层需要的数据，用 @Relation 一次查出来。
 */
data class SessionWithSegments(
    @androidx.room.Embedded
    val session: SessionEntity,
    @androidx.room.Relation(parentColumn = "id", entityColumn = "sessionId")
    val segments: List<SegmentEntity>
)
