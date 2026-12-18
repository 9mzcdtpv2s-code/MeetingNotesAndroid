package com.dsh.meetingnotes.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface MeetingDao {

    // ---------------- 会话 ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: SessionEntity)

    @Query("SELECT * FROM sessions WHERE id = :sessionId")
    suspend fun getSession(sessionId: String): SessionEntity?

    @Query("SELECT * FROM sessions ORDER BY startedAtWall DESC")
    suspend fun getAllSessions(): List<SessionEntity>

    @Query("SELECT * FROM sessions ORDER BY startedAtWall DESC")
    fun observeAllSessions(): Flow<List<SessionEntity>>

    /** 找出没有正常结束的会议（进程被系统杀掉时会出现） */
    @Query("SELECT * FROM sessions WHERE endedAt IS NULL ORDER BY startedAtWall DESC LIMIT 1")
    suspend fun findUnfinishedSession(): SessionEntity?

    @Query("SELECT * FROM sessions WHERE startedAtWall = (SELECT MAX(startedAtWall) FROM sessions)")
    suspend fun findLatestSession(): SessionEntity?

    @Query("UPDATE sessions SET endedAt = :endedAt WHERE id = :sessionId")
    suspend fun markEnded(sessionId: String, endedAt: Long)

    @Query("UPDATE sessions SET minutesMarkdown = :markdown WHERE id = :sessionId")
    suspend fun saveMinutes(sessionId: String, markdown: String?)

    @Query("UPDATE sessions SET recordingFile = :fileName WHERE id = :sessionId")
    suspend fun saveRecordingName(sessionId: String, fileName: String?)

    @Query("UPDATE sessions SET title = :title WHERE id = :sessionId")
    suspend fun renameSession(sessionId: String, title: String)

    @Query("DELETE FROM sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: String)

    // ---------------- 片段 ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegment(segment: SegmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSegments(segments: List<SegmentEntity>)

    /**
     * 界面用的时间轴数据源。
     *
     * 返回的是原始实体（startMs 是绝对 elapsedRealtime），相对偏移由界面层用
     * 会话起点换算。为什么不在这里 JOIN sessions 直接在 SQL 里算：
     * JOIN 会让 Room 的 Flow 同时依赖两张表，写入片段时多一次无谓的失效判断，
     * 而界面本来就从服务状态里拿得到会话起点。
     */
    @Query("SELECT * FROM segments WHERE sessionId = :sessionId ORDER BY seq ASC")
    fun observeTimeline(sessionId: String): Flow<List<SegmentEntity>>

    @Query("SELECT * FROM segments WHERE sessionId = :sessionId ORDER BY seq ASC")
    suspend fun listTimeline(sessionId: String): List<SegmentEntity>

    @Query("SELECT COUNT(*) FROM segments WHERE sessionId = :sessionId")
    suspend fun countSegments(sessionId: String): Int

    @Query("SELECT MAX(seq) FROM segments WHERE sessionId = :sessionId")
    suspend fun maxSeq(sessionId: String): Int?

    @Query("SELECT MAX(endMs) FROM segments WHERE sessionId = :sessionId")
    suspend fun lastSegmentEndMs(sessionId: String): Long?

    /** 用户手动改一条转写文字 */
    @Query("UPDATE segments SET text = :text, isFinal = 1 WHERE id = :segmentId")
    suspend fun updateSegmentText(segmentId: String, text: String)

    @Query("DELETE FROM segments WHERE id = :segmentId")
    suspend fun deleteSegment(segmentId: String)

    @Query("SELECT * FROM segments WHERE id = :segmentId")
    suspend fun getSegment(segmentId: String): SegmentEntity?

    @Query("DELETE FROM segments WHERE sessionId = :sessionId")
    suspend fun clearSegments(sessionId: String)

    // ---------------- 组合操作 ----------------

    @Transaction
    suspend fun startSession(session: SessionEntity) {
        upsertSession(session)
    }

    @Transaction
    suspend fun finishSession(sessionId: String, endedAtWall: Long) {
        markEnded(sessionId, endedAtWall)
    }

    /** 清空一场会议的所有内容（片段 + 纪要），录音文件不动 */
    @Transaction
    suspend fun resetSession(sessionId: String) {
        clearSegments(sessionId)
        saveMinutes(sessionId, null)
    }
}
