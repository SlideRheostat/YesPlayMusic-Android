package com.litemusic.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.litemusic.Api
import com.litemusic.ApiException
import com.litemusic.Prefs
import com.litemusic.R
import java.io.File

/**
 * 扫码登录（已登录设备授权对方登录）：
 *
 * 本机必须已登录。拍摄「未登录设备」上显示的登录二维码，识别出 codekey 后按官方两步流程授权：
 * 1）扫码上报（type=1）：把对方二维码标记为「已扫码」，响应带回对方平台名，对方显示「请在手机上确认」；
 * 2）本机弹窗确认，用户点「确认登录」→ type=2 真正授权（对方轮询到 803 完成登录）；
 *    点「取消」→ type=3 拒绝本次授权。
 * 只做第 1 步的话对方会一直停在「请在手机上确认」，因此确认弹窗不能省。
 * 本机只负责授权，不会切换本机自己的账号。
 *
 * 流程：系统相机拍照 → ZXing 识别 → 提取 codekey → 扫码上报 → 本机确认 → 授权/拒绝。
 * 使用系统相机而非内嵌预览：不新增相机依赖、不申请相机权限，API 19 起可用。
 */
class ScanLoginActivity : AppCompatActivity() {

    companion object {
        private const val REQ_CAPTURE = 31
        /** 识别时把照片缩到这个边长以内，兼顾速度与识别率 */
        private const val DECODE_MAX_PX = 1_400

        fun launch(ctx: Context): Intent = Intent(ctx, ScanLoginActivity::class.java)
    }

    private lateinit var status: TextView
    private lateinit var loading: LoadingBar
    private lateinit var retry: MaterialButton

    private val handler = Handler(Looper.getMainLooper())
    private var photoFile: File? = null
    /** 已扫到的二维码：确认/取消时复用 */
    private var pendingKey: String = ""
    private var pendingTrace: String = ""
    private var confirmDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scan_login)

        status = findViewById(R.id.scan_status)
        loading = findViewById(R.id.scan_loading)
        retry = findViewById(R.id.btn_scan_retry)

        findViewById<View>(R.id.btn_scan_cancel).setOnClickListener { finish() }

        if (!Prefs.loggedIn) {
            showNeedLogin()
            return
        }
        retry.setOnClickListener { startCapture() }
        startCapture()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        confirmDialog?.dismiss()
        confirmDialog = null
        photoFile?.delete()
        photoFile = null
        super.onDestroy()
    }

    /** 未登录时不能授权他人：引导先登录本机账号 */
    private fun showNeedLogin() {
        loading.hide()
        status.text = getString(R.string.scan_need_login)
        retry.visibility = View.VISIBLE
        retry.text = getString(R.string.login)
        retry.setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }
    }

    // ---------- 拍照 ----------

    private fun startCapture() {
        retry.isEnabled = false
        val dir = File(cacheDir, "scan")
        if (!dir.exists() && !dir.mkdirs()) {
            showStatus(getString(R.string.scan_camera_missing), canRetry = true)
            retry.isEnabled = true
            return
        }
        val file = File(dir, "qr_${System.currentTimeMillis()}.jpg")
        photoFile?.delete()
        photoFile = file
        val uri = try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        } catch (e: Exception) {
            showStatus(getString(R.string.scan_camera_missing), canRetry = true)
            retry.isEnabled = true
            return
        }
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        showStatus(getString(R.string.scan_tip), canRetry = false)
        loading.show()
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_CAPTURE)
        } catch (e: Exception) {
            // 没有相机应用 / 被系统拦截
            fail(getString(R.string.scan_camera_missing))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        // 个别相机应用拍完仍返回 RESULT_CANCELED：只要照片已写入就继续识别
        val shot = photoFile
        val hasPhoto = shot != null && shot.isFile && shot.length() > 0L
        if (resultCode != Activity.RESULT_OK && !hasPhoto) {
            fail(getString(R.string.scan_capture_cancelled))
            return
        }
        decodeAsync(shot)
    }

    // ---------- 识别 ----------

    private fun decodeAsync(file: File?) {
        if (file == null || !file.isFile || file.length() == 0L) {
            fail(getString(R.string.scan_decode_failed))
            return
        }
        Thread {
            val text = runCatching { decodeQr(file) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (text.isNullOrEmpty()) {
                    fail(getString(R.string.scan_decode_failed))
                } else {
                    onQrContent(text)
                }
            }
        }.start()
    }

    /** 用 ZXing core 在照片里找二维码（不依赖相机模块） */
    private fun decodeQr(file: File): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= DECODE_MAX_PX) sample *= 2
        val bmp = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            },
        ) ?: return null
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) {
            bmp.recycle()
            return null
        }
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        bmp.recycle()
        val hints = HashMap<DecodeHintType, Any>().apply {
            put(DecodeHintType.TRY_HARDER, true)
            put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
        }
        val reader = MultiFormatReader().apply { setHints(hints) }
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, h, pixels)))).text
        } catch (e: Exception) {
            null
        } finally {
            reader.reset()
        }
    }

    // ---------- 授权确认 ----------

    private fun onQrContent(raw: String) {
        val key = extractKey(raw)
        if (key.isNullOrEmpty()) {
            fail(getString(R.string.scan_invalid_code))
            return
        }
        pendingKey = key
        pendingTrace = extractTraceId(raw)
        retry.isEnabled = false
        showStatus(getString(R.string.scan_processing), canRetry = false)
        loading.show()
        // 1) 扫码上报：对方二维码变成「已扫码待确认」，同时拿到对方平台名
        Api.qrAuthStep(pendingKey, pendingTrace, Api.QR_TYPE_SCAN) { r ->
            if (isFinishing || isDestroyed) return@qrAuthStep
            val e = r.exceptionOrNull()
            if (e != null) {
                fail(readableError(e))
                return@qrAuthStep
            }
            val json = r.getOrThrow()
            val code = json.optInt("code", 200)
            if (code == 200) askConfirm(json.optString("platform")) else failForCode(code)
        }
    }

    /** 2) 本机确认（官方在这一步弹授权页）：同意走 type=2 真正授权，取消走 type=3 */
    private fun askConfirm(platform: String) {
        loading.hide()
        showStatus(getString(R.string.scan_wait_confirm), canRetry = false)
        val device = platform.trim().ifEmpty { getString(R.string.scan_auth_unknown_device) }
        confirmDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.scan_auth_title)
            .setMessage(getString(R.string.scan_auth_message, device))
            .setCancelable(false)
            .setPositiveButton(R.string.scan_auth_ok) { _, _ -> authorize(Api.QR_TYPE_AGREE) }
            .setNegativeButton(R.string.scan_auth_cancel) { _, _ -> authorize(Api.QR_TYPE_REJECT) }
            .show()
            .also { ThemeAccent.applyDialog(it, this) }
    }

    private fun authorize(type: Int) {
        // 点任一按钮后弹窗自动消失，这里只清引用，避免 onDestroy 重复 dismiss
        confirmDialog = null
        loading.show()
        showStatus(getString(R.string.scan_processing), canRetry = false)
        Api.qrAuthStep(pendingKey, pendingTrace, type) { r ->
            if (isFinishing || isDestroyed) return@qrAuthStep
            val e = r.exceptionOrNull()
            if (e != null) {
                fail(readableError(e))
                return@qrAuthStep
            }
            val code = r.getOrThrow().optInt("code", 200)
            when {
                // 拒绝授权是用户的主动选择，服务端不管回什么状态都按「已取消」收尾
                type == Api.QR_TYPE_REJECT -> onRejected()
                code == 200 -> onConfirmSuccess()
                else -> failForCode(code)
            }
        }
    }

    /** 二维码过期 / 本机掉线 / 二维码不可用等统一处理 */
    private fun failForCode(code: Int) {
        when (code) {
            800 -> fail(getString(R.string.scan_expired))
            301 -> showNeedLogin()
            400 -> fail(getString(R.string.scan_invalid_code))
            else -> fail(getString(R.string.scan_confirm_failed, code.toString()))
        }
    }

    /** 用户点了「取消」：服务端拒绝本次授权，对方不会登录 */
    private fun onRejected() {
        loading.hide()
        pendingKey = ""
        pendingTrace = ""
        showStatus(getString(R.string.scan_auth_cancelled), canRetry = true)
        retry.isEnabled = true
    }

    /**
     * 二维码内容可能是 `https://music.163.com/login?codekey=xxx` 之类的链接，
     * 也可能只有一串 unikey；两种都兼容。
     */
    private fun extractKey(raw: String): String? {
        val text = raw.trim()
        Regex("[?&#]codekey=([A-Za-z0-9-]+)").find(text)?.let { return it.groupValues[1] }
        Regex("codekey/([A-Za-z0-9-]+)").find(text)?.let { return it.groupValues[1] }
        if (text.length in 32..512 && text.all { it.isLetterOrDigit() || it == '-' }) return text
        return null
    }

    /** 官方会把二维码里的 login_traceId 作为 clientTraceId 回传给确认接口；没有则为空 */
    private fun extractTraceId(raw: String): String =
        Regex("[?&#]login_traceId=([A-Za-z0-9-]+)").find(raw)?.groupValues?.get(1) ?: ""

    private fun onConfirmSuccess() {
        loading.hide()
        showStatus(getString(R.string.scan_confirm_success), canRetry = false)
        retry.visibility = View.GONE
        Toast.makeText(this, R.string.scan_confirm_success, Toast.LENGTH_SHORT).show()
        handler.postDelayed({ if (!isFinishing && !isDestroyed) finish() }, 900)
    }

    private fun fail(message: String) {
        loading.hide()
        showStatus(message, canRetry = true)
        retry.isEnabled = true
    }

    private fun showStatus(text: String, canRetry: Boolean) {
        status.text = text
        retry.visibility = if (canRetry) View.VISIBLE else View.GONE
    }

    private fun readableError(e: Throwable): String {
        val msg = e.message?.trim()
        if (msg.isNullOrEmpty() || msg.equals("null", true)) {
            return (e as? ApiException)?.code?.let { getString(R.string.scan_failed, it.toString()) }
                ?: getString(R.string.scan_failed, "-")
        }
        return getString(R.string.scan_failed, msg)
    }
}
