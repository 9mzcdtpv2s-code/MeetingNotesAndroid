package com.dsh.meetingnotes

import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.dsh.meetingnotes.data.AppPrefs
import com.dsh.meetingnotes.databinding.ActivitySettingsBinding
import com.dsh.meetingnotes.net.DeepSeekClient
import com.dsh.meetingnotes.speech.SpeechEngine
import com.dsh.meetingnotes.util.BatteryOptimization
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var prefs: AppPrefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.subtitle = if (SpeechEngine.isOnDeviceAvailable(this)) {
            "本机支持离线识别"
        } else {
            "识别由系统语音服务提供"
        }

        binding.etApiKey.setText(prefs.apiKey)

        // 模型下拉
        val models = AppPrefs.MODELS
        binding.acModel.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, models)
        )
        binding.acModel.setText(prefs.model, false)
        binding.acModel.setOnItemClickListener { _, _, position, _ ->
            prefs.model = models[position]
        }

        // 语言下拉
        val langLabels = AppPrefs.LANGUAGES.map { it.second }
        binding.acLanguage.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, langLabels)
        )
        binding.acLanguage.setText(labelOf(prefs.languageTag), false)
        binding.acLanguage.setOnItemClickListener { _, _, position, _ ->
            prefs.languageTag = AppPrefs.LANGUAGES[position].first
        }

        // 识别引擎下拉
        val engines = AppPrefs.ASR_ENGINES.map { it.second }
        binding.acEngine.setAdapter(
            ArrayAdapter(this, android.R.layout.simple_list_item_1, engines)
        )
        binding.acEngine.setText(labelOfEngine(prefs.asrEngine), false)
        binding.acEngine.setOnItemClickListener { _, _, position, _ ->
            prefs.asrEngine = AppPrefs.ASR_ENGINES[position].first
        }

        binding.btnSave.setOnClickListener { save() }
        binding.btnTest.setOnClickListener { testConnection() }
        binding.btnBattery.setOnClickListener { showBatteryDialog() }
    }

    private fun showBatteryDialog() {
        val ignoring = BatteryOptimization.isIgnoring(this)
        val statusLine = if (ignoring) {
            "当前状态：已加入白名单 ✅"
        } else {
            "当前状态：未加入白名单 ⚠️ 息屏后可能被系统冻结"
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.settings_battery)
            .setMessage(statusLine + "\n\n" + BatteryOptimization.guidanceText(this))
            .setPositiveButton(R.string.battery_btn_allow) { _, _ ->
                BatteryOptimization.requestIgnore(this)
            }
            .setNeutralButton(R.string.battery_btn_oem) { _, _ ->
                if (!BatteryOptimization.openOemSettings(this)) {
                    BatteryOptimization.openBatterySettings(this)
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun labelOf(tag: String): String =
        AppPrefs.LANGUAGES.firstOrNull { it.first == tag }?.second ?: tag

    private fun labelOfEngine(id: String): String =
        AppPrefs.ASR_ENGINES.firstOrNull { it.first == id }?.second ?: id

    private fun save() {
        prefs.apiKey = binding.etApiKey.text?.toString().orEmpty()
        val model = binding.acModel.text?.toString().orEmpty()
        if (model.isNotBlank()) prefs.model = model
        val label = binding.acLanguage.text?.toString().orEmpty()
        AppPrefs.LANGUAGES.firstOrNull { it.second == label }?.let { prefs.languageTag = it.first }
        val engineLabel = binding.acEngine.text?.toString().orEmpty()
        AppPrefs.ASR_ENGINES.firstOrNull { it.second == engineLabel }?.let { prefs.asrEngine = it.first }
        finish()
    }

    private fun testConnection() {
        // 先把界面上当前填的 Key 落到偏好里，否则测的还是旧的
        prefs.apiKey = binding.etApiKey.text?.toString().orEmpty()
        val model = binding.acModel.text?.toString().orEmpty()
        if (model.isNotBlank()) prefs.model = model

        if (prefs.apiKey.isBlank()) {
            showResult("请先填写 API Key", ok = false)
            return
        }

        binding.btnTest.isEnabled = false
        showResult("正在测试…", ok = true, neutral = true)

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { DeepSeekClient(prefs).testConnection() }
            binding.btnTest.isEnabled = true
            when (result) {
                is DeepSeekClient.Result.Ok ->
                    showResult("连接正常，模型回复：${result.content}", ok = true)

                is DeepSeekClient.Result.Fail ->
                    showResult(result.message, ok = false)
            }
        }
    }

    private fun showResult(text: String, ok: Boolean, neutral: Boolean = false) {
        binding.tvTestResult.visibility = View.VISIBLE
        binding.tvTestResult.text = text
        val color = when {
            neutral -> R.color.text_secondary
            ok -> R.color.ok_green
            else -> R.color.recording_red
        }
        binding.tvTestResult.setTextColor(getColor(color))
    }
}
