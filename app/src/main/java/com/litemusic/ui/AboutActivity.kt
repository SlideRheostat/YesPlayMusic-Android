package com.litemusic.ui

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.litemusic.R
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 关于页：应用图标、名称、版本、原项目与当前项目 GitHub 地址、检查更新。
 * 更新源：GitHub Releases 的 latest。
 */
class AboutActivity : AppCompatActivity() {

    companion object {
        private const val RELEASES_API =
            "https://api.github.com/repos/SlideRheostat/YesPlayMusic-Android/releases/latest"
        private const val REPO_ORIGINAL = "https://github.com/qier222/YesPlayMusic"
        private const val REPO_MINE = "https://github.com/SlideRheostat/YesPlayMusic-Android"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var status: TextView
    private lateinit var checkBtn: MaterialButton
    private var localVersion = ""

    private var downloadId = -1L
    private var receiver: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        localVersion = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty()

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<TextView>(R.id.about_version).text =
            getString(R.string.version_format, localVersion)
        status = findViewById(R.id.about_status)
        checkBtn = findViewById(R.id.btn_check_update)
        checkBtn.setOnClickListener { checkUpdate() }

        findViewById<TextView>(R.id.link_original).setOnClickListener { openUrl(REPO_ORIGINAL) }
        findViewById<TextView>(R.id.link_mine).setOnClickListener { openUrl(REPO_MINE) }
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
        }
    }

    private fun checkUpdate() {
        status.text = getString(R.string.checking_update)
        checkBtn.isEnabled = false
        executor.execute {
            val result = runCatching { fetchLatest() }
            main.post {
                if (isFinishing || isDestroyed) return@post
                checkBtn.isEnabled = true
                result.onSuccess { handleLatest(it) }
                    .onFailure {
                        status.text = getString(R.string.update_check_failed)
                    }
            }
        }
    }

    private fun fetchLatest(): JSONObject {
        val conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "YesPlayMusic-Android")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            if (code >= 400 || text.isEmpty()) throw IllegalStateException("HTTP $code")
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun handleLatest(json: JSONObject) {
        val tag = json.optString("tag_name").ifEmpty { json.optString("name") }
        if (tag.isEmpty() || !isNewer(tag, localVersion)) {
            status.text = getString(R.string.update_latest)
            return
        }
        status.text = getString(R.string.update_found, tag)
        val assetUrl = findApkAsset(json)
        if (assetUrl == null) {
            status.text = getString(R.string.update_download_failed)
            return
        }
        startDownload(assetUrl)
    }

    /** 从 release 附件中挑选 apk 下载地址 */
    private fun findApkAsset(json: JSONObject): String? {
        val arr = json.optJSONArray("assets") ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").lowercase()
            val url = o.optString("browser_download_url")
            if (name.endsWith(".apk") && url.startsWith("http")) return url
        }
        return null
    }

    private fun startDownload(url: String) {
        try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("YesPlayMusic 更新")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, "YesPlayMusic-latest.apk"
                )
            downloadId = dm.enqueue(request)
            registerReceiver()
            status.text = getString(R.string.update_download_started)
        } catch (e: Exception) {
            status.text = getString(R.string.update_download_failed)
        }
    }

    private fun registerReceiver() {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id != downloadId) return
                installDownloaded()
            }
        }
        receiver = r
        // ContextCompat 会在 API 26 以下自动使用两参数注册，避免旧系统找不到三参数方法
        ContextCompat.registerReceiver(
            this,
            r,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    private fun installDownloaded() {
        try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val uri: Uri = dm.getUriForDownloadedFile(downloadId)
                ?: throw IllegalStateException("no uri")
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            status.text = getString(R.string.update_download_failed)
        }
    }

    /** 版本号比较：去掉前缀 v，逐段比较数字 */
    private fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").removePrefix("V")
            .split(".")
            .map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val r = parts(remote)
        val l = parts(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    override fun onDestroy() {
        receiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) {}
        }
        receiver = null
        executor.shutdownNow()
        super.onDestroy()
    }
}
