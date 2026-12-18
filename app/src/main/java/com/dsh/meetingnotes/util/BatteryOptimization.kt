package com.dsh.meetingnotes.util

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * 电池优化白名单。
 *
 * 为什么需要这个：前台服务能防住"系统回收进程"，但防不住国产 ROM 的"后台冻结"。
 * 小米、华为、OPPO、vivo 等都有自己的省电策略，App 进了后台就可能被冻结
 * —— 麦克风不再回调，转写静默中断，用户完全看不出来。
 *
 * 这是实际使用中最常见的投诉来源，所以要在界面上主动引导用户关掉。
 */
object BatteryOptimization {

    private const val TAG = "BatteryOptimization"

    /** 是否已经被系统豁免（true = 不会因为省电被杀） */
    fun isIgnoring(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return try {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (t: Throwable) {
            Log.w(TAG, "查询电池优化状态失败", t)
            // 查不出来就当作"需要引导"，宁可多提示一次
            false
        }
    }

    /**
     * 弹出系统的"是否忽略电池优化"对话框。
     *
     * 需要清单里声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS。
     * 注意：Google Play 对使用这个权限的 App 有额外审核要求，侧载/企业内部分发不受影响。
     */
    @SuppressLint("BatteryLife")
    fun requestIgnore(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "系统忽略电池优化对话框打不开，退回设置页", t)
            openBatterySettings(context)
        }
    }

    /** 打开系统的电池优化设置列表 */
    fun openBatterySettings(context: Context): Boolean {
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            })
        }
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: Throwable) {
                // 试下一个
            }
        }
        return false
    }

    /**
     * 打开厂商自带的"自启动/后台运行"管理页。
     *
     * 这些页面的组件名没有官方 API，都是各家私有的，而且系统升级就可能改掉。
     * 所以每个都 try 一遍，全失败就返回 false，由调用方退回通用设置页。
     */
    fun openOemSettings(context: Context): Boolean {
        val miui = Intent().apply {
            setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        }
        val emui = Intent().apply {
            setClassName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            )
        }
        val coloros = Intent().apply {
            setClassName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity"
            )
        }
        val vivo = Intent().apply {
            setClassName(
                "com.vivo.permissionmanager",
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
            )
        }
        val samsung = Intent().apply {
            setClassName(
                "com.samsung.android.lool",
                "com.samsung.android.sm.ui.battery.BatteryActivity"
            )
        }
        val letv = Intent().apply {
            setClassName(
                "com.letv.android.letvsafe",
                "com.letv.android.letvsafe.AutobootManageActivity"
            )
        }
        val oppo = Intent().apply {
            setClassName(
                "com.oppo.safe",
                "com.oppo.safe.permission.startup.StartupAppListActivity"
            )
        }

        for (intent in listOf(miui, emui, coloros, vivo, samsung, letv, oppo)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
                return true
            } catch (_: Throwable) {
                // 这台机器没有这个页面，继续试
            }
        }
        return false
    }

    /** 当前设备的厂商名，用来把提示文案写得更具体 */
    fun oemName(): String {
        val brand = Build.BRAND.orEmpty().lowercase()
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") -> "小米/红米"
            manufacturer.contains("huawei") || brand.contains("honor") -> "华为/荣耀"
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") -> "OPPO/一加"
            brand.contains("vivo") || brand.contains("iqoo") -> "vivo/iQOO"
            brand.contains("samsung") -> "三星"
            brand.contains("meizu") -> "魅族"
            brand.contains("google") || manufacturer.contains("google") -> "Google"
            else -> Build.MANUFACTURER.orEmpty().ifBlank { "本机" }
        }
    }

    /** 给用户看的引导文案 */
    fun guidanceText(context: Context): String {
        val oem = oemName()
        return buildString {
            append("Android 和 $oem 的省电策略可能在息屏后冻结本应用，")
            append("导致转写静默中断（界面上看不出异常，但不再出新文字）。\n\n")
            append("建议做两件事：\n")
            append("1. 允许本应用忽略电池优化\n")
            append("2. 在 ${oem} 的「自启动 / 后台运行」管理里允许本应用后台运行\n\n")
            append("这样一场一小时的会议才不会中途断掉。")
        }
    }
}
