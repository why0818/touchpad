package com.qoder.touchpad.tablet

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** 检查 GitHub Release 上的 latest.json 并下载、校验 APK */
class AppUpdater(private val activity: Activity, private val channel: String) {

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val sha256: String,
        val notes: String
    )

    private val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var cacheUrl: String? = null
    @Volatile
    private var cacheBody: ByteArray? = null
    @Volatile
    private var cacheAt: Long = 0L

    companion object {
        const val DEFAULT_SOURCE = "why0818/touchpad"
    }

    var source: String
        get() = (prefs.getString("update_source", "") ?: "").ifBlank { DEFAULT_SOURCE }
        set(value) {
            prefs.edit().putString("update_source", value.trim()).apply()
        }

    fun currentVersionName(): String {
        return try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun currentVersionCode(): Int {
        return try {
            val info = activity.packageManager.getPackageInfo(activity.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
        } catch (_: Exception) {
            0
        }
    }

    fun resolveManifestUrl(raw: String = source): String {
        val v = raw.trim().trimEnd('/')
        if (v.startsWith("http://") || v.startsWith("https://")) {
            val m = Regex("^https?://github\\.com/([^/]+)/([^/]+)$").matchEntire(v)
            if (m != null) {
                return "https://github.com/${m.groupValues[1]}/${m.groupValues[2]}/releases/latest/download/latest.json"
            }
            return v
        }
        return "https://github.com/$v/releases/latest/download/latest.json"
    }

    private fun openConnection(
        url: String,
        connectTimeout: Int = 5000,
        readTimeout: Int = 10000
    ): HttpURLConnection {
        var current = url
        repeat(6) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "TouchpadUpdater")
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location") ?: throw IOException("重定向地址无效")
                conn.disconnect()
                current = URL(URL(current), location).toString()
                return@repeat
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            return conn
        }
        throw IOException("重定向次数过多")
    }

    private fun httpGet(url: String): ByteArray {
        val now = System.currentTimeMillis()
        if (url == cacheUrl && now - cacheAt < 10000L) {
            cacheBody?.let { return it }
        }
        val conn = openConnection(url)
        try {
            val body = conn.inputStream.use { it.readBytes() }
            cacheUrl = url
            cacheBody = body
            cacheAt = System.currentTimeMillis()
            return body
        } finally {
            conn.disconnect()
        }
    }

    fun check(onNew: (Info) -> Unit, onUpToDate: (String) -> Unit, onError: (String) -> Unit) {
        val rawSource = source
        if (rawSource.isBlank()) {
            main.post { onError("未设置更新源") }
            return
        }
        Thread {
            try {
                val body = httpGet(resolveManifestUrl(rawSource))
                val root = JSONObject(String(body, Charsets.UTF_8))
                val obj = root.optJSONObject(channel) ?: throw IOException("更新清单缺少当前端信息")
                val code = obj.optInt("versionCode", 0)
                val name = obj.optString("versionName", "")
                val url = obj.optString("url", "")
                val sha = obj.optString("sha256", "")
                val notes = obj.optString("notes", "")
                if (url.isBlank()) throw IOException("更新清单缺少下载地址")
                if (code <= currentVersionCode()) {
                    main.post { onUpToDate(name) }
                } else {
                    main.post { onNew(Info(code, name, url, sha, notes)) }
                }
            } catch (e: Exception) {
                main.post { onError(e.message ?: e.javaClass.simpleName) }
            }
        }.start()
    }

    fun download(
        info: Info,
        onProgress: (Int) -> Unit,
        onDone: (File?) -> Unit,
        onError: (String) -> Unit
    ) {
        Thread {
            var conn: HttpURLConnection? = null
            try {
                val dir = File(activity.filesDir, "update").apply { mkdirs() }
                val outFile = File(dir, "update.apk")
                val part = File(dir, "update.apk.part")
                if (part.exists()) part.delete()
                conn = openConnection(info.url, 10000, 30000)
                val total = conn.contentLengthLong
                val md = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L
                var lastPct = -1
                conn.inputStream.buffered(64 * 1024).use { input ->
                    FileOutputStream(part).buffered(64 * 1024).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            md.update(buf, 0, n)
                            downloaded += n
                            if (total > 0) {
                                val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    main.post { onProgress(pct) }
                                }
                            } else if (downloaded == n.toLong()) {
                                main.post { onProgress(-1) }
                            }
                        }
                    }
                }
                val expected = info.sha256.trim().lowercase()
                if (expected.isNotEmpty()) {
                    val actual = md.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(expected, true)) {
                        part.delete()
                        throw IOException("安装包校验失败")
                    }
                }
                if (outFile.exists()) outFile.delete()
                if (!part.renameTo(outFile)) {
                    part.copyTo(outFile, overwrite = true)
                    part.delete()
                }
                main.post { onDone(outFile) }
            } catch (e: Exception) {
                main.post { onError(e.message ?: "下载失败") }
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {
                }
            }
        }.start()
    }

    fun install(): Boolean {
        val file = File(File(activity.filesDir, "update"), "update.apk")
        if (!file.exists()) {
            Toast.makeText(activity, "安装包不存在，请重新下载", Toast.LENGTH_SHORT).show()
            return false
        }
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            try {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            } catch (_: Exception) {
            }
            Toast.makeText(activity, "请允许本应用安装未知应用后重试", Toast.LENGTH_LONG).show()
            return false
        }
        return try {
            val uri = Uri.parse("content://${activity.packageName}.apkprovider/update.apk")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                clipData = ClipData.newUri(activity.contentResolver, "update", uri)
            }
            activity.startActivity(intent)
            true
        } catch (e: Exception) {
            Toast.makeText(activity, "无法启动安装器：${e.message}", Toast.LENGTH_LONG).show()
            false
        }
    }
}

/** 应用内检查更新、下载与安装对话框 */
class UpdateController(private val activity: Activity, private val channel: String) {

    private val updater = AppUpdater(activity, channel)

    private fun isLight(): Boolean {
        return activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("light_theme", false)
    }

    private fun color(attrRes: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!activity.theme.resolveAttribute(attrRes, tv, true)) return fallback
        return if (tv.resourceId != 0) activity.getColor(tv.resourceId) else tv.data
    }

    private fun dp(v: Float): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun showCardDialog(dialog: Dialog, widthFraction: Float = 0.86f) {
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setDimAmount(if (isLight()) 0f else 0.35f)
        dialog.show()
        dialog.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * widthFraction).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun cardRoot(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.card_bg)
        setPadding(dp(18f), dp(16f), dp(18f), dp(14f))
    }

    private fun richTextColor(): Int {
        return color(R.attr.cTextPrimary, if (isLight()) 0xFF0F2237.toInt() else 0xFFE5EDF5.toInt())
    }

    private fun subTextColor(): Int {
        return color(R.attr.cTextSecondary, if (isLight()) 0xFF4D637B.toInt() else 0xFF9AA9BC.toInt())
    }

    private fun titleView(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(richTextColor())
    }

    private fun messageView(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTextColor(subTextColor())
        setLineSpacing(0f, 1.18f)
        setPadding(0, dp(8f), 0, 0)
    }

    private fun dialogButton(label: String, primary: Boolean, onClick: () -> Unit): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        minWidth = 0
        minimumWidth = 0
        minimumHeight = 0
        setBackgroundResource(if (primary) R.drawable.btn_primary else R.drawable.btn_secondary)
        setTextColor(if (primary) color(R.attr.cOnAccent, 0xFFFFFFFF.toInt()) else richTextColor())
        setPadding(dp(14f), 0, dp(14f), 0)
        setOnClickListener { onClick() }
    }

    private fun addButton(
        row: LinearLayout,
        label: String,
        primary: Boolean,
        onClick: () -> Unit
    ) {
        val b = dialogButton(label, primary, onClick)
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(38f)
        ).apply { marginStart = dp(8f) }
        row.addView(b, lp)
    }

    private fun buttonRow(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        setPadding(0, dp(12f), 0, 0)
    }

    fun checkForUpdate() {
        if (updater.source.isBlank()) {
            showSourceDialog(null)
            return
        }
        Toast.makeText(activity, "正在检查更新…", Toast.LENGTH_SHORT).show()
        updater.check(
            onNew = { info -> showUpdateAvailable(info) },
            onUpToDate = {
                Toast.makeText(
                    activity,
                    "当前已是最新版本 v${updater.currentVersionName()}",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onError = { msg -> showErrorDialog(msg) }
        )
    }

    fun editSource() {
        showSourceDialog(null)
    }

    private fun showSourceDialog(error: String?) {
        val dialog = Dialog(activity)
        val root = cardRoot()
        root.addView(titleView("更新源设置"))
        val desc = if (error.isNullOrBlank()) {
            "填写 GitHub 仓库（owner/repo），或 latest.json 的完整网址。\n发布新 Release 后应用会自动读取最新版本。"
        } else {
            "上次检查失败：$error\n\n填写 GitHub 仓库（owner/repo），或 latest.json 的完整网址。"
        }
        root.addView(messageView(desc))
        val input = EditText(activity).apply {
            setText(updater.source)
            hint = "owner/repo 或 https://.../latest.json"
            textSize = 13f
            setTextColor(richTextColor())
            setHintTextColor(color(R.attr.cTextMuted, if (isLight()) 0xFF7A8DA2.toInt() else 0xFF6F8196.toInt()))
            setBackgroundResource(R.drawable.edit_bg)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        root.addView(input, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12f) })
        val row = buttonRow()
        addButton(row, "取消", false) { dialog.dismiss() }
        addButton(row, "保存并检查", true) {
            val value = input.text.toString().trim()
            if (value.isBlank()) {
                Toast.makeText(activity, "请填写更新源", Toast.LENGTH_SHORT).show()
            } else {
                updater.source = value
                dialog.dismiss()
                checkForUpdate()
            }
        }
        root.addView(row)
        dialog.setContentView(root)
        showCardDialog(dialog, 0.9f)
    }

    private fun showErrorDialog(message: String) {
        val dialog = Dialog(activity)
        val root = cardRoot()
        root.addView(titleView("检查更新失败"))
        root.addView(messageView(message))
        val row = buttonRow()
        addButton(row, "关闭", false) { dialog.dismiss() }
        addButton(row, "修改更新源", true) {
            dialog.dismiss()
            showSourceDialog(message)
        }
        root.addView(row)
        dialog.setContentView(root)
        showCardDialog(dialog)
    }

    private fun showUpdateAvailable(info: AppUpdater.Info) {
        val dialog = Dialog(activity)
        val root = cardRoot()
        root.addView(titleView("发现新版本 v${info.versionName}"))
        val notes = info.notes.ifBlank { "包含功能优化与问题修复。" }
        root.addView(messageView("$notes\n\n当前版本：v${updater.currentVersionName()}"))
        val row = buttonRow()
        addButton(row, "稍后", false) { dialog.dismiss() }
        addButton(row, "立即更新", true) {
            dialog.dismiss()
            startDownload(info)
        }
        root.addView(row)
        dialog.setContentView(root)
        showCardDialog(dialog)
    }

    private fun startDownload(info: AppUpdater.Info) {
        val dialog = Dialog(activity)
        dialog.setCancelable(false)
        val root = cardRoot()
        root.addView(titleView("正在下载 v${info.versionName}"))
        val msg = messageView("准备下载…")
        root.addView(msg)
        val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(color(R.attr.cAccent, 0xFF4C8DFF.toInt()))
            progressBackgroundTintList = ColorStateList.valueOf(
                color(R.attr.cPillStroke, if (isLight()) 0xFFC7D6E8.toInt() else 0xFF2A3C51.toInt())
            )
        }
        root.addView(bar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(6f)
        ).apply { topMargin = dp(12f) })
        dialog.setContentView(root)
        showCardDialog(dialog, 0.8f)

        updater.download(
            info = info,
            onProgress = { pct ->
                if (pct < 0) {
                    bar.isIndeterminate = true
                    msg.text = "正在下载…"
                } else {
                    bar.isIndeterminate = false
                    bar.progress = pct
                    msg.text = "正在下载更新… $pct%"
                }
            },
            onDone = {
                dialog.dismiss()
                if (!updater.install()) {
                    Toast.makeText(activity, "如未弹出安装界面，请允许安装未知应用后重试", Toast.LENGTH_LONG).show()
                }
            },
            onError = { err ->
                dialog.dismiss()
                Toast.makeText(activity, "下载失败：$err", Toast.LENGTH_LONG).show()
            }
        )
    }
}
