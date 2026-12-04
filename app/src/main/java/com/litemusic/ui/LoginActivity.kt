package com.litemusic.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.litemusic.Api
import com.litemusic.ApiClient
import com.litemusic.ApiException
import com.litemusic.R

/** 登录：网易云 App 扫码登录 / 手机号 + 验证码登录 */
class LoginActivity : AppCompatActivity() {

    private companion object {
        const val MODE_QR = 0
        const val MODE_PHONE = 1
    }

    private lateinit var qrImage: ImageView
    private lateinit var qrStatus: TextView
    private lateinit var qrContainer: View
    private lateinit var phoneContainer: View
    private lateinit var modeGroup: MaterialButtonToggleGroup
    private lateinit var phoneLayout: TextInputLayout
    private lateinit var phoneInput: TextInputEditText
    private lateinit var countryLayout: TextInputLayout
    private lateinit var countryInput: TextInputEditText
    private lateinit var codeLayout: TextInputLayout
    private lateinit var codeInput: TextInputEditText
    private lateinit var sendBtn: MaterialButton
    private lateinit var loginBtn: MaterialButton
    private lateinit var phoneStatus: TextView

    private var mode = MODE_QR
    private var qrKey: String = ""
    private val handler = Handler(Looper.getMainLooper())
    private var polling = false
    private var countdown = 0

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling || qrKey.isEmpty()) return
            Api.qrCheck(qrKey) { r ->
                if (isFinishing || !polling) return@qrCheck
                when (r.getOrNull()) {
                    801 -> qrStatus.text = getString(R.string.qr_waiting)
                    802 -> qrStatus.text = getString(R.string.qr_scanned)
                    803 -> {
                        Toast.makeText(this@LoginActivity, R.string.qr_success, Toast.LENGTH_SHORT).show()
                        afterLogin()
                    }
                    800 -> {
                        qrStatus.text = getString(R.string.qr_expired)
                        polling = false
                        qrImage.setOnClickListener { startQr() }
                    }
                    else -> qrStatus.text = getString(R.string.qr_waiting)
                }
                if (polling) handler.postDelayed(this, 2000)
            }
        }
    }

    private val countdownRunnable = object : Runnable {
        override fun run() {
            if (isFinishing) return
            if (countdown <= 0) {
                sendBtn.isEnabled = true
                sendBtn.text = getString(R.string.send_code)
                return
            }
            sendBtn.text = getString(R.string.resend_code, countdown)
            countdown--
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        // 预热会话：先拿到服务端下发的 NMTID，降低手机号登录/关注的风控概率
        ApiClient.warmSession()

        qrImage = findViewById(R.id.qr_image)
        qrStatus = findViewById(R.id.qr_status)
        qrContainer = findViewById(R.id.qr_container)
        phoneContainer = findViewById(R.id.phone_container)
        modeGroup = findViewById(R.id.login_mode_group)
        phoneLayout = findViewById(R.id.phone_layout)
        phoneInput = findViewById(R.id.phone_input)
        countryLayout = findViewById(R.id.country_layout)
        countryInput = findViewById(R.id.country_input)
        codeLayout = findViewById(R.id.code_layout)
        codeInput = findViewById(R.id.code_input)
        sendBtn = findViewById(R.id.btn_send_code)
        loginBtn = findViewById(R.id.btn_login)
        phoneStatus = findViewById(R.id.phone_status)

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        qrImage.setOnClickListener { if (mode == MODE_QR) startQr() }
        sendBtn.setOnClickListener { sendCode() }
        loginBtn.setOnClickListener { doPhoneLogin() }

        modeGroup.check(R.id.btn_mode_qr)
        modeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            setMode(if (checkedId == R.id.btn_mode_phone) MODE_PHONE else MODE_QR)
        }
        setMode(MODE_QR)
    }

    private fun setMode(newMode: Int) {
        mode = newMode
        val qr = newMode == MODE_QR
        qrContainer.visibility = if (qr) View.VISIBLE else View.GONE
        phoneContainer.visibility = if (qr) View.GONE else View.VISIBLE
        if (qr) {
            if (qrKey.isEmpty()) startQr() else startPolling()
        } else {
            stopPolling()
        }
    }

    override fun onStart() {
        super.onStart()
        // 从后台返回时恢复二维码轮询（onStop 会暂停轮询）
        if (mode == MODE_QR && qrKey.isNotEmpty()) startPolling()
    }

    override fun onStop() {
        stopPolling()
        super.onStop()
    }

    override fun onDestroy() {
        stopPolling()
        handler.removeCallbacks(countdownRunnable)
        super.onDestroy()
    }

    private fun startPolling() {
        polling = true
        handler.removeCallbacks(pollRunnable)
        handler.postDelayed(pollRunnable, 2000)
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(pollRunnable)
    }

    private fun startQr() {
        qrStatus.text = getString(R.string.loading)
        Api.qrKey { r ->
            if (isFinishing || isDestroyed) return@qrKey
            r.onSuccess { key ->
                if (key.isEmpty()) {
                    qrStatus.text = getString(R.string.error_network)
                    return@onSuccess
                }
                qrKey = key
                val content = "https://music.163.com/login?codekey=$key"
                qrImage.setImageBitmap(makeQr(content, 512))
                qrStatus.text = getString(R.string.qr_tip)
                startPolling()
            }.onFailure {
                qrStatus.text = errorMessage(it)
            }
        }
    }

    // ---------- 手机号验证码登录 ----------

    private fun country(): String =
        countryInput.text?.toString()?.trim().orEmpty().ifEmpty { "86" }

    private fun phone(): String = phoneInput.text?.toString()?.trim().orEmpty()

    private fun code(): String = codeInput.text?.toString()?.trim().orEmpty()

    private fun phoneValid(p: String, c: String): Boolean {
        if (p.isEmpty() || p.any { !it.isDigit() }) return false
        return if (c == "86") p.length == 11 else p.length in 5..15
    }

    private fun sendCode() {
        phoneLayout.error = null
        val p = phone()
        val c = country()
        if (!phoneValid(p, c)) {
            phoneLayout.error = getString(R.string.phone_invalid)
            return
        }
        sendBtn.isEnabled = false
        Api.sendSmsCode(p, c) { r ->
            if (isFinishing || isDestroyed) return@sendSmsCode
            if (r.isSuccess) {
                phoneStatus.text = getString(R.string.code_sent)
                startCountdown()
            } else {
                sendBtn.isEnabled = true
                val msg = errorMessage(r.exceptionOrNull())
                phoneStatus.text = msg
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startCountdown() {
        countdown = 60
        sendBtn.isEnabled = false
        handler.removeCallbacks(countdownRunnable)
        handler.post(countdownRunnable)
    }

    private fun doPhoneLogin() {
        phoneLayout.error = null
        codeLayout.error = null
        val p = phone()
        val c = country()
        val v = code()
        if (!phoneValid(p, c)) {
            phoneLayout.error = getString(R.string.phone_invalid)
            return
        }
        if (v.isEmpty()) {
            codeLayout.error = getString(R.string.code_invalid)
            return
        }
        loginBtn.isEnabled = false
        phoneStatus.text = ""
        Api.loginCellphone(p, v, c) { r ->
            if (isFinishing || isDestroyed) return@loginCellphone
            loginBtn.isEnabled = true
            if (r.isSuccess) {
                Toast.makeText(this, R.string.login_success, Toast.LENGTH_SHORT).show()
                afterLogin()
            } else {
                val msg = errorMessage(r.exceptionOrNull())
                phoneStatus.text = msg
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 过滤服务端 JSON null 文案；没有可读信息时带上错误码，便于定位 */
    private fun errorMessage(e: Throwable?): String {
        val code = (e as? ApiException)?.code
        val raw = e?.message?.trim()
        if (raw.isNullOrEmpty() || raw.equals("null", true) || raw.equals("undefined", true)) {
            return if (code != null) {
                getString(R.string.login_failed) + "($code)"
            } else {
                getString(R.string.login_failed)
            }
        }
        return raw
    }

    private fun makeQr(content: String, size: Int): Bitmap {
        val hints = hashMapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 1)
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        // 一次性写入整块像素，避免 512×512 次 setPixel 在低配设备上卡顿
        val pixels = IntArray(size * size)
        var i = 0
        for (y in 0 until size) {
            for (x in 0 until size) {
                pixels[i++] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.RGB_565)
    }

    private fun afterLogin() {
        LikedStore.refresh()
        setResult(RESULT_OK)
        finish()
    }
}
