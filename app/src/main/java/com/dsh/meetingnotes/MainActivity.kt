package com.dsh.meetingnotes

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.dsh.meetingnotes.data.AppPrefs
import com.dsh.meetingnotes.data.Exporter
import com.dsh.meetingnotes.data.ExportFormat
import com.dsh.meetingnotes.data.MeetingSession
import com.dsh.meetingnotes.data.TranscriptSegment
import com.dsh.meetingnotes.databinding.ActivityMainBinding
import com.dsh.meetingnotes.db.Mappers
import com.dsh.meetingnotes.db.MeetingDatabase
import com.dsh.meetingnotes.db.SegmentEntity
import com.dsh.meetingnotes.db.SessionEntity
import com.dsh.meetingnotes.net.DeepSeekClient
import com.dsh.meetingnotes.service.RecorderService
import com.dsh.meetingnotes.speech.FileTranscriber
import com.dsh.meetingnotes.speech.SherpaEngine
import com.dsh.meetingnotes.speech.SpeechEngine
import com.dsh.meetingnotes.ui.SegmentAdapter
import com.dsh.meetingnotes.ui.TimelineRow
import com.dsh.meetingnotes.util.BatteryOptimization
import com.dsh.meetingnotes.util.FileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 主界面。**这里不做任何转写或持久化工作**，那些都在 [RecorderService] 里。
 *
 * 职责只有三件事：
 *  1. 绑定服务，把服务状态渲染成时间轴
 *  2. 从 Room 读取时间轴（所以能显示上一次的会议，也不怕进程被杀）
 *  3. 导出 / 生成纪要
 *
 * 这样拆分的好处：用户息屏或切后台时，Activity 被回收也不影响转写；
 * 重新回到界面时只要重新绑定、重新从数据库读一次，画面就恢复原样。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var deepSeek: DeepSeekClient

    private val dao by lazy { MeetingDatabase.get(this).meetingDao() }

    // ---------------- 服务绑定 ----------------

    private var recorderService: RecorderService? = null
    private var bound = false
    private var stateJob: Job? = null
    private var elapsedJob: Job? = null
    private var lastLevel: Float = 0f
    private var lastForeground = false

    /** 正在做"录音文件 → 文字"的会后转写（与实时转写互斥） */
    private var fileTranscribing = false

    /** 本次文件转写已落库的段数（兼作 seq 游标） */
    private var fileSeq = 0

    private var fileTranscriber: FileTranscriber? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? RecorderService.LocalBinder ?: return
            val service = local.service
            recorderService = service
            bound = true
            observeService(service)
            lastForeground = false
            // 服务正在录一场进行中的会议时，界面要立刻跟过去，
            // 否则会停留在数据库里上一次的会议上
            val active = service.state.value
            if (active.sessionId != null && service.isActive()) {
                adoptSessionIfChanged(active.sessionId, active.startedAtElapsed)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            recorderService = null
            stateJob?.cancel()
            stateJob = null
            lastForeground = false
            updateButtons()
        }
    }

    // ---------------- 时间轴状态 ----------------

    /**
     * 时间轴用 RecyclerView + DiffUtil 渲染，订阅 Room 的 Flow。
     *
     * 之前是"往 LinearLayout 里 addView、按 seq 水位线只追加"。加了编辑/删除之后
     * 那个方案就失效了：删掉中间一条，水位线之后的序号全部对不上。
     * 交给 DiffUtil 算最小更新集，改一条只重绘一条。
     */
    private lateinit var adapter: SegmentAdapter
    private var timelineJob: Job? = null

    /** 当前会话的起点（绝对 elapsedRealtime），把数据库里的绝对时刻换算成时间轴偏移 */
    private var sessionBaseElapsed: Long = 0L

    private var currentSessionId: String? = null
    private var currentTitle: String = ""
    private var segments: List<TranscriptSegment> = emptyList()
    private var minutesMarkdown: String? = null

    private var lastPartialText: String = ""

    // ---------------- 权限请求 ----------------

    private val audioPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                toast("权限已授予，再点一次「开始转写」")
            } else {
                toast(getString(R.string.toast_need_permission))
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                toast("没有通知权限，息屏后转写仍在继续，但看不到常驻提示")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 上次若发生过崩溃，把日志弹出来，不再是黑盒
        (application as? App)?.let { app ->
            val crash = app.readCrash()
            val steps = app.readSteps()
            if (crash != null || steps != null) {
                val sb = StringBuilder()
                if (crash != null) {
                    sb.append("【错误堆栈】\n").append(crash.take(1200)).append("\n\n")
                }
                if (steps != null) {
                    sb.append("【停止时最后几步】\n").append(steps.take(1500))
                }
                binding.root.postDelayed({
                    AlertDialog.Builder(this)
                        .setTitle("上次 App 出问题了")
                        .setMessage("截图发给开发者：\n\n$sb")
                        .setPositiveButton("知道了", null)
                        .show()
                }, 500)
            }
        }

        prefs = AppPrefs(this)
        deepSeek = DeepSeekClient(prefs)

        setSupportActionBar(binding.toolbar)

        binding.listTimeline.layoutManager = LinearLayoutManager(this)
        adapter = SegmentAdapter { row -> onSegmentTapped(row) }
        binding.listTimeline.adapter = adapter

        binding.btnListen.setOnClickListener { toggleListening() }
        binding.btnArchive.setOnClickListener { toggleArchive() }
        binding.btnMinutes.setOnClickListener { requestMinutes() }

        binding.tvHint.text = getString(R.string.hint_transcript)

        if (!SpeechEngine.isAvailable(this)) {
            binding.btnListen.isEnabled = false
            binding.tvStatus.text = getString(R.string.toast_no_recognizer)
        }

        requestNotificationPermissionIfNeeded()
        refreshBatteryCard()

        binding.cardBattery.setOnClickListener { showBatteryDialog() }

        // 先试着绑上正在运行的服务；绑不上再从数据库恢复上次的会议
        bindToService()

        lifecycleScope.launch {
            val unfinished = withContext(Dispatchers.IO) { dao.findUnfinishedSession() }
            if (unfinished != null) {
                offerRestore(unfinished)
            } else {
                val latest = withContext(Dispatchers.IO) { dao.findLatestSession() }
                if (latest != null) loadSession(latest)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // 从后台回到界面，确保和服务重新连上
        if (!bound) bindToService()
    }

    override fun onResume() {
        super.onResume()
        binding.toolbar.subtitle = buildSubtitle()
        // 用户可能刚从系统设置页回来，重新判断一次
        refreshBatteryCard()
    }

    override fun onDestroy() {
        stateJob?.cancel()
        stateJob = null
        timelineJob?.cancel()
        timelineJob = null
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
        recorderService = null
        super.onDestroy()
    }

    // ---------------- 服务连接 ----------------

    private fun bindToService() {
        val intent = Intent(this, RecorderService::class.java)
        bound = try {
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 服务正在跑（有活动会话）时，界面应该跟着服务走，
     * 不能被数据库里"上一次的会议"劫持。
     */
    private fun isServiceRunningWithSession(): Boolean {
        val s = recorderService ?: return false
        return s.isActive() && s.state.value.sessionId != null
    }

    private fun observeService(service: RecorderService) {
        stateJob?.cancel()
        stateJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                service.state.collectLatest { state ->
                    (application as? App)?.step(
                        "UI刷新: listening=${state.listening} status=${state.statusText} err=${state.error}"
                    )
                    // 服务换了会话（用户点了开始，服务建了新会话）就切数据源。
                    // 必须在 updateButtons 之前，否则按钮状态用的是旧数据。
                    adoptSessionIfChanged(state.sessionId, state.startedAtElapsed)
                    updateStatusRow(state)
                    updateButtons()
                    handleError(state.error)
                    renderPartial(state.partialText)
                    // 秒表每秒独立走一次，不靠状态变化才刷新——
                    // 否则安静没声音时，计时数字会卡住不动（用户反馈"计时不连续"）。
                    if (state.listening) {
                        if (elapsedJob?.isActive != true) {
                            elapsedJob = lifecycleScope.launch {
                                repeatOnLifecycle(Lifecycle.State.STARTED) {
                                    while (true) {
                                        val base = service.state.value.startedAtElapsed
                                        binding.tvElapsed.text = if (base > 0L) {
                                            TranscriptSegment.stamp(
                                                android.os.SystemClock.elapsedRealtime() - base
                                            )
                                        } else "00:00:00"
                                        kotlinx.coroutines.delay(1000L)
                                    }
                                }
                            }
                        }
                    } else {
                        elapsedJob?.cancel()
                        elapsedJob = null
                    }
                }
            }
        }
    }

    /**
     * 服务的会话号变了，说明开始了一场新会议 —— 换掉时间轴的数据源。
     *
     * 数据源是 Room 的 Flow，换 sessionId 就等于换了一条查询，
     * 所以这里不需要手动清空界面，重新 collect 即可。
     */
    private fun adoptSessionIfChanged(sessionId: String?, startedAtElapsed: Long) {
        if (sessionId == null || sessionId == currentSessionId) return
        currentSessionId = sessionId
        sessionBaseElapsed = startedAtElapsed
        currentTitle = Exporter.defaultTitle(System.currentTimeMillis())
        minutesMarkdown = null
        segments = emptyList()
        observeTimeline(sessionId)
    }

    /**
     * 订阅某个会话的时间轴。
     *
     * Room 的 Flow 在表有写入时会重新发射完整列表，交给 DiffUtil 算差异。
     * 这就是"编辑/删除任意一条"能自动反映到界面上的原因 —— 不需要手动通知。
     */
    private fun observeTimeline(sessionId: String) {
        timelineJob?.cancel()
        timelineJob = lifecycleScope.launch {
            dao.observeTimeline(sessionId).collect { rows ->
                applyTimeline(rows)
            }
        }
    }

    private fun applyTimeline(rows: List<SegmentEntity>) {
        val base = sessionBaseElapsed
        val items = rows.map {
            TimelineRow(
                id = it.id,
                seq = it.seq,
                startMs = (it.startMs - base).coerceAtLeast(0L),
                text = it.text,
                source = it.source
            )
        }
        // 导出和生成纪要都基于这份数据，保持一致
        segments = items.map {
            TranscriptSegment(
                startMs = it.startMs,
                endMs = it.startMs,
                text = it.text,
                isFinal = true,
                source = it.source
            )
        }
        val firstNew = adapter.itemCount
        adapter.submitList(items) {
            // 有新内容才滚到底，编辑历史条目时不要跳走
            if (items.size > firstNew) scrollToBottom()
        }
        binding.tvHint.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        updateButtons()
    }

    // ---------------- 状态 -> 界面 ----------------

    private fun updateStatusRow(state: RecorderService.State) {
        binding.tvStatus.text = state.statusText.ifBlank {
            if (state.listening) getString(R.string.status_listening) else getString(R.string.status_idle)
        }
        binding.dotStatus.visibility = if (state.listening) View.VISIBLE else View.INVISIBLE

        binding.tvElapsed.text = if (state.startedAtElapsed > 0L) {
            TranscriptSegment.stamp(SystemClock.elapsedRealtime() - state.startedAtElapsed)
        } else {
            "00:00:00"
        }

        updateLastSegmentLabel(state)

        // 电平条：转写或录音任一在跑就显示
        binding.tvLevel.visibility = if (state.listening || state.recording) View.VISIBLE else View.GONE
        val level = recorderService?.currentLevel() ?: 0f
        if (level > lastLevel) lastLevel = level
        val bars = (lastLevel * 8).toInt().coerceIn(0, 8)
        binding.tvLevel.text = "█".repeat(bars) + "░".repeat(8 - bars)
        lastLevel *= 0.7f

        markArchiveButton(state.recording)
    }

    /**
     * "最后一条转写 14:32（已 95 秒没有新内容）"。
     *
     * 为什么需要它：厂商的省电策略可能在息屏后冻结应用，此时界面上看不出任何异常
     * —— 状态还是"正在聆听"，红点还亮着，但已经不出新文字了。
     * 用户只有靠这个读数才能发现转写其实断了。
     */
    private fun updateLastSegmentLabel(state: RecorderService.State) {
        if (!state.listening) {
            binding.tvLastSegment.visibility = View.GONE
            return
        }
        val last = state.lastSegmentWall
        if (last <= 0L) {
            binding.tvLastSegment.visibility = View.GONE
            return
        }

        val silentSec = (System.currentTimeMillis() - last) / 1000
        val clock = android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(last))

        binding.tvLastSegment.visibility = View.VISIBLE
        if (silentSec >= STALE_WARN_SEC) {
            binding.tvLastSegment.text = "最后一条 $clock · 已 $silentSec 秒没有新内容"
            binding.tvLastSegment.setTextColor(ContextCompat.getColor(this, R.color.warn_text))
        } else {
            binding.tvLastSegment.text = "最后一条 $clock"
            binding.tvLastSegment.setTextColor(ContextCompat.getColor(this, R.color.text_hint))
        }
    }

    private fun updateButtons() {
        val listening = recorderService?.state?.value?.listening == true
        binding.btnListen.text = getString(
            if (listening) R.string.btn_stop_listen else R.string.btn_start_listen
        )
        binding.btnMinutes.isEnabled = segments.isNotEmpty()
    }

    private fun markArchiveButton(recording: Boolean) {
        binding.btnArchive.text =
            if (recording) "停止存录音" else getString(R.string.btn_record_archive)
        val colorRes = if (recording) R.color.recording_red else R.color.text_primary
        binding.btnArchive.iconTint =
            android.content.res.ColorStateList.valueOf(getColor(colorRes))
    }

    private var lastError: String? = null

    private fun handleError(error: String?) {
        if (error.isNullOrBlank()) {
            lastError = null
            return
        }
        if (error == lastError) return
        lastError = error
        AlertDialog.Builder(this)
            .setTitle("出问题了")
            .setMessage(error)
            .setPositiveButton("知道了", null)
            .show()
    }

    // ---------------- 电池优化引导 ----------------

    private var batteryDismissed = false

    /**
     * 只在"系统确实会冻结应用"且用户没有主动忽略过时才显示提示条。
     * 用户点过「已设置完成」之后就不再打扰（本次进程内）。
     */
    private fun refreshBatteryCard() {
        val shouldShow = !batteryDismissed && !BatteryOptimization.isIgnoring(this)
        binding.cardBattery.visibility = if (shouldShow) View.VISIBLE else View.GONE
        if (shouldShow) {
            binding.tvBatteryHint.text = getString(R.string.battery_card_body)
        }
    }

    private fun showBatteryDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.battery_dlg_title)
            .setMessage(BatteryOptimization.guidanceText(this))
            .setPositiveButton(R.string.battery_btn_allow) { _, _ ->
                // 系统会弹一个确认框，回到界面时 onResume 会重新判断状态
                BatteryOptimization.requestIgnore(this)
            }
            .setNeutralButton(R.string.battery_btn_oem) { _, _ ->
                if (!BatteryOptimization.openOemSettings(this)) {
                    // 这台机器没有厂商私有页面，退回通用设置
                    toast("没找到厂商后台管理页，请在系统设置里手动允许后台运行")
                    BatteryOptimization.openBatterySettings(this)
                }
            }
            .setNegativeButton(R.string.battery_done) { _, _ ->
                batteryDismissed = true
                refreshBatteryCard()
                if (BatteryOptimization.isIgnoring(this)) {
                    toast(getString(R.string.battery_ok_toast))
                }
            }
            .show()
    }

    // ---------------- 时间轴交互 ----------------

    private fun onSegmentTapped(row: TimelineRow) {
        val actions = arrayOf("编辑这条文字", "删除这条", "复制这条文字")
        AlertDialog.Builder(this)
            .setTitle(TranscriptSegment.stamp(row.startMs) + "  " + row.text.take(18) +
                if (row.text.length > 18) "…" else "")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> editSegment(row)
                    1 -> confirmDeleteSegment(row)
                    else -> copyToClipboard(row.text)
                }
            }
            .show()
    }

    private fun editSegment(row: TimelineRow) {
        val input = android.widget.EditText(this).apply {
            setText(row.text)
            setSelection(row.text.length)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            gravity = android.view.Gravity.TOP
        }

        AlertDialog.Builder(this)
            .setTitle("编辑 " + TranscriptSegment.stamp(row.startMs))
            .setMessage("识别错的字可以直接在这里改。改完会立刻存进数据库。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) {
                    toast("内容不能为空，要删请用「删除这条」")
                    return@setPositiveButton
                }
                if (text == row.text) return@setPositiveButton
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { dao.updateSegmentText(row.id, text) }
                    // 不需要手动刷新：Room 的 Flow 会重新发射，DiffUtil 只重绘这一条
                    toast("已保存")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteSegment(row: TimelineRow) {
        AlertDialog.Builder(this)
            .setTitle("删除这条转写？")
            .setMessage(row.text)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { dao.deleteSegment(row.id) }
                    toast("已删除")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renderPartial(text: String) {
        if (text == lastPartialText) return
        lastPartialText = text

        if (text.isBlank()) {
            binding.tvPartial.visibility = View.GONE
            return
        }
        binding.tvPartial.visibility = View.VISIBLE
        binding.tvPartial.text = text
        binding.tvHint.visibility = View.GONE
    }

    private fun scrollToBottom() {
        val count = adapter.itemCount
        if (count > 0) {
            binding.listTimeline.scrollToPosition(count - 1)
        }
    }


    // ---------------- 加载 / 恢复会话 ----------------

    private suspend fun loadSession(entity: SessionEntity) {
        // 服务正在录一场进行中的会议时，不要用旧会话覆盖界面
        if (isServiceRunningWithSession()) return
        currentSessionId = entity.id
        currentTitle = entity.title
        minutesMarkdown = entity.minutesMarkdown
        segments = emptyList()
        sessionBaseElapsed = entity.startedAtElapsed
        observeTimeline(entity.id)
    }

    private fun offerRestore(entity: SessionEntity) {
        AlertDialog.Builder(this)
            .setTitle("发现未结束的会议")
            .setMessage(
                "「${entity.title}」没有正常结束，可能是上次被系统回收了。\n\n" +
                    "已经识别出的文字都还在，可以打开继续查看和导出。\n" +
                    "（要接着录新的内容请点「开始转写」，那会开始一场新会议。）"
            )
            .setPositiveButton("打开查看") { _, _ ->
                lifecycleScope.launch { loadSession(entity) }
            }
            .setNegativeButton("忽略", null)
            .show()
    }

    private fun showHistory() {
        lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { dao.getAllSessions() }
            if (all.isEmpty()) {
                toast("还没有历史记录")
                return@launch
            }
            val labels = all.map { s ->
                val flag = if (s.endedAt == null) "（未结束）" else ""
                "${s.title}$flag"
            }.toTypedArray()

            AlertDialog.Builder(this@MainActivity)
                .setTitle("历史会议")
                .setItems(labels) { _, which ->
                    lifecycleScope.launch { loadSession(all[which]) }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    // ---------------- 操作 ----------------

    private fun toggleListening() {
        val service = recorderService
        if (service != null && service.state.value.listening) {
            service.stopListening()
            service.stopArchive()
            return
        }

        if (fileTranscribing) {
            toast(getString(R.string.toast_transcribe_busy))
            return
        }

        if (!hasAudioPermission()) {
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!SpeechEngine.isAvailable(this)) {
            toast(getString(R.string.toast_no_recognizer))
            return
        }

        // 开始一场新会议：先断开旧会话的数据源、清空界面。
        // 服务建好新会话后会通过状态流通知我们，由 adoptSessionIfChanged 接上新的 Flow。
        timelineJob?.cancel()
        timelineJob = null
        adapter.submitList(emptyList())
        binding.tvPartial.visibility = View.GONE
        binding.tvHint.visibility = View.VISIBLE
        segments = emptyList()
        minutesMarkdown = null
        currentSessionId = null
        currentTitle = ""
        sessionBaseElapsed = 0L
        updateButtons()

        if (service != null) {
            // 新会话建好后，状态流会带着新的 sessionId 回来，由 adoptSessionIfChanged 切换界面
            service.startListening()
        } else {
            // 服务还没绑上：startForegroundService 拉起它。会话建好后状态流同样会接上
            val intent = RecorderService.startIntent(this, withArchive = false)
            try {
                ContextCompat.startForegroundService(this, intent)
            } catch (t: Throwable) {
                toast("无法启动后台转写服务：${t.javaClass.simpleName}")
                return
            }
            if (!bound) bindToService()
        }
    }

    private fun toggleArchive() {
        val service = recorderService ?: return
        if (service.state.value.recording) {
            service.stopArchive()
            return
        }
        if (!hasAudioPermission()) {
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        service.startArchive()
    }

    // ---------------- 会后转写：录音文件 -> 文字 ----------------

    /**
     * 「转写录音」入口：列出本机保存的 WAV 录音，挑一个转成文字。
     *
     * 为什么和实时转写互斥：两者都往时间轴落库，同时跑会把"正在说的"
     * 和"录音里的旧话"混在同一场会议里，谁也看不明白。
     */
    private fun showTranscribePicker() {
        if (fileTranscribing) return

        // 服务还在录（实时转写或存录音）时不让进，避免把两路内容混在一起
        if (recorderService?.isActive() == true) {
            toast(getString(R.string.toast_transcribe_archive_busy))
            return
        }

        val recordings = FileStore.listRecordings(this)
        if (recordings.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle(R.string.dlg_transcribe_empty_title)
                .setMessage(getString(R.string.dlg_transcribe_empty_msg))
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val labels = recordings.map { f ->
            val dur = FileTranscriber.wavDurationMs(f)
            val durLabel = if (dur > 0L) TranscriptSegment.stamp(dur) else "时长未知"
            "${f.name}（$durLabel）"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_transcribe_title)
            .setItems(labels) { _, which -> startFileTranscription(recordings[which]) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startFileTranscription(file: java.io.File) {
        // 设置了 sherpa 离线引擎时，录音转写也走内置模型（不要求 Android 13，且全离线）
        if (prefs.asrEngine == AppPrefs.ASR_ENGINE_SHERPA && SherpaEngine.isBundled(this)) {
            startSherpaFileTranscription(file)
            return
        }
        if (!FileTranscriber.isSupported(this)) {
            AlertDialog.Builder(this)
                .setTitle(R.string.dlg_transcribe_unsupported_title)
                .setMessage(getString(R.string.dlg_transcribe_unsupported_msg))
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        fileTranscribing = true
        fileSeq = 0
        fileTranscriber = null

        binding.btnListen.isEnabled = false
        binding.btnArchive.isEnabled = false
        binding.tvPartial.visibility = View.GONE
        binding.tvStatus.text = getString(R.string.transcribe_status_prepare)

        lifecycleScope.launch {
            val entity = currentSessionId?.let { dao.getSession(it) } ?: createFileSession()
            loadSession(entity)

            val transcriber = FileTranscriber(
                this@MainActivity,
                object : FileTranscriber.Listener {
                    override fun onProgress(done: Int, total: Int, partial: String) {
                        binding.tvStatus.text =
                            getString(R.string.transcribe_status_progress, done, total)
                        renderPartial(partial)
                    }

                    override fun onSegment(segment: TranscriptSegment) {
                        val sid = currentSessionId ?: return
                        val base = sessionBaseElapsed
                        val seq = fileSeq++
                        // 每段立即落库：进程被杀也不丢；Room 的 Flow 会自动刷新时间轴
                        lifecycleScope.launch {
                            dao.upsertSegment(
                                Mappers.toEntity(sid, seq, segment, base)
                            )
                        }
                    }

                    override fun onState(state: FileTranscriber.State, detail: String) {
                        when (state) {
                            FileTranscriber.State.ERROR -> {
                                binding.tvStatus.text = detail
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("转写录音失败")
                                    .setMessage(detail)
                                    .setPositiveButton("知道了", null)
                                    .show()
                            }

                            FileTranscriber.State.STOPPED -> {
                                binding.tvStatus.text =
                                    getString(R.string.transcribe_status_done, fileSeq)
                                toast(getString(R.string.toast_transcribe_done, fileSeq))
                            }

                            else -> {
                                if (detail.isNotBlank()) binding.tvStatus.text = detail
                            }
                        }
                    }
                }
            )
            fileTranscriber = transcriber

            val ok = transcriber.transcribe(file, prefs.languageTag)

            fileTranscriber = null
            fileTranscribing = false
            binding.btnListen.isEnabled = SpeechEngine.isAvailable(this@MainActivity)
            binding.btnArchive.isEnabled = true
            binding.btnMinutes.isEnabled = segments.isNotEmpty()
            if (ok) {
                binding.tvStatus.text = getString(R.string.transcribe_status_done, fileSeq)
            }
        }
    }

    /** sherpa 离线引擎的录音转写：WAV -> 流式模型逐段切句，边转边落库 */
    private fun startSherpaFileTranscription(file: java.io.File) {
        fileTranscribing = true
        fileSeq = 0

        binding.btnListen.isEnabled = false
        binding.btnArchive.isEnabled = false
        binding.tvPartial.visibility = View.GONE
        binding.tvStatus.text = getString(R.string.transcribe_status_prepare)

        lifecycleScope.launch {
            val entity = currentSessionId?.let { dao.getSession(it) } ?: createFileSession()
            loadSession(entity)

            val sherpa = SherpaEngine(
                this@MainActivity,
                object : SherpaEngine.Listener {
                    override fun onPartial(text: String) {
                        renderPartial(text)
                    }

                    override fun onSegment(segment: TranscriptSegment) {
                        val sid = currentSessionId ?: return
                        val base = sessionBaseElapsed
                        val seq = fileSeq++
                        lifecycleScope.launch {
                            dao.upsertSegment(Mappers.toEntity(sid, seq, segment, base))
                        }
                    }

                    override fun onState(state: SherpaEngine.State, detail: String) {
                        if (state == SherpaEngine.State.ERROR && detail.isNotBlank()) {
                            binding.tvStatus.text = detail
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("转写录音失败")
                                .setMessage(detail)
                                .setPositiveButton("知道了", null)
                                .show()
                        } else if (detail.isNotBlank()) {
                            binding.tvStatus.text = detail
                        }
                    }

                    override fun onLevel(level: Float) = Unit
                }
            )

            val segments = sherpa.transcribeFile(file) { done, total, partial ->
                binding.tvStatus.text =
                    getString(R.string.transcribe_status_progress, done, total)
                renderPartial(partial)
            }

            fileTranscribing = false
            binding.btnListen.isEnabled = SpeechEngine.isAvailable(this@MainActivity)
            binding.btnArchive.isEnabled = true
            binding.btnMinutes.isEnabled = segments.isNotEmpty()
            binding.tvStatus.text = getString(R.string.transcribe_status_done, segments.size)
            if (segments.isNotEmpty()) {
                toast(getString(R.string.toast_transcribe_done, segments.size))
            }
        }
    }

    /** 文件转写没有"开始转写"那一步，需要一个会话容器来放结果 */
    private suspend fun createFileSession(): SessionEntity {
        val id = UUID.randomUUID().toString()
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val entity = SessionEntity(
            id = id,
            title = Exporter.defaultTitle(nowWall),
            startedAtWall = nowWall,
            startedAtElapsed = nowElapsed,
            endedAt = null
        )
        dao.startSession(entity)
        return entity
    }

    // ---------------- 纪要 ----------------

    private fun requestMinutes() {
        if (segments.isEmpty()) {
            toast("还没有转写内容")
            return
        }
        if (prefs.apiKey.isBlank()) {
            AlertDialog.Builder(this)
                .setTitle("需要 DeepSeek API Key")
                .setMessage(
                    "生成纪要用的是 DeepSeek 的对话模型（语音转文字用的是手机自带引擎，不需要 Key）。\n\n" +
                        "去 platform.deepseek.com 创建一个 Key，填到设置里就能用。"
                )
                .setPositiveButton("去设置") { _, _ ->
                    startActivity(Intent(this, SettingsActivity::class.java))
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        val input = android.widget.EditText(this).apply {
            hint = "额外要求（可留空），例如：重点标出风险项和责任人"
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        AlertDialog.Builder(this)
            .setTitle("生成会议纪要")
            .setMessage("将把 ${segments.size} 段转写文字（约 ${segments.sumOf { it.text.length }} 字）发给 DeepSeek 整理。")
            .setView(input)
            .setPositiveButton("开始生成") { _, _ ->
                doGenerateMinutes(input.text?.toString().orEmpty())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doGenerateMinutes(extra: String) {
        binding.tvStatus.text = "正在调用 DeepSeek 生成纪要…"
        binding.btnMinutes.isEnabled = false

        val snapshot = segments.toList()
        val sessionId = currentSessionId

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                deepSeek.generateMinutes(snapshot, meetingTitle = currentTitle.ifBlank { null }, extraInstruction = extra)
            }
            binding.btnMinutes.isEnabled = true

            when (result) {
                is DeepSeekClient.Result.Ok -> {
                    minutesMarkdown = result.content
                    binding.tvStatus.text = "纪要已生成"
                    // 纪要也存库，换个界面回来还在
                    if (sessionId != null) {
                        withContext(Dispatchers.IO) { dao.saveMinutes(sessionId, result.content) }
                    }
                    showMinutesDialog(result.content, result.usage)
                }

                is DeepSeekClient.Result.Fail -> {
                    binding.tvStatus.text = "纪要生成失败"
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("生成失败")
                        .setMessage(result.message)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun showMinutesDialog(markdown: String, usage: DeepSeekClient.Usage?) {
        val view = android.widget.ScrollView(this).apply {
            setPadding(dp(20), dp(16), dp(20), dp(8))
            addView(android.widget.TextView(this@MainActivity).apply {
                text = markdown
                textSize = 14f
                setLineSpacing(dp(4).toFloat(), 1.1f)
                setTextIsSelectable(true)
            })
        }

        val tokenInfo = usage?.let { "\n\n（本次消耗 ${it.totalTokens} tokens）" }.orEmpty()

        AlertDialog.Builder(this)
            .setTitle("会议纪要")
            .setMessage("整理完成，可复制或导出。$tokenInfo")
            .setView(view)
            .setPositiveButton("导出 Markdown") { _, _ -> exportAs(ExportFormat.MARKDOWN) }
            .setNeutralButton("复制") { _, _ -> copyToClipboard(markdown) }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------------- 导出 ----------------

    private fun showExportDialog() {
        if (segments.isEmpty()) {
            toast("还没有可导出的内容")
            return
        }
        val labels = resources.getStringArray(R.array.export_formats)
        AlertDialog.Builder(this)
            .setTitle(R.string.dlg_export_title)
            .setItems(labels) { _, which ->
                val fmt = when (which) {
                    0 -> ExportFormat.PLAIN_TEXT
                    1 -> ExportFormat.MARKDOWN
                    else -> ExportFormat.SRT
                }
                exportAs(fmt)
            }
            .show()
    }

    private fun exportAs(format: ExportFormat) {
        val session = buildSession()
        val (content, ext) = when (format) {
            ExportFormat.PLAIN_TEXT -> Exporter.toPlainText(session) to "txt"
            ExportFormat.MARKDOWN -> Exporter.toMarkdown(session, minutesMarkdown) to "md"
            ExportFormat.SRT -> Exporter.toSrt(session) to "srt"
        }

        val file = FileStore.newExportFile(this, Exporter.fileName(session, ext))

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    file.writeText(content)
                    true
                } catch (t: Throwable) {
                    false
                }
            }
            if (ok) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("已导出")
                    .setMessage("${file.absolutePath}\n\n接上数据线就能在电脑上找到这个文件。")
                    .setPositiveButton("复制路径") { _, _ -> copyToClipboard(file.absolutePath) }
                    .setNegativeButton("知道了", null)
                    .show()
            } else {
                toast("导出失败：写文件出错")
            }
        }
    }

    private fun buildSession(): MeetingSession {
        val service = recorderService
        val startedElapsed = service?.state?.value?.startedAtElapsed ?: 0L
        val durationMs = if (startedElapsed > 0L) {
            SystemClock.elapsedRealtime() - startedElapsed
        } else {
            segments.lastOrNull()?.endMs ?: 0L
        }
        val nowWall = System.currentTimeMillis()
        val startedWall = if (startedElapsed > 0L) nowWall - durationMs else nowWall

        return MeetingSession(
            title = currentTitle.ifBlank { Exporter.defaultTitle(startedWall) },
            startedAt = startedWall,
            endedAt = nowWall,
            segments = segments.toList()
        )
    }

    // ---------------- 菜单 ----------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_export -> {
            showExportDialog(); true
        }

        R.id.action_history -> {
            showHistory(); true
        }

        R.id.action_clear -> {
            confirmClear(); true
        }

        R.id.action_settings -> {
            startActivity(Intent(this, SettingsActivity::class.java)); true
        }

        R.id.action_transcribe -> {
            showTranscribePicker(); true
        }

        else -> super.onOptionsItemSelected(item)
    }

    private fun confirmClear() {
        val running = recorderService?.state?.value?.listening == true
        val message = if (running) {
            "现在正在转写，清空后新识别的内容会继续出现在空白的时间轴上（旧内容不会回来）。\n\n" +
                "时间轴上的文字会从数据库里删除。"
        } else {
            "时间轴上的文字会从数据库里删除，已导出的文件不受影响。"
        }

        AlertDialog.Builder(this)
            .setTitle("清空本次转写？")
            .setMessage(message)
            .setPositiveButton("清空") { _, _ ->
                val id = currentSessionId
                lifecycleScope.launch {
                    if (id != null) {
                        withContext(Dispatchers.IO) { dao.resetSession(id) }
                    }
                    // 不用手动清列表：Room 的 Flow 会因为 DELETE 重新发射空列表
                    segments = emptyList()
                    minutesMarkdown = null
                    binding.tvHint.visibility = View.VISIBLE
                    binding.tvStatus.text = getString(R.string.status_idle)
                    updateButtons()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 小工具 ----------------

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("会议记录", text))
        toast(getString(R.string.toast_copied))
    }

    private fun buildSubtitle(): String {
        val lang = AppPrefs.LANGUAGES.firstOrNull { it.first == prefs.languageTag }?.second
            ?: prefs.languageTag
        val running = recorderService?.isActive() == true
        return if (running) "$lang · 转写进行中（后台运行）" else "$lang · 系统语音识别"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        /**
         * 多久没有新转写就提示"可能被冻结"。
         * 45 秒是权衡：正常会议里停顿 40 秒以上很常见（有人翻资料），
         * 报太早会误报，报太晚用户已经损失了内容。
         */
        private const val STALE_WARN_SEC = 45L
    }
}
