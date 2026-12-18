package com.dsh.meetingnotes.util

import android.content.Context
import java.io.File

/**
 * 文件存储。
 *
 * 用 getExternalFilesDir() 而不是共享的 Documents 目录：Android 10+ 的分区存储下，
 * 写共享目录要走 SAF 或 MediaStore，复杂且要用户授权。App 专属目录无需任何权限，
 * 而且用数据线连电脑就能直接拷出来（路径：Android/data/com.dsh.meetingnotes/files/）。
 */
object FileStore {

    private fun root(context: Context): File =
        (context.getExternalFilesDir(null) ?: context.filesDir).also { it.mkdirs() }

    fun recordingsDir(context: Context): File =
        File(root(context), "recordings").also { it.mkdirs() }

    fun exportsDir(context: Context): File =
        File(root(context), "exports").also { it.mkdirs() }

    /** 新录音文件：rec_20250611_1430.wav */
    fun newRecordingFile(context: Context): File {
        val name = "rec_" + Timestamps.compact() + ".wav"
        return File(recordingsDir(context), name)
    }

    fun newExportFile(context: Context, fileName: String): File =
        File(exportsDir(context), fileName)

    /** 列出所有录音，新的在前 */
    fun listRecordings(context: Context): List<File> =
        recordingsDir(context).listFiles { f -> f.isFile && f.extension == "wav" }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

    /** 列出所有导出文件，新的在前 */
    fun listExports(context: Context): List<File> =
        exportsDir(context).listFiles { f -> f.isFile }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
}

object Timestamps {
    private val fmt = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)

    fun compact(): String = fmt.format(java.util.Date())

    fun forFileName(): String = compact()
}
