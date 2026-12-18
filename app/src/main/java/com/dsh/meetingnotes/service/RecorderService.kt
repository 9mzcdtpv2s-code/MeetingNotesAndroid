package com.dsh.meetingnotes.service

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.dsh.meetingnotes.audio.AudioRecorder
import com.dsh.meetingnotes.R
import com.dsh.meetingnotes.data.AppPrefs
import com.dsh.meetingnotes.data.Exporter
import com.dsh.meetingnotes.data.TranscriptSegment
import com.dsh.meetingnotes.db.Mappers
import com.dsh.meetingnotes.db.MeetingDatabase
import com.dsh.meetingnotes.db.SegmentEntity
import com.dsh.meetingnotes.db.SessionEntity
import com.dsh.meetingnotes.speech.SherpaEngine
import com.dsh.meetingnotes.speech.SpeechEngine
import com.dsh.meetingnotes.util.FileStore
import com.dsh.meetingnotes.util.TextCleaner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 前台服务：会议转写的真正执行者。
 *
 * 为什么转写必须在服务里而不是 Activity 里：
 *  - Activity 一旦不可见，系统随时可以回收它。会议一开就是一小时，用户中途看消息、
 *    锁屏都很正常，Activity 挂掉转写就断了。
 *  - 前台服务（带常驻通知）能让进程在息屏、切后台时继续存活，这是唯一可靠的做法。
 *
 * 顺带把持久化也放在这里：每个定稿的片段立刻写进 Room，不经过 UI。
 * 这样即使进程真的被系统杀掉，文字也已经落库了。
 */
class RecorderService : Service(), SpeechEngine.Listener {

    /** 服务对外暴露的完整状态，UI 单向订阅 */
    data class State(
        val listening: Boolean = false,
        val recording: Boolean = false,
        val sessionId: String? = null,
        val partialText: String = "",
        val segmentCount: Int = 0,
        val startedAtElapsed: Long = 0L,
        val statusText: String = "",
        val error: String? = null,
        /**
         * 最后一条转写落库的墙钟时刻。
         *
         * 用来做"断流提示"：厂商的省电策略可能在息屏后冻结应用，
         * 这时界面上看不出任何异常（状态还是"正在聆听"），但已经不再出新文字了。
         * 靠这个字段能算出一眼可读的"最后一条 xx:xx，已经 N 秒没有新内容"。
         */
        val lastSegmentWall: Long = 0L
    )

    private val binder = LocalBinder()

    inner class LocalBinder : Binder() {
        val service: RecorderService get() = this@RecorderService
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val db by lazy { MeetingDatabase.get(this) }
    private val dao by lazy { db.meetingDao() }
    private val prefs by lazy { AppPrefs(this) }

    private var engine: SpeechEngine? = null
    private var sherpa: SherpaEngine? = null
    private var recorder: AudioRecorder? = null

    private var lastFinalText: String = ""
    private var nextSeq: Int = 0
    private var recordingFileName: String? = null

    private var boundClients: Int = 0
    private var foregroundActive: Boolean = false

    // ---------------- 生命周期 ----------------

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannel(this)
    }

    override fun onBind(intent: Intent?): IBinder {
        boundClients++
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        boundClients = (boundClients - 1).coerceAtLeast(0)
        // UI 走了，但只要还在转写/录音就必须留在前台
        refreshForeground()
        return true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            Notifications.ACTION_STOP -> {
                // 用户在通知栏点了"停止"
                stopListening()
                stopArchive()
                refreshForeground()
                // 只要页面还绑着（用户正在看 App），就别让服务自杀——
                // 否则华为上会把整个 App 任务一起带掉，表现为"停止后直接回桌面"。
                if (!isActive() && boundClients == 0) stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val wantArchive = intent.getBooleanExtra(EXTRA_ARCHIVE, false)
                if (!ensureForeground()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startListening()
                if (wantArchive) startArchive()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try { uiUpdateJob?.cancel() } catch (_: Throwable) {}
        try { engine?.release() } catch (t: Throwable) { Log.w(TAG, "release engine 出错", t) }
        engine = null
        try { sherpa?.release() } catch (t: Throwable) { Log.w(TAG, "release sherpa 出错", t) }
        sherpa = null
        try { recorder?.release() } catch (t: Throwable) { Log.w(TAG, "release recorder 出错", t) }
        recorder = null
        try { scope.cancel() } catch (_: Throwable) {}
        try { setForegroundInternal(false) } catch (t: Throwable) { Log.w(TAG, "收尾前台出错", t) }
        super.onDestroy()
    }

    // ---------------- 对外操作 ----------------

    fun startListening() {
        (application as? com.dsh.meetingnotes.App)?.clearSteps()
        (application as? com.dsh.meetingnotes.App)?.step("startListening: 开始")
        if (_state.value.listening) return
        if (!hasMicPermission()) {
            pushError("缺少麦克风权限，无法开始转写")
            return
        }

        scope.launch {
            val id = _state.value.sessionId ?: createSession()
            val startedElapsed = _state.value.startedAtElapsed

            val useSherpa = prefs.asrEngine == AppPrefs.ASR_ENGINE_SHERPA &&
                SherpaEngine.isBundled(this@RecorderService)

            if (useSherpa) {
                val s = SherpaEngine(this@RecorderService, object : SherpaEngine.Listener {
                    override fun onPartial(text: String) = safe("sherpa.onPartial") { handlePartial(text) }
                    override fun onSegment(segment: TranscriptSegment) = safe("sherpa.onSegment") { handleSegment(segment) }
                    override fun onState(state: SherpaEngine.State, detail: String) =
                        safe("sherpa.onState") { handleSherpaState(state, detail) }
                    override fun onLevel(level: Float) = safe("sherpa.onLevel") { handleLevel(level) }
                })
                s.configure(prefs.languageTag, prefs.preferOffline)
                sherpa = s
                if (!s.start()) {
                    pushError("启动离线识别失败")
                    return@launch
                }
                _state.value = _state.value.copy(
                    listening = true,
                    sessionId = id,
                    startedAtElapsed = startedElapsed,
                    statusText = "正在加载离线模型…",
                    error = null
                )
            } else {
                val eng = SpeechEngine(this@RecorderService, this@RecorderService)
                eng.configure(prefs.languageTag, prefs.preferOffline)
                engine = eng

                if (!eng.start()) {
                    pushError("启动识别失败")
                    return@launch
                }
                _state.value = _state.value.copy(
                    listening = true,
                    sessionId = id,
                    startedAtElapsed = startedElapsed,
                    statusText = "正在聆听…",
                    error = null
                )
            }
            refreshForeground()
            startElapsedTicker()
        }
    }

    fun stopListening() {
        fun step(m: String) = (application as? com.dsh.meetingnotes.App)?.step(m)
        step("stopListening: 进入, listening=${_state.value.listening}")
        if (!_state.value.listening) return
        stopElapsedTicker()
        step("stopListening: 状态置 false")
        _state.value = _state.value.copy(
            listening = false,
            partialText = "",
            statusText = "已停止"
        )
        try {
            step("stopListening: 调用 engine.stop()")
            engine?.stop()
            step("stopListening: engine.stop() 返回")
        } catch (t: Throwable) {
            Log.w(TAG, "停止系统识别引擎出错", t)
            step("stopListening: engine.stop() 抛错 ${t.javaClass.simpleName}")
        }
        engine = null
        try {
            sherpa?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "停止离线引擎出错", t)
        }
        sherpa = null
        step("stopListening: refreshForeground()")
        refreshForeground()
        step("stopListening: finishSessionIfIdle()")
        finishSessionIfIdle()
        step("stopListening: 完成")
    }

    fun startArchive(): Boolean {
        if (_state.value.recording) return true
        if (!hasMicPermission()) {
            pushError("缺少麦克风权限，无法录音")
            return false
        }

        val rec = AudioRecorder(onLevel = { level ->
            // 录音线程回调；这里只更新一个字段，开销可忽略
            if (level > lastLevel) lastLevel = level
        })

        if (!rec.canOpen()) {
            pushError("打不开麦克风，录音存档未启动")
            return false
        }

        val target = FileStore.newRecordingFile(this)
        if (!rec.start(target)) {
            pushError("录音启动失败（麦克风可能被占用）")
            return false
        }

        recorder = rec
        recordingFileName = target.name
        _state.value = _state.value.copy(recording = true)
        refreshForeground()

        // 记录文件名，导出时可以对照
        val id = _state.value.sessionId
        if (id != null) {
            scope.launch { dao.saveRecordingName(id, target.name) }
        }
        return true
    }

    fun stopArchive() {
        val rec = recorder ?: return
        recorder = null
        val durationMs = rec.stop()
        _state.value = _state.value.copy(recording = false)
        Log.d(TAG, "录音结束，时长 ${durationMs}ms，文件 ${recordingFileName ?: "?"}")
        refreshForeground()
        finishSessionIfIdle()
    }

    /** 当前是否有任何正在进行的工作 */
    fun isActive(): Boolean = _state.value.listening || _state.value.recording

    // ---------------- 会话与持久化 ----------------

    private suspend fun createSession(): String {
        val id = UUID.randomUUID().toString()
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()

        dao.startSession(
            SessionEntity(
                id = id,
                title = Exporter.defaultTitle(nowWall),
                startedAtWall = nowWall,
                startedAtElapsed = nowElapsed,
                endedAt = null
            )
        )

        // 新会话理论上序号从 0 开始；但如果这个 id 已经有片段（理论上不该发生），
        // 接在最大值后面，避免 REPLACE 把已有内容顶掉
        nextSeq = (dao.maxSeq(id) ?: -1) + 1
        lastFinalText = ""
        _state.value = _state.value.copy(
            sessionId = id,
            startedAtElapsed = nowElapsed,
            segmentCount = dao.countSegments(id),
            lastSegmentWall = lastSegmentWallOf(id)
        )
        return id
    }

    /** 停掉一切之后把会话标记为已结束 */
    private fun finishSessionIfIdle() {
        if (isActive()) return
        val id = _state.value.sessionId ?: return
        scope.launch {
            val endedAt = System.currentTimeMillis()
            dao.finishSession(id, endedAt)
            _state.value = _state.value.copy(statusText = "会议已结束")
        }
    }

    private fun persistSegment(segment: TranscriptSegment) {
        val id = _state.value.sessionId ?: return
        val startedElapsed = _state.value.startedAtElapsed
        val seq = nextSeq++

        scope.launch {
            dao.upsertSegment(
                Mappers.toEntity(
                    sessionId = id,
                    seq = seq,
                    segment = segment,
                    sessionStartedAtElapsed = startedElapsed
                )
            )
            _state.value = _state.value.copy(
                segmentCount = _state.value.segmentCount + 1,
                lastSegmentWall = System.currentTimeMillis()
            )
        }
    }

    /** 建立会话状态时，把已有的最后一条转写时刻读回来（恢复历史会议时用） */
    private suspend fun lastSegmentWallOf(sessionId: String): Long =
        dao.lastSegmentEndMs(sessionId) ?: 0L

    // ---------------- 引擎回调（系统引擎 / sherpa 引擎共用同一套处理） ----------------

    override fun onPartial(text: String) = safe("onPartial") { handlePartial(text) }

    override fun onSegment(segment: TranscriptSegment) = safe("onSegment") { handleSegment(segment) }

    override fun onState(state: SpeechEngine.State, detail: String) =
        safe("onState") { handleSystemState(state, detail) }

    override fun onLevel(level: Float) = safe("onLevel") { handleLevel(level) }

    /** 识别回调跑在系统 binder 线程上，任何异常都会直接崩掉整个进程。这里统一兜住。 */
    private inline fun safe(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.w(TAG, "识别回调 $name 出错", t)
        }
    }

    private fun handlePartial(text: String) {
        _state.value = _state.value.copy(partialText = text)
    }

    private fun handleSegment(segment: TranscriptSegment) {
        (application as? com.dsh.meetingnotes.App)?.step("onSegment: ${segment.text.take(20)}")
        // 接缝去重：重启识别时麦克风缓冲会把上一句尾巴再听一遍
        val trimmed = if (lastFinalText.isBlank()) {
            segment.text
        } else if (TextCleaner.isFullDuplicate(lastFinalText, segment.text)) {
            ""
        } else {
            TextCleaner.trimOverlap(lastFinalText, segment.text)
        }

        if (trimmed.isBlank() || TextCleaner.isNoise(trimmed)) {
            _state.value = _state.value.copy(partialText = "")
            return
        }

        lastFinalText = trimmed
        persistSegment(segment.copy(text = trimmed))
        _state.value = _state.value.copy(partialText = "")
    }

    private fun handleSystemState(state: SpeechEngine.State, detail: String) {
        (application as? com.dsh.meetingnotes.App)?.step("onState: $state $detail")
        val text = when (state) {
            SpeechEngine.State.LISTENING -> detail.ifBlank { "正在聆听…" }
            SpeechEngine.State.RESTARTING -> detail.ifBlank { "识别引擎重启中…" }
            SpeechEngine.State.STOPPED -> "已暂停"
            SpeechEngine.State.ERROR -> detail
            SpeechEngine.State.IDLE -> ""
        }
        _state.value = _state.value.copy(statusText = text)
        if (state == SpeechEngine.State.ERROR) handleEngineError(detail)
    }

    private fun handleSherpaState(state: SherpaEngine.State, detail: String) {
        val text = when (state) {
            SherpaEngine.State.LOADING -> detail.ifBlank { "正在加载离线模型…" }
            SherpaEngine.State.LISTENING -> detail.ifBlank { "正在聆听（离线引擎）…" }
            SherpaEngine.State.STOPPED -> "已暂停"
            SherpaEngine.State.ERROR -> detail
            SherpaEngine.State.IDLE -> ""
        }
        _state.value = _state.value.copy(statusText = text)
        if (state == SherpaEngine.State.ERROR) handleEngineError(detail)
    }

    private fun handleEngineError(detail: String) {
        _state.value = _state.value.copy(
            listening = false,
            error = detail
        )
        stopElapsedTicker()
        refreshForeground()
        finishSessionIfIdle()
    }

    private fun handleLevel(level: Float) {
        if (level > lastLevel) lastLevel = level
    }

    // ---------------- 前台通知 ----------------

    /**
     * 确保服务处于前台。
     *
     * Android 14 要求声明 foregroundServiceType；Android 12+ 还禁止从后台启动前台服务，
     * 所以这里的异常必须吃掉并给出可读提示，而不是崩掉。
     */
    private fun ensureForeground(): Boolean {
        if (!hasMicPermission()) {
            pushError("缺少麦克风权限")
            return false
        }
        return setForegroundInternal(true)
    }

    private fun setForegroundInternal(active: Boolean): Boolean {
        if (active) {
            val notification = Notifications.build(
                context = this,
                title = getString(R.string.notification_title),
                text = getString(R.string.notification_text),
                elapsed = currentElapsedLabel()
            )
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        Notifications.NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    )
                } else {
                    startForeground(Notifications.NOTIFICATION_ID, notification)
                }
                foregroundActive = true
                true
            } catch (t: Throwable) {
                // Android 12+ 从后台启动会被拒，这里不能崩
                Log.e(TAG, "startForeground 失败", t)
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    t.javaClass.name.contains("ForegroundServiceStartNotAllowed")
                ) {
                    "系统不允许在后台启动前台服务，请先在 App 界面里点「开始转写」"
                } else {
                    "无法启动前台服务：${t.javaClass.simpleName}"
                }
                pushError(hint)
                false
            }
        } else {
            if (foregroundActive) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                foregroundActive = false
            }
            // startForegroundService 起的服务必须有对应收尾，否则会 ANR/崩溃
            stopSelf()
            return true
        }
    }

    /**
     * 重新计算"该不该留在前台"。
     * 只要还有转写或录音在做，或者界面还绑着，就保持前台。
     */
    private fun refreshForeground() {
        val shouldBeForeground = isActive() || boundClients > 0
        if (shouldBeForeground && !foregroundActive) {
            setForegroundInternal(true)
        } else if (shouldBeForeground && foregroundActive) {
            // 更新通知上的计时
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(
                Notifications.NOTIFICATION_ID,
                Notifications.build(
                    this,
                    getString(R.string.notification_title),
                    getString(R.string.notification_text),
                    currentElapsedLabel()
                )
            )
        } else if (!shouldBeForeground && foregroundActive) {
            setForegroundInternal(false)
        }
    }

    private fun currentElapsedLabel(): String {
        val base = _state.value.startedAtElapsed
        if (base <= 0L) return "00:00"
        return TranscriptSegment.stamp(SystemClock.elapsedRealtime() - base)
    }

    // ---------------- 计时 ----------------

    @Volatile
    private var lastLevel: Float = 0f

    private var uiUpdateJob: Job? = null

    private fun startElapsedTicker() {
        uiUpdateJob?.cancel()
        uiUpdateJob = scope.launch {
            while (_state.value.listening) {
                kotlinx.coroutines.delay(1000L)
                lastLevel = 0f
                refreshForeground()
            }
        }
    }

    private fun stopElapsedTicker() {
        uiUpdateJob?.cancel()
        uiUpdateJob = null
    }

    // ---------------- 杂项 ----------------

    /** UI 层拿电平用；录音线程写、主线程读，用 @Volatile 保证可见性 */
    fun currentLevel(): Float = lastLevel

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun pushError(message: String) {
        Log.w(TAG, message)
        _state.value = _state.value.copy(error = message, statusText = message)
    }

    companion object {
        private const val TAG = "RecorderService"

        const val ACTION_START = "com.dsh.meetingnotes.action.START"
        const val EXTRA_ARCHIVE = "com.dsh.meetingnotes.extra.ARCHIVE"

        /** 在界面里调用，启动并开始转写 */
        fun startIntent(context: Context, withArchive: Boolean): Intent =
            Intent(context, RecorderService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_ARCHIVE, withArchive)
            }

        fun stopIntent(context: Context): Intent =
            Intent(context, RecorderService::class.java).apply {
                action = Notifications.ACTION_STOP
            }
    }
}
