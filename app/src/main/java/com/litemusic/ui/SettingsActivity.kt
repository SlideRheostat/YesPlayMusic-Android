package com.litemusic.ui

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.litemusic.Api
import com.litemusic.App
import com.litemusic.AudioCache
import com.litemusic.ImageLoader
import com.litemusic.Prefs
import com.litemusic.R
import com.litemusic.player.PlayerService
import java.util.Locale

/** 设置页：账号、深色模式、音质、缓存歌曲上限、已缓存歌曲、播放页防熄屏 */
class SettingsActivity : AppCompatActivity() {

    private companion object {
        /** 默认主题色（“恢复默认”即写入该值） */
        const val DEFAULT_THEME_COLOR = "#FFB4A8"
    }

    private val levels = arrayOf("standard", "exhigh", "lossless")
    private val lyricSizes = intArrayOf(13, 15, 17, 19, 21)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }

        bindAccount()

        val themeValue = findViewById<TextView>(R.id.theme_value)
        themeValue.text = themeLabel(Prefs.themeMode)
        findViewById<View>(R.id.row_theme).setOnClickListener { showThemeDialog(themeValue) }

        val qualityValue = findViewById<TextView>(R.id.quality_value)
        qualityValue.text = qualityLabel(Prefs.level)
        findViewById<View>(R.id.row_quality).setOnClickListener { showQualityDialog(qualityValue) }

        val cacheValue = findViewById<TextView>(R.id.cache_value)
        cacheValue.text = cacheLabel()
        findViewById<View>(R.id.row_cache).setOnClickListener { showCacheDialog(cacheValue) }

        val lyricSizeValue = findViewById<TextView>(R.id.lyric_size_value)
        lyricSizeValue.text = lyricSizeLabel()
        findViewById<View>(R.id.row_lyric_size).setOnClickListener { showLyricSizeDialog(lyricSizeValue) }

        findViewById<View>(R.id.row_cached).setOnClickListener {
            startActivity(CachedSongsActivity.launch(this))
        }

        findViewById<View>(R.id.row_clear_cache).setOnClickListener { confirmClearCache() }

        val keepSwitch = findViewById<MaterialSwitch>(R.id.switch_keep_screen)
        keepSwitch.isChecked = Prefs.keepScreenOn
        findViewById<View>(R.id.row_keep_screen).setOnClickListener {
            Prefs.keepScreenOn = !Prefs.keepScreenOn
            keepSwitch.isChecked = Prefs.keepScreenOn
        }

        val fullscreenSwitch = findViewById<MaterialSwitch>(R.id.switch_fullscreen)
        fullscreenSwitch.isChecked = Prefs.playerFullscreen
        findViewById<View>(R.id.row_fullscreen).setOnClickListener {
            Prefs.playerFullscreen = !Prefs.playerFullscreen
            fullscreenSwitch.isChecked = Prefs.playerFullscreen
        }

        findViewById<View>(R.id.row_about).setOnClickListener {
            startActivity(android.content.Intent(this, AboutActivity::class.java))
        }

        val themeColorValue = findViewById<TextView>(R.id.theme_color_value)
        themeColorValue.text = themeColorLabel()
        findViewById<View>(R.id.row_theme_color).setOnClickListener {
            showThemeColorDialog(themeColorValue)
        }
    }

    /** 当前实际生效的主题色（深浅色模式各有一档默认色，这里显示实际值） */
    private fun themeColorLabel(): String = ThemeAccent.hex(this)

    /** 自定义主题色：输入 #RRGGBB，立即应用到当前页面；其他页面恢复时统一应用 */
    private fun showThemeColorDialog(valueView: TextView) {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val wasDefault = Prefs.themeColorHex.isEmpty() ||
            Prefs.themeColorHex.equals(DEFAULT_THEME_COLOR, ignoreCase = true)
        val originalHex = ThemeAccent.hex(this)
        val input = EditText(this).apply {
            setText(originalHex)
            hint = getString(R.string.theme_color_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setSelection(text.length)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.theme_color)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                var hex = input.text.toString().trim()
                if (hex.isEmpty()) hex = DEFAULT_THEME_COLOR
                if (!hex.startsWith("#")) hex = "#$hex"
                val valid = hex.length == 7 &&
                    hex.substring(1).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
                if (!valid) {
                    Toast.makeText(this, R.string.theme_color_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    val normalized = hex.uppercase()
                    // 原本使用默认色且未做修改：继续跟随深浅色模式，而不是固化成当前色
                    Prefs.themeColorHex =
                        if (wasDefault && normalized == originalHex) DEFAULT_THEME_COLOR
                        else normalized
                    valueView.text = themeColorLabel()
                    restartUi()
                }
            }
            .setNeutralButton(R.string.theme_color_reset) { _, _ ->
                Prefs.themeColorHex = DEFAULT_THEME_COLOR
                valueView.text = themeColorLabel()
                restartUi()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    /** 重建任务界面：避免恢复默认后旧的自定义着色残留 */
    private fun restartUi() {
        val i = android.content.Intent(this, MainActivity::class.java)
        i.addFlags(
            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
        )
        startActivity(i)
        finish()
    }

    override fun onResume() {
        super.onResume()
        // 播放过程中缓存会增长，返回设置页时刷新一次统计
        refreshCachedSummary()
    }

    /** 账号卡：登录后从“我的”页移入设置页顶部；未登录时保持“我的”页的登录引导 */
    private fun bindAccount() {
        val card = findViewById<View>(R.id.card_account)
        if (!Prefs.loggedIn) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        findViewById<TextView>(R.id.account_nickname).text =
            Prefs.nickname.ifEmpty { getString(R.string.user_default) }
        findViewById<TextView>(R.id.account_sub).text =
            getString(if (Prefs.vipType > 0) R.string.vip_member else R.string.logged_in)
        ImageLoader.load(findViewById<ImageView>(R.id.account_avatar), Prefs.avatar, 160)
        findViewById<View>(R.id.btn_logout).setOnClickListener {
            Api.logout {
                card.visibility = View.GONE
            }
        }
    }

    private fun refreshCachedSummary() {
        val value = findViewById<TextView>(R.id.cached_value)
        Thread {
            val (count, bytes) = AudioCache.summary()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                value.text = if (count == 0) "" else getString(
                    R.string.cached_songs_summary, count, formatSize(bytes)
                )
            }
        }.start()
    }

    /** 清除歌曲缓存：删除全部缓存文件，正在播放的歌曲保留，避免打断播放 */
    private fun confirmClearCache() {
        Thread {
            val (count, _) = AudioCache.summary()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (count == 0) {
                    Toast.makeText(this, R.string.clear_cache_empty, Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val dialog = MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.clear_cache)
                    .setMessage(R.string.clear_cache_confirm)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        AudioCache.clearAll(PlayerService.instance?.currentSong?.id) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                Toast.makeText(this, R.string.clear_cache_done, Toast.LENGTH_SHORT).show()
                                refreshCachedSummary()
                            }
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                // 对话框是独立窗口，不会经过页面着色，需单独注入自定义主题色
                ThemeAccent.applyDialog(dialog, this)
            }
        }.start()
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024) String.format(Locale.US, "%.1f GB", mb / 1024) else
            String.format(Locale.US, "%.0f MB", mb)
    }

    private fun themeLabel(mode: Int): String = getString(
        when (mode) {
            1 -> R.string.theme_light
            2 -> R.string.theme_dark
            else -> R.string.theme_system
        }
    )

    private fun qualityLabel(level: String): String = getString(
        when (level) {
            "exhigh" -> R.string.quality_high
            "lossless" -> R.string.quality_lossless
            else -> R.string.quality_low
        }
    )

    private fun cacheLabel(): String = "${Prefs.cacheMB} ${getString(R.string.cache_limit_unit)}"

    private fun lyricSizeLabel(): String = "${Prefs.lyricSize}sp"

    /** 歌词字号：保留快捷字号，同时允许手动输入 10–40 */
    private fun showLyricSizeDialog(valueView: TextView) {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(Prefs.lyricSize.toString())
            setSelection(text.length)
        }
        val quickLabel = TextView(this).apply {
            text = getString(R.string.lyric_size_quick)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(com.google.android.material.color.MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant
            ))
            setPadding(0, (10 * density).toInt(), 0, (4 * density).toInt())
        }
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for ((index, size) in lyricSizes.withIndex()) {
            val b = com.google.android.material.button.MaterialButton(
                this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = size.toString()
                // 保证两位数在窄屏也单行显示：关闭换行、去掉左右内边距
                isSingleLine = true
                maxLines = 1
                minWidth = 0
                minimumWidth = 0
                setPadding(0, paddingTop, 0, paddingBottom)
                gravity = android.view.Gravity.CENTER
                setOnClickListener {
                    input.setText(size.toString())
                    input.setSelection(input.text.length)
                }
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            if (index > 0) lp.marginStart = (6 * density).toInt()
            quickRow.addView(b, lp)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(quickLabel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(quickRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.lyric_size))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val v = input.text.toString().trim().toIntOrNull()
                if (v == null || v !in 10..40) {
                    Toast.makeText(this, R.string.lyric_size_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    Prefs.lyricSize = v
                    valueView.text = lyricSizeLabel()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    private fun showThemeDialog(valueView: TextView) {
        val labels = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark),
        )
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.theme_mode))
            .setSingleChoiceItems(labels, Prefs.themeMode) { dialog, which ->
                Prefs.themeMode = which
                valueView.text = themeLabel(which)
                dialog.dismiss()
                App.applyTheme()
            }
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    private fun showQualityDialog(valueView: TextView) {
        val labels = arrayOf(
            getString(R.string.quality_low),
            getString(R.string.quality_high),
            getString(R.string.quality_lossless),
        )
        val current = levels.indexOf(Prefs.level).coerceAtLeast(0)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.sound_quality))
            .setSingleChoiceItems(labels, current) { dialog, which ->
                val old = Prefs.level
                Prefs.level = levels[which]
                valueView.text = qualityLabel(Prefs.level)
                dialog.dismiss()
                // 当前已加载的歌曲不会中途换档，提示用户新音质从下一首开始
                if (old != levels[which] && PlayerService.instance?.currentSong != null) {
                    Toast.makeText(this, R.string.quality_next_track, Toast.LENGTH_SHORT).show()
                }
            }
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }

    private fun showCacheDialog(valueView: TextView) {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(Prefs.cacheMB.toString())
        }
        // 说明文字放在输入框下方，避免作为单行 hint 被截断
        val hint = TextView(this).apply {
            text = getString(R.string.cache_limit_hint)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(com.google.android.material.color.MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant
            ))
            setPadding(0, (8 * density).toInt(), 0, 0)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (pad / 2), pad, 0)
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(hint, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.cache_limit))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val v = input.text.toString().trim().toIntOrNull() ?: 0
                if (v <= 0) {
                    Toast.makeText(this, R.string.cache_limit_invalid, Toast.LENGTH_SHORT).show()
                } else {
                    Prefs.cacheMB = v
                    valueView.text = cacheLabel()
                    // 调小上限时保留正在播放的歌曲文件，避免播放中断
                    AudioCache.applyLimit(PlayerService.instance?.currentSong?.id)
                    refreshCachedSummary()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        ThemeAccent.applyDialog(dialog, this)
    }
}
