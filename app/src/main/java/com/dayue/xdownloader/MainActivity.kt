package com.dayue.xdownloader

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.animation.ValueAnimator
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * X下载器 v2.1.0：粘贴/分享 X (Twitter) 公开帖子链接，解析并下载其中的视频/GIF。
 *
 * v2.0 新增：液态玻璃 UI（Compose + Kyant0 Backdrop，见 LiquidGlass.kt，
 * 失败回退普通 View UI）、下载/历史/设置三标签、批量链接队列、
 * 历史管理（删除/重新下载/复制）、画质记忆、剪贴板自动识别。
 *
 * 主解析走 X 官方 syndication 接口（见 [XSyndication]），失败时自动
 * 降级到内置 yt-dlp。只支持公开帖子，不登录、不使用 Cookie、不绕过权限。
 * 文件保存到系统相册 Movies/XDownloader。
 */
class MainActivity : ComponentActivity() {

    // ------------------------------------------------------------ models

    private data class Variant(
        val url: String,
        val bitrate: Int,
        val width: Int,
        val height: Int
    ) {
        val label: String
            get() {
                val res = if (width > 0 && height > 0) "${width}×$height" else null
                val rate = if (bitrate > 0) {
                    if (bitrate >= 1_000_000) "%.1fMbps".format(bitrate / 1_000_000.0)
                    else "${bitrate / 1000}kbps"
                } else null
                return listOfNotNull(res, rate).joinToString(" · ").ifEmpty { "MP4" }
            }
        val qualityTag: String
            get() = when {
                width > 0 && height > 0 -> "${width}x$height"
                bitrate > 0 -> "${bitrate / 1000}kbps"
                else -> "mp4"
            }
    }

    private class MediaItem(
        val type: String, // video | animated_gif
        val coverUrl: String?,
        val durationMs: Long,
        val variants: List<Variant>, // mp4 only, best first
        val quoted: Boolean
    ) {
        var checked: Boolean = true
        /** -1 = 最高 (variants[0]); otherwise index into variants. */
        var selectedChip: Int = -1
        fun chosen(): Variant =
            if (selectedChip < 0) variants.first() else variants[selectedChip]
    }

    private data class TweetInfo(
        val id: String,
        val name: String,
        val handle: String,
        val text: String,
        val media: List<MediaItem>
    )

    private class ParseException(message: String, val kind: Kind) : Exception(message) {
        enum class Kind { INVALID, PRIVATE, NO_MEDIA, NETWORK, FORBIDDEN }
    }

    /** One entry of the batch download queue. */
    private class QueueItem(val link: String) {
        var state: String = "等待中"
        var detail: String = ""
        var done: Boolean = false
        var failed: Boolean = false
    }

    // -------------------------------------------------------------- state

    private val executor = Executors.newSingleThreadExecutor()
    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var activeConnection: HttpURLConnection? = null
    @Volatile private var engineReady = false
    @Volatile private var engineFailed = false
    @Volatile private var busy = false
    private val processId = "xdownloader"
    private var currentTweet: TweetInfo? = null
    private var currentTweetId: String? = null
    private val queueItems = mutableListOf<QueueItem>()
    private var pendingClipboardText: String? = null
    private var clipboardCheckedOnce = false

    // Compose liquid-glass shell tab bridge (lazy: a Compose failure
    // can never block the View UI fallback).
    private val liquidTabState: androidx.compose.runtime.MutableIntState by lazy {
        androidx.compose.runtime.mutableIntStateOf(0)
    }
    @Volatile private var liquidShellActive = false
    private var currentTab = 0

    // -------------------------------------------------------------- views

    private lateinit var pages: List<ScrollView>
    private lateinit var fallbackNav: LinearLayout
    private val fallbackNavItems = mutableListOf<TextView>()
    private lateinit var urlInput: EditText
    private lateinit var parseButton: Button
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressGlow: View
    private var progressShimmer: ValueAnimator? = null
    private val queuePrevStates = mutableMapOf<Int, String>()
    private lateinit var cancelButton: Button
    private lateinit var clipboardBanner: LinearLayout
    private lateinit var clipboardBannerText: TextView
    private lateinit var queueCard: LinearLayout
    private lateinit var queueSummary: TextView
    private lateinit var queueBox: LinearLayout
    private lateinit var resultBox: LinearLayout
    private lateinit var coverImage: ImageView
    private lateinit var authorText: TextView
    private lateinit var tweetText: TextView
    private lateinit var mediaBox: LinearLayout
    private lateinit var downloadSelectedButton: Button
    private lateinit var downloadAllButton: Button
    private lateinit var historyBox: LinearLayout
    private lateinit var historyCountText: TextView
    private lateinit var glassStatusText: TextView
    private lateinit var engineStatusText: TextView
    private val settingHosts = mutableMapOf<String, LiquidToggleHostView>()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------ settings

    private fun settings(): SharedPreferences =
        getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun prefBool(key: String, def: Boolean): Boolean =
        settings().getBoolean(key, def)

    private fun setPrefBool(key: String, value: Boolean) {
        settings().edit().putBoolean(key, value).apply()
        settingHosts[key]?.setCheckedSilent(value)
    }

    private val clipboardAuto: Boolean get() = prefBool(KEY_CLIPBOARD, true)
    private val highestFirst: Boolean get() = prefBool(KEY_HIGHEST, true)
    private val rememberQuality: Boolean get() = prefBool(KEY_REMEMBER, true)
    private val batchAllMedia: Boolean get() = prefBool(KEY_BATCH_ALL, true)
    private val fallbackEnabled: Boolean get() = prefBool(KEY_FALLBACK, true)

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.statusBarColor = Color.parseColor("#F5F7FC")
            window.navigationBarColor = Color.parseColor("#F4F2FB")
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                    View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } catch (t: Throwable) { /* best effort */ }

        val root = buildUi()
        renderHistory()
        renderQueue()

        // v2.0 liquid glass shell: Compose + Kyant0 Backdrop hosts the
        // View pages; the floating bottom tabs refract page + labels.
        // Any setup failure falls back to the plain View UI below.
        var shellOk = false
        try {
            setContent {
                XLiquidShell(
                    content = root,
                    tabs = listOf("↓" to "下载", "◷" to "历史", "⚙" to "设置"),
                    selected = liquidTabState,
                    onSelect = { selectTab(it) }
                )
            }
            shellOk = true
            liquidShellActive = true
        } catch (t: Throwable) {
            shellOk = false
        }
        if (!shellOk) {
            try {
                (root.parent as? ViewGroup)?.removeView(root)
            } catch (t: Throwable) { /* ignore */ }
            fallbackNav.visibility = View.VISIBLE
            val statusH = resources.getIdentifier(
                "status_bar_height", "dimen", "android")
                .takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: dp(24)
            root.setPadding(0, statusH, 0, 0)
            root.setBackgroundColor(Color.parseColor("#F5F7FC"))
            setContentView(root)
        }
        glassStatusText.text =
            if (liquidShellActive)
                "液态玻璃：Kyant0 Backdrop 2.0.2 真折射（底栏药丸 + LiquidToggle 开关）"
            else
                "液态玻璃：Compose 壳启动失败，已回退普通界面（功能不受影响）"
        selectTab(0, animate = false)
        initEngine()
        handleIntent(intent, autoParse = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent, autoParse = true)
    }

    override fun onResume() {
        super.onResume()
        // Clipboard is only readable while focused; check shortly
        // after returning to the foreground.
        Handler(Looper.getMainLooper()).postDelayed({
            if (!isFinishing) checkClipboard()
        }, if (clipboardCheckedOnce) 350 else 700)
        clipboardCheckedOnce = true
    }

    private fun handleIntent(intent: Intent?, autoParse: Boolean) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }?.trim()
        if (!text.isNullOrEmpty()) {
            selectTab(0, animate = false)
            urlInput.setText(text)
            markClipboardHandled(text)
            if (autoParse) startParse()
        }
    }

    // ----------------------------------------------------------------- UI

    private fun buildUi(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Header: line-art 𝕏 badge + title (near-white, glassy).
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(6))
        }
        header.addView(TextView(this).apply {
            text = "𝕏"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
            gravity = Gravity.CENTER
            background = glassBg(16, 0.72f)
        }, LinearLayout.LayoutParams(dp(46), dp(46)))
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }
        titleBox.addView(TextView(this).apply {
            text = "X下载器"
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
        })
        titleBox.addView(TextView(this).apply {
            text = "v2.1 · 仅公开帖子 · 国内需代理/VPN"
            textSize = 12f
            setTextColor(MUTED)
        })
        header.addView(titleBox)
        root.addView(header, matchWrap())

        val downloadPage = pageScroll(buildDownloadPage())
        val historyPage = pageScroll(buildHistoryPage())
        val settingsPage = pageScroll(buildSettingsPage())
        pages = listOf(downloadPage, historyPage, settingsPage)
        val frame = FrameLayout(this)
        pages.forEach {
            frame.addView(it, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT))
        }
        root.addView(frame, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Fallback bottom bar (only shown if the Compose shell fails).
        fallbackNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.argb(235, 255, 255, 255))
            setPadding(dp(12), dp(6), dp(12), dp(10))
            visibility = View.GONE
        }
        listOf("↓  下载", "◷  历史", "⚙  设置").forEachIndexed { i, label ->
            val item = TextView(this).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { selectTab(i) }
            }
            fallbackNavItems += item
            fallbackNav.addView(item, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(fallbackNav, matchWrap())
        return root
    }

    private fun pageScroll(content: LinearLayout): ScrollView =
        ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }

    private fun pageBody(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Bottom padding clears the floating glass nav capsule.
        setPadding(dp(16), dp(10), dp(16), dp(112))
    }

    private fun selectTab(index: Int, animate: Boolean = true) {
        if (!::pages.isInitialized) return
        val dir = if (index >= currentTab) 1 else -1
        pages.forEachIndexed { i, page ->
            if (i == index) {
                page.visibility = View.VISIBLE
                if (animate && i != currentTab) {
                    page.translationX = dir * dp(64).toFloat()
                    page.scaleX = 0.97f; page.scaleY = 0.97f
                    page.animate().translationX(0f).scaleX(1f).scaleY(1f)
                        .setDuration(480)
                        .setInterpolator(OvershootInterpolator(1.15f))
                        .start()
                    staggerCards(page, dir)
                } else {
                    page.translationX = 0f; page.scaleX = 1f; page.scaleY = 1f
                }
            } else {
                page.visibility = View.GONE
            }
        }
        currentTab = index
        try {
            liquidTabState.intValue = index
        } catch (t: Throwable) { /* shell not up */ }
        fallbackNavItems.forEachIndexed { i, item ->
            val selected = i == index
            item.setTextColor(if (selected) Color.WHITE else INK)
            item.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            item.background = if (selected) roundedBg(INK, INK, 18) else null
        }
        if (index == 1) renderHistory()
    }

    /** v2.1.0: cards of the incoming page spring in staggered. */
    private fun staggerCards(page: ScrollView, dir: Int) {
        val body = page.getChildAt(0) as? LinearLayout ?: return
        for (i in 0 until body.childCount) {
            val card = body.getChildAt(i)
            if (card.visibility != View.VISIBLE) continue
            card.animate().cancel()
            card.alpha = 0f
            card.translationY = dp(30).toFloat()
            card.translationX = dir * dp(14).toFloat()
            card.animate().alpha(1f).translationY(0f).translationX(0f)
                .setStartDelay((i * 60).toLong())
                .setDuration(520)
                .setInterpolator(OvershootInterpolator(1.25f))
                .start()
        }
    }

    /** Elastic banner dismissal (v2.1.0). */
    private fun hideBannerAnimated() {
        if (clipboardBanner.visibility != View.VISIBLE) return
        clipboardBanner.animate().alpha(0f)
            .translationY(-dp(22).toFloat()).scaleX(0.94f).scaleY(0.94f)
            .setDuration(280)
            .withEndAction {
                clipboardBanner.visibility = View.GONE
                clipboardBanner.alpha = 1f
                clipboardBanner.translationY = 0f
                clipboardBanner.scaleX = 1f; clipboardBanner.scaleY = 1f
            }.start()
    }

    private fun buildDownloadPage(): LinearLayout {
        val body = pageBody()

        // Clipboard banner (shown when an X link is detected).
        clipboardBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg(20, 0.78f)
            setPadding(dp(16), dp(12), dp(16), dp(14))
            visibility = View.GONE
        }
        clipboardBannerText = TextView(this).apply {
            textSize = 14f
            setTextColor(INK)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        clipboardBanner.addView(clipboardBannerText, matchWrap())
        val bannerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        bannerRow.addView(pillButton("一键解析", primary = true).apply {
            setOnClickListener {
                val text = pendingClipboardText ?: return@setOnClickListener
                markClipboardHandled(text)
                hideBannerAnimated()
                urlInput.setText(text)
                startParse()
            }
        }, LinearLayout.LayoutParams(0, dp(44), 2f).apply { marginEnd = dp(10) })
        bannerRow.addView(pillButton("忽略", primary = false).apply {
            setOnClickListener {
                pendingClipboardText?.let { markClipboardHandled(it) }
                hideBannerAnimated()
            }
        }, LinearLayout.LayoutParams(0, dp(44), 1f))
        clipboardBanner.addView(bannerRow, matchWrap())
        body.addView(clipboardBanner, matchWrap(bottomMargin = 12))

        // Input card.
        val inputCard = glassCard()
        inputCard.addView(sectionTitle("帖子链接"), matchWrap())
        inputCard.addView(subText(
            "粘贴一条链接解析选画质；多行粘贴多条链接会进入批量队列逐个下载，失败自动跳过。"),
            matchWrap(topMargin = 4))
        urlInput = EditText(this).apply {
            hint = "https://x.com/NASA/status/…\n批量时每行一条链接"
            textSize = 15f
            setTextColor(INK)
            setHintTextColor(0xFF9AA3B2.toInt())
            setSingleLine(false)
            minLines = 2
            maxLines = 6
            gravity = Gravity.TOP
            background = roundedBg(Color.argb(150, 255, 255, 255),
                Color.argb(90, 20, 24, 36), 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = updateParseButtonLabel()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        inputCard.addView(urlInput, matchWrap(topMargin = 12))
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        inputRow.addView(pillButton("粘贴", primary = false).apply {
            setOnClickListener { pasteFromClipboard() }
        }, LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(10) })
        parseButton = pillButton("解析", primary = true).apply {
            setOnClickListener { startParse() }
        }
        inputRow.addView(parseButton, LinearLayout.LayoutParams(0, dp(50), 2f))
        inputCard.addView(inputRow, matchWrap())
        statusText = TextView(this).apply {
            text = "粘贴链接后点「解析」，也可以从 X App 分享到这里。"
            setTextColor(0xFF3D4657.toInt())
            textSize = 14f
            setPadding(0, dp(14), 0, 0)
        }
        inputCard.addView(statusText, matchWrap())
        progressBar = ProgressBar(this, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            progressTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList =
                ColorStateList.valueOf(Color.argb(50, 20, 24, 36))
        }
        progressGlow = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x000088FF, 0xAAFFFFFF.toInt(), 0x000088FF))
            visibility = View.GONE
        }
        val progressFrame = FrameLayout(this)
        progressFrame.addView(progressBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        progressFrame.addView(progressGlow, FrameLayout.LayoutParams(
            dp(72), dp(6)).apply { gravity = Gravity.CENTER_VERTICAL })
        inputCard.addView(progressFrame, matchWrap(topMargin = 10))
        cancelButton = pillButton("取消队列 / 下载", primary = false).apply {
            visibility = View.GONE
            setOnClickListener { cancelCurrent() }
        }
        inputCard.addView(cancelButton, matchWrap(topMargin = 12))
        body.addView(inputCard, matchWrap())

        // Batch queue card.
        queueCard = glassCard().apply { visibility = View.GONE }
        val queueHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        queueHeader.addView(sectionTitle("下载队列"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        queueHeader.addView(TextView(this).apply {
            text = "清除已完成"
            textSize = 13f
            setTextColor(MUTED)
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener {
                if (busy) { toast("队列运行中，先取消再清除"); return@setOnClickListener }
                queueItems.removeAll { it.done || it.failed }
                renderQueue()
            }
        })
        queueCard.addView(queueHeader, matchWrap())
        queueSummary = subText("")
        queueCard.addView(queueSummary, matchWrap(topMargin = 4))
        queueBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        queueCard.addView(queueBox, matchWrap(topMargin = 6))
        body.addView(queueCard, matchWrap(topMargin = 14))

        // Parse result card.
        resultBox = glassCard().apply { visibility = View.GONE }
        coverImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFFE8ECF5.toInt())
            visibility = View.GONE
        }
        resultBox.addView(coverImage, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        authorText = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
            setPadding(0, dp(12), 0, 0)
        }
        resultBox.addView(authorText, matchWrap())
        tweetText = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFF3D4657.toInt())
            maxLines = 6
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        resultBox.addView(tweetText, matchWrap())
        mediaBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        resultBox.addView(mediaBox, matchWrap(topMargin = 8))
        val dlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        downloadSelectedButton = pillButton("下载选中", primary = true).apply {
            setOnClickListener { startDownload(selectedOnly = true) }
        }
        downloadAllButton = pillButton("下载全部", primary = false).apply {
            setOnClickListener { startDownload(selectedOnly = false) }
        }
        dlRow.addView(downloadSelectedButton,
            LinearLayout.LayoutParams(0, dp(50), 1f).apply { marginEnd = dp(10) })
        dlRow.addView(downloadAllButton, LinearLayout.LayoutParams(0, dp(50), 1f))
        resultBox.addView(dlRow, matchWrap())
        resultBox.addView(subText(
            "GIF 在 X 上实际是 MP4，保存为 .mp4。文件保存到相册 Movies/XDownloader。选过的画质会被记住。"),
            matchWrap(topMargin = 8))
        body.addView(resultBox, matchWrap(topMargin = 14))
        return body
    }

    private fun buildHistoryPage(): LinearLayout {
        val body = pageBody()
        val card = glassCard()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(sectionTitle("下载历史"),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(this).apply {
            text = "清空全部"
            textSize = 14f
            setTextColor(MUTED)
            setPadding(dp(12), dp(6), dp(2), dp(6))
            setOnClickListener { confirmClearHistory() }
        })
        card.addView(header, matchWrap())
        historyCountText = subText("")
        card.addView(historyCountText, matchWrap(topMargin = 4))
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(historyBox, matchWrap(topMargin = 6))
        body.addView(card, matchWrap())
        return body
    }

    private fun buildSettingsPage(): LinearLayout {
        val body = pageBody()
        val card = glassCard()
        card.addView(sectionTitle("设置"), matchWrap())
        card.addView(toggleRow(KEY_CLIPBOARD, "剪贴板自动识别",
            "打开或回到前台时检测剪贴板里的 X 链接，提示一键解析", true),
            matchWrap(topMargin = 8))
        card.addView(toggleRow(KEY_HIGHEST, "最高画质优先",
            "解析和批量下载默认选最高画质档位", true), matchWrap())
        card.addView(toggleRow(KEY_REMEMBER, "记住画质选择",
            "记住上次选的分辨率档位，下次自动选中最接近的一档", true), matchWrap())
        card.addView(toggleRow(KEY_BATCH_ALL, "批量下载全部媒体",
            "批量队列里下载帖子（含引用帖子）的全部视频/GIF；关掉则每条只下第一个", true),
            matchWrap())
        card.addView(toggleRow(KEY_FALLBACK, "备用引擎自动降级",
            "主解析失败时自动用内置 yt-dlp 重试（仅公开帖子）", true), matchWrap())
        body.addView(card, matchWrap())

        val about = glassCard()
        about.addView(sectionTitle("关于"), matchWrap())
        glassStatusText = subText("")
        about.addView(glassStatusText, matchWrap(topMargin = 8))
        engineStatusText = subText("备用引擎：初始化中…")
        about.addView(engineStatusText, matchWrap(topMargin = 6))
        about.addView(subText(
            "版本 2.1.0（versionCode 4）· 包名 com.dayue.xdownloader\n" +
                "仅支持公开帖子，不登录、不使用 Cookie。\n" +
                "保存位置：相册 Movies/XDownloader。国内使用需代理/VPN（走系统网络）。"),
            matchWrap(topMargin = 6))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        row.addView(pillButton("清空下载历史", primary = false).apply {
            setOnClickListener { confirmClearHistory() }
        }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) })
        row.addView(pillButton("清除画质记忆", primary = false).apply {
            setOnClickListener {
                settings().edit().remove(KEY_QUALITY_HEIGHT).apply()
                setPrefBool(KEY_HIGHEST, true)
                toast("画质记忆已清除，恢复最高画质优先")
            }
        }, LinearLayout.LayoutParams(0, dp(46), 1f))
        about.addView(row, matchWrap())
        body.addView(about, matchWrap(topMargin = 14))
        return body
    }

    private fun toggleRow(key: String, title: String, desc: String, def: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
        })
        texts.addView(subText(desc), matchWrap(topMargin = 2))
        row.addView(texts, LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val host = LiquidToggleHostView(this).apply {
            setCheckedSilent(prefBool(key, def))
            onCheckedChange = { checked ->
                settings().edit().putBoolean(key, checked).apply()
                if (key == KEY_CLIPBOARD && !checked) {
                    clipboardBanner.visibility = View.GONE
                }
            }
        }
        settingHosts[key] = host
        row.addView(host)
        return row
    }

    // ---------------------------------------------------------- UI helpers

    private fun matchWrap(topMargin: Int = 0, bottomMargin: Int = 0):
        LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            this.topMargin = dp(topMargin)
            this.bottomMargin = dp(bottomMargin)
        }

    /**
     * v2.1.0 glass: diagonal flowing gradient fill, bright
     * specular top rim, cyan/pink dispersion edge strokes,
     * over the colour glow behind the page.
     */
    private fun glassBg(radiusDp: Int, alpha: Float): Drawable {
        val a = (alpha * 255).toInt()
        val fill = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(
                Color.argb(a, 255, 255, 255),
                Color.argb((a * 0.82f).toInt(), 238, 244, 255),
                Color.argb((a * 0.9f).toInt(), 255, 240, 248)
            )).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
        }
        fun rim(stroke: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), stroke)
        }
        val specular = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.argb(150, 255, 255, 255), Color.TRANSPARENT)
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
        }
        val layers = LayerDrawable(arrayOf(
            fill,
            rim(Color.argb(90, 34, 211, 238)),   // cyan dispersion
            rim(Color.argb(90, 255, 122, 198)),  // pink dispersion
            rim(Color.argb(220, 255, 255, 255)), // bright rim
            specular
        ))
        // offset dispersion rims to opposite edges
        layers.setLayerInset(1, dp(1), 0, 0, 0)
        layers.setLayerInset(2, 0, 0, dp(1), 0)
        layers.setLayerInset(4, 0, 0, 0, dp(26))
        return layers
    }

    private fun glassCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = glassBg(22, 0.66f)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        elevation = dp(3).toFloat()
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(INK)
    }

    private fun subText(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(MUTED)
    }

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun pillButton(text: String, primary: Boolean): Button =
        Button(this).apply {
            this.text = text
            textSize = 15f
            isAllCaps = false
            stateListAnimator = null
            if (primary) {
                setTextColor(Color.WHITE)
                background = roundedBg(INK, INK, 16)
            } else {
                setTextColor(INK)
                background = glassBg(16, 0.72f)
            }
            pressAnim(this)
        }

    /** Springy press squash; never consumes the click. */
    private fun pressAnim(view: View) {
        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(0.94f).scaleY(0.90f)
                        .setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(420)
                        .setInterpolator(OvershootInterpolator(2.9f)).start()
            }
            false
        }
    }

    private fun setStatus(msg: String) {
        statusText.text = msg
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun updateParseButtonLabel() {
        if (!::parseButton.isInitialized || !::urlInput.isInitialized) return
        val n = extractLinks(urlInput.text.toString()).size
        parseButton.text = if (n > 1) "批量下载（$n 条）" else "解析"
    }

    private fun setBusy(b: Boolean, showCancel: Boolean = false) {
        busy = b
        parseButton.isEnabled = !b
        downloadSelectedButton.isEnabled = !b
        downloadAllButton.isEnabled = !b
        cancelButton.visibility = if (b && showCancel) View.VISIBLE else View.GONE
        if (b) startProgressShimmer() else {
            progressBar.visibility = View.GONE
            stopProgressShimmer()
            val msg = statusText.text.toString()
            when {
                msg.contains("失败") && !msg.contains("完成") ->
                    shakeView(statusText)
                msg.contains("完成") || msg.contains("已保存") ||
                    msg.contains("解析成功") -> bounceView(statusText)
            }
        }
    }

    /** v2.1.0 flowing highlight sweeping the progress bar. */
    private fun startProgressShimmer() {
        if (!::progressGlow.isInitialized) return
        progressGlow.visibility = View.VISIBLE
        if (progressShimmer?.isRunning == true) return
        progressShimmer = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                progressGlow.visibility =
                    if (progressBar.visibility == View.VISIBLE) View.VISIBLE else View.GONE
                val parent = progressGlow.parent as? View ?: return@addUpdateListener
                val travel = (parent.width - progressGlow.width).coerceAtLeast(0)
                progressGlow.translationX = travel * (anim.animatedValue as Float)
                progressGlow.alpha = 0.35f + 0.65f *
                    kotlin.math.sin((anim.animatedValue as Float) * Math.PI).toFloat()
            }
            start()
        }
    }

    private fun stopProgressShimmer() {
        progressShimmer?.cancel(); progressShimmer = null
        if (::progressGlow.isInitialized) progressGlow.visibility = View.GONE
    }

    private fun bounceView(v: View) {
        v.animate().cancel()
        v.scaleX = 0.92f; v.scaleY = 0.92f
        v.animate().scaleX(1f).scaleY(1f).setDuration(520)
            .setInterpolator(OvershootInterpolator(2.6f)).start()
    }

    private fun shakeView(v: View) {
        v.animate().cancel()
        val d = dp(7).toFloat()
        v.animate().translationX(d).setDuration(55).withEndAction {
            v.animate().translationX(-d).setDuration(70).withEndAction {
                v.animate().translationX(d * 0.6f).setDuration(60).withEndAction {
                    v.animate().translationX(0f).setDuration(160)
                        .setInterpolator(OvershootInterpolator(2f)).start()
                }.start()
            }.start()
        }.start()
    }

    /** Smooth progress instead of jumpy steps (v2.1.0). */
    private fun setProgressSmooth(pct: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            progressBar.setProgress(pct.coerceIn(0, 100), true)
        } else progressBar.progress = pct.coerceIn(0, 100)
    }

    // ---------------------------------------------------------- clipboard

    private fun clipboardText(): String? {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0)
                clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
            else null
        } catch (t: Throwable) {
            null
        }
    }

    private fun pasteFromClipboard() {
        val text = clipboardText()
        if (text.isNullOrBlank()) {
            toast("剪贴板是空的")
        } else {
            markClipboardHandled(text)
            clipboardBanner.visibility = View.GONE
            urlInput.setText(text)
            startParse()
        }
    }

    private fun markClipboardHandled(text: String) {
        settings().edit().putInt(KEY_LAST_CLIP, text.hashCode()).apply()
    }

    private fun checkClipboard() {
        if (!clipboardAuto || busy) return
        if (!::clipboardBanner.isInitialized) return
        val text = clipboardText() ?: return
        if (text.isEmpty() || !looksLikeXLink(text)) return
        if (text.hashCode() == settings().getInt(KEY_LAST_CLIP, 0)) return
        if (text == urlInput.text.toString().trim()) return
        pendingClipboardText = text
        val links = extractLinks(text)
        clipboardBannerText.text =
            if (links.size > 1) "检测到剪贴板里有 ${links.size} 条 X 链接，要批量下载吗？"
            else "检测到剪贴板里的 X 链接：${links.firstOrNull() ?: text}"
        if (clipboardBanner.visibility != View.VISIBLE) {
            clipboardBanner.visibility = View.VISIBLE
            clipboardBanner.alpha = 0f
            clipboardBanner.translationY = -dp(30).toFloat()
            clipboardBanner.scaleX = 0.92f; clipboardBanner.scaleY = 0.92f
            clipboardBanner.animate().alpha(1f).translationY(0f)
                .scaleX(1f).scaleY(1f)
                .setDuration(560)
                .setInterpolator(OvershootInterpolator(1.9f)).start()
        }
    }

    private fun looksLikeXLink(text: String): Boolean {
        val t = text.lowercase(Locale.ROOT)
        return t.contains("x.com/") || t.contains("twitter.com/") ||
            t.contains("t.co/")
    }

    /**
     * All post links in [input]: every http(s) URL (share text may wrap
     * them), de-duplicated in order; bare numeric ids per line count too.
     */
    private fun extractLinks(input: String): List<String> {
        val out = LinkedHashSet<String>()
        Regex("""https?://[^\s<>"'，。；、）】]+""").findAll(input).forEach { m ->
            out += m.value.trimEnd(')', ']', '}', '.', ',', '。', '，')
        }
        if (out.isEmpty()) {
            input.lines().map { it.trim() }
                .filter { it.matches(Regex("""\d{5,}""")) }
                .forEach { out += it }
        }
        return out.toList()
    }

    // ------------------------------------------------------------- engine

    /** yt-dlp fallback engine; init in background so parsing isn't blocked. */
    private fun initEngine() {
        Thread {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
                runOnUiThread {
                    engineStatusText.text = "备用引擎：yt-dlp 已就绪"
                }
            } catch (e: Exception) {
                engineFailed = true
                runOnUiThread {
                    engineStatusText.text = "备用引擎：初始化失败（主解析不受影响）"
                }
            }
        }.start()
    }

    // -------------------------------------------------------------- parse

    private fun startParse() {
        if (busy) return
        val input = urlInput.text.toString().trim()
        if (input.isEmpty()) {
            toast("先粘贴 X 帖子链接")
            return
        }
        val links = extractLinks(input)
        if (links.size > 1) {
            startBatch(links)
            return
        }
        cancelRequested.set(false)
        setBusy(true)
        resultBox.visibility = View.GONE
        currentTweet = null
        setStatus("正在解析…")
        executor.execute {
            try {
                val id = extractTweetId(input)
                    ?: throw ParseException("链接无效：没找到帖子 ID，请确认是 X 帖子链接",
                        ParseException.Kind.INVALID)
                currentTweetId = id
                val tweet = fetchTweet(id)
                if (tweet.media.isEmpty()) {
                    runOnUiThread { showTweet(tweet) }
                    throw ParseException("该帖子没有视频", ParseException.Kind.NO_MEDIA)
                }
                runOnUiThread {
                    showTweet(tweet)
                    setStatus("解析成功：共 ${tweet.media.size} 个视频/GIF，选好画质点下载。")
                    setBusy(false)
                }
            } catch (e: ParseException) {
                when {
                    e.kind == ParseException.Kind.INVALID ||
                        e.kind == ParseException.Kind.PRIVATE || !fallbackEnabled ->
                        runOnUiThread {
                            setStatus(e.message ?: "解析失败")
                            setBusy(false)
                        }
                    else -> {
                        runOnUiThread { setStatus("解析失败，正在尝试备用引擎…") }
                        fallbackDownloadSingle(e)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setStatus("解析失败：${e.message ?: e.javaClass.simpleName}")
                    setBusy(false)
                }
            }
        }
    }

    /**
     * Extract the numeric status id from shared text / URL / bare id.
     * t.co short links are resolved by following the redirect manually.
     */
    private fun extractTweetId(input: String): String? {
        Regex("""(?:status|statuses)/(\d+)""").find(input)?.let { return it.groupValues[1] }
        if (input.trim().matches(Regex("""\d{5,}"""))) return input.trim()
        val url = Regex("""https?://\S+""").find(input)?.value?.trimEnd(')', ']', '。', '，')
            ?: return null
        var current = url
        repeat(5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", UA)
            }
            activeConnection = conn
            try {
                val code = conn.responseCode
                val location = conn.getHeaderField("Location")
                if (code in 300..399 && !location.isNullOrEmpty()) {
                    Regex("""(?:status|statuses)/(\d+)""").find(location)
                        ?.let { return it.groupValues[1] }
                    current = if (location.startsWith("http")) location
                              else URL(URL(current), location).toString()
                } else {
                    return null
                }
            } catch (e: Exception) {
                if (cancelRequested.get()) throw CanceledSignal()
                throw ParseException("网络失败：无法打开短链接（国内需开代理/VPN，App 走系统网络）",
                    ParseException.Kind.NETWORK)
            } finally {
                conn.disconnect()
                activeConnection = null
            }
        }
        return null
    }

    /** Primary parse: X syndication API. Throws ParseException on failure. */
    private fun fetchTweet(id: String): TweetInfo {
        val conn = (URL(XSyndication.buildUrl(id)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("Origin", "https://platform.twitter.com")
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "application/json")
        }
        activeConnection = conn
        try {
            val code = conn.responseCode
            val body = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
            } catch (e: Exception) {
                ""
            }
            when {
                code == 403 -> throw ParseException("解析被拒绝（403）",
                    ParseException.Kind.FORBIDDEN)
                code == 404 || body.trimStart().startsWith("<") ->
                    throw ParseException("私密账号或帖子已删除，无法下载（仅支持公开帖子）",
                        ParseException.Kind.PRIVATE)
                code !in 200..299 -> throw ParseException("网络失败（HTTP $code）",
                    ParseException.Kind.NETWORK)
            }
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                throw ParseException("私密账号或帖子已删除，无法下载（仅支持公开帖子）",
                    ParseException.Kind.PRIVATE)
            }
            val typename = json.optString("__typename")
            val user = json.optJSONObject("user")
            if (typename.contains("Tombstone", ignoreCase = true) || user == null) {
                throw ParseException("私密账号或帖子已删除，无法下载（仅支持公开帖子）",
                    ParseException.Kind.PRIVATE)
            }
            val media = mutableListOf<MediaItem>()
            media += parseMediaDetails(json.optJSONArray("mediaDetails"), quoted = false)
            json.optJSONObject("quoted_tweet")?.let { quoted ->
                media += parseMediaDetails(quoted.optJSONArray("mediaDetails"), quoted = true)
            }
            return TweetInfo(
                id = json.optString("id_str", id),
                name = user.optString("name"),
                handle = user.optString("screen_name"),
                text = json.optString("text"),
                media = media
            )
        } catch (e: ParseException) {
            throw e
        } catch (e: Exception) {
            if (cancelRequested.get()) throw CanceledSignal()
            throw ParseException("网络失败：${e.message ?: "连接超时"}（国内需开代理/VPN，App 走系统网络）",
                ParseException.Kind.NETWORK)
        } finally {
            conn.disconnect()
            activeConnection = null
        }
    }

    private fun parseMediaDetails(arr: JSONArray?, quoted: Boolean): List<MediaItem> {
        if (arr == null) return emptyList()
        val out = mutableListOf<MediaItem>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val type = m.optString("type")
            if (type != "video" && type != "animated_gif") continue
            val info = m.optJSONObject("video_info") ?: continue
            val variantsArr = info.optJSONArray("variants") ?: continue
            val variants = mutableListOf<Variant>()
            for (j in 0 until variantsArr.length()) {
                val v = variantsArr.optJSONObject(j) ?: continue
                if (v.optString("content_type") != "video/mp4") continue
                val url = v.optString("url")
                if (url.isEmpty()) continue
                val res = Regex("""/(\d+)x(\d+)/""").find(url)
                variants += Variant(
                    url = url,
                    bitrate = v.optInt("bitrate", 0),
                    width = res?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                    height = res?.groupValues?.get(2)?.toIntOrNull() ?: 0
                )
            }
            if (variants.isEmpty()) continue
            variants.sortByDescending { it.bitrate }
            out += MediaItem(
                type = type,
                coverUrl = m.optString("media_url_https").ifEmpty { null },
                durationMs = info.optLong("duration_millis", 0),
                variants = variants,
                quoted = quoted
            )
        }
        return out
    }

    // ------------------------------------------------------- quality memory

    /** Apply 最高画质优先 / 记住画质选择 to a freshly parsed media item. */
    private fun applyQualityMemory(item: MediaItem) {
        item.selectedChip = preferredChipIndex(item)
    }

    /** -1 = 最高；otherwise the variant closest to the remembered height. */
    private fun preferredChipIndex(item: MediaItem): Int {
        if (highestFirst || !rememberQuality) return -1
        val savedHeight = settings().getInt(KEY_QUALITY_HEIGHT, 0)
        if (savedHeight <= 0) return -1
        var best = -1
        var bestDiff = Int.MAX_VALUE
        item.variants.forEachIndexed { i, v ->
            if (v.height > 0) {
                val diff = kotlin.math.abs(v.height - savedHeight)
                if (diff < bestDiff) {
                    bestDiff = diff
                    best = i
                }
            }
        }
        return best
    }

    private fun preferredVariant(item: MediaItem): Variant {
        val idx = preferredChipIndex(item)
        return if (idx < 0) item.variants.first() else item.variants[idx]
    }

    /** User picked a quality chip: remember it and keep settings in sync. */
    private fun onQualityChipPicked(item: MediaItem, chipIndex: Int) {
        item.selectedChip = chipIndex - 1
        if (chipIndex == 0) {
            setPrefBool(KEY_HIGHEST, true)
            if (rememberQuality) {
                settings().edit().putInt(KEY_QUALITY_HEIGHT, 0).apply()
            }
        } else if (rememberQuality) {
            val v = item.variants[chipIndex - 1]
            if (v.height > 0) {
                settings().edit().putInt(KEY_QUALITY_HEIGHT, v.height).apply()
            }
            setPrefBool(KEY_HIGHEST, false)
        }
    }

    // ------------------------------------------------------ result render

    private fun showTweet(tweet: TweetInfo) {
        currentTweet = tweet
        tweet.media.forEach { applyQualityMemory(it) }
        val wasHidden = resultBox.visibility != View.VISIBLE
        resultBox.visibility = View.VISIBLE
        if (wasHidden) {
            resultBox.alpha = 0f
            resultBox.translationY = dp(26).toFloat()
            resultBox.animate().alpha(1f).translationY(0f)
                .setDuration(460)
                .setInterpolator(OvershootInterpolator(1.1f)).start()
        }
        authorText.text = if (tweet.name.isNotEmpty())
            "${tweet.name}  @${tweet.handle}" else "@${tweet.handle}"
        tweetText.text = tweet.text
        tweetText.visibility = if (tweet.text.isEmpty()) View.GONE else View.VISIBLE

        mediaBox.removeAllViews()
        tweet.media.forEachIndexed { index, item ->
            val row = mediaRow(index, item)
            pressAnim(row)
            mediaBox.addView(row, matchWrap(topMargin = 10))
            row.alpha = 0f; row.translationY = dp(24).toFloat()
            row.animate().alpha(1f).translationY(0f)
                .setStartDelay((index * 70).toLong()).setDuration(500)
                .setInterpolator(OvershootInterpolator(1.3f)).start()
        }
        loadCover(tweet.media.firstOrNull()?.coverUrl)
    }

    private fun mediaRow(index: Int, item: MediaItem): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassBg(16, 0.55f)
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val check = CheckBox(this).apply {
            isChecked = item.checked
            buttonTintList = ColorStateList.valueOf(ACCENT)
            setOnCheckedChangeListener { _, isChecked -> item.checked = isChecked }
        }
        titleRow.addView(check)
        val kind = if (item.type == "animated_gif") "GIF" else "视频"
        val dur = if (item.durationMs > 0) " · " + formatDuration(item.durationMs) else ""
        val quotedTag = if (item.quoted) "（引用帖子）" else ""
        titleRow.addView(TextView(this).apply {
            text = "$kind ${index + 1}$dur$quotedTag"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
        })
        box.addView(titleRow)

        // Quality chips: 最高 + each mp4 variant (best first).
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = mutableListOf<TextView>()
        fun refreshChips() {
            chips.forEachIndexed { ci, chip ->
                val selected = (ci - 1) == item.selectedChip
                chip.setTextColor(if (selected) Color.WHITE else INK)
                chip.typeface =
                    if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                chip.background = if (selected) roundedBg(INK, INK, 16)
                    else glassBg(16, 0.7f)
            }
        }
        val labels = listOf("最高") + item.variants.map { it.label }
        labels.forEachIndexed { ci, label ->
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(dp(12), dp(7), dp(12), dp(7))
                setOnClickListener {
                    onQualityChipPicked(item, ci)
                    refreshChips()
                    animate().scaleX(1.08f).scaleY(1.08f).setDuration(110)
                        .withEndAction {
                            animate().scaleX(1f).scaleY(1f).setDuration(300)
                                .setInterpolator(OvershootInterpolator(2.4f)).start()
                        }.start()
                }
            }
            chips += chip
            chipRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) })
        }
        refreshChips()
        box.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }, matchWrap(topMargin = 8))
        return box
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        return "%d:%02d".format(totalSec / 60, totalSec % 60)
    }

    private fun loadCover(url: String?) {
        if (url.isNullOrEmpty()) {
            coverImage.visibility = View.GONE
            return
        }
        coverImage.visibility = View.VISIBLE
        coverImage.setImageBitmap(null)
        Thread {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", UA)
                }
                val bytes = conn.inputStream.readBytes()
                conn.disconnect()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 720) sample *= 2
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample })
                if (bmp != null) runOnUiThread { coverImage.setImageBitmap(bmp) }
            } catch (e: Exception) {
                // Cover is decorative; ignore failures.
            }
        }.start()
    }

    // ----------------------------------------------------------- download

    private fun startDownload(selectedOnly: Boolean) {
        if (busy) return
        val tweet = currentTweet ?: return
        val items = tweet.media.withIndex()
            .filter { !selectedOnly || it.value.checked }
        if (items.isEmpty()) {
            toast("先勾选要下载的视频")
            return
        }
        cancelRequested.set(false)
        setBusy(true, showCancel = true)
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        executor.execute {
            var done = 0
            var failed = 0
            for ((index, item) in items) {
                if (cancelRequested.get()) break
                val variant = item.chosen()
                val fileName = sanitizeFileName(
                    "@${tweet.handle}_${tweet.id}_${index + 1}_${variant.qualityTag}.mp4")
                try {
                    val tmp = File(tempDir(), fileName)
                    downloadDirect(variant.url, tmp, index + 1, items.size)
                    val where = publishToGallery(tmp, fileName)
                    addHistory(tweet.handle, tweet.id, fileName, variant.label)
                    done++
                    runOnUiThread {
                        setStatus("已保存 $fileName" +
                            (if (where != null) "（$where）" else "（应用目录）"))
                    }
                } catch (e: CanceledSignal) {
                    break
                } catch (e: Exception) {
                    failed++
                    runOnUiThread {
                        setStatus("第 ${index + 1} 个下载失败：${e.message ?: "网络错误"}")
                    }
                }
            }
            runOnUiThread {
                when {
                    cancelRequested.get() -> setStatus("已取消下载（完成 $done 个）。")
                    failed == 0 -> setStatus("全部下载完成，共 $done 个，已保存到 Movies/XDownloader。")
                    done > 0 -> setStatus("完成 $done 个，失败 $failed 个（国内需开代理/VPN）。")
                    else -> setStatus("下载失败（国内需开代理/VPN，App 走系统网络）。")
                }
                setBusy(false)
                renderHistory()
            }
        }
    }

    // -------------------------------------------------------- batch queue

    /**
     * Batch mode: parse + download each link sequentially on the single
     * executor. A failed link is marked and skipped; the queue keeps
     * going. Cancel stops the current transfer and the rest of the queue.
     */
    private fun startBatch(links: List<String>) {
        if (busy) {
            toast("正在下载，等当前队列结束或先取消")
            return
        }
        queueItems.clear(); queuePrevStates.clear()
        links.forEach { queueItems += QueueItem(it) }
        cancelRequested.set(false)
        setBusy(true, showCancel = true)
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        resultBox.visibility = View.GONE
        renderQueue()
        setStatus("批量队列：共 ${links.size} 条，逐个解析下载，失败自动跳过。")
        executor.execute {
            var okLinks = 0
            var failLinks = 0
            var files = 0
            for ((qi, item) in queueItems.withIndex()) {
                if (cancelRequested.get()) {
                    item.state = "已取消"
                    item.failed = true
                    continue
                }
                val prefix = "[${qi + 1}/${queueItems.size}] "
                try {
                    updateQueueItem(item, "解析中", "")
                    val id = extractTweetId(item.link)
                        ?: throw ParseException("链接无效", ParseException.Kind.INVALID)
                    val tweet = try {
                        fetchTweet(id)
                    } catch (e: ParseException) {
                        if (e.kind == ParseException.Kind.PRIVATE || !fallbackEnabled) throw e
                        updateQueueItem(item, "备用引擎下载中", e.message ?: "")
                        val name = fallbackDownloadSync(id, null, prefix)
                        item.done = true
                        updateQueueItem(item, "完成", name)
                        okLinks++; files++
                        continue
                    }
                    if (tweet.media.isEmpty()) {
                        if (!fallbackEnabled) {
                            throw ParseException("该帖子没有视频",
                                ParseException.Kind.NO_MEDIA)
                        }
                        updateQueueItem(item, "备用引擎下载中", "主解析无媒体")
                        val name = fallbackDownloadSync(id, tweet.handle, prefix)
                        item.done = true
                        updateQueueItem(item, "完成", name)
                        okLinks++; files++
                        continue
                    }
                    val media = if (batchAllMedia) tweet.media
                        else tweet.media.take(1)
                    var saved = 0
                    var lastError: String? = null
                    for ((mi, mediaItem) in media.withIndex()) {
                        if (cancelRequested.get()) throw CanceledSignal()
                        val variant = preferredVariant(mediaItem)
                        val fileName = sanitizeFileName(
                            "@${tweet.handle}_${tweet.id}_${mi + 1}_${variant.qualityTag}.mp4")
                        updateQueueItem(item, "下载中 ${mi + 1}/${media.size}",
                            "@${tweet.handle} · ${variant.label}")
                        try {
                            val tmp = File(tempDir(), fileName)
                            downloadDirect(variant.url, tmp, mi + 1, media.size, prefix)
                            publishToGallery(tmp, fileName)
                            addHistory(tweet.handle, tweet.id, fileName, variant.label)
                            saved++; files++
                        } catch (e: CanceledSignal) {
                            throw e
                        } catch (e: Exception) {
                            lastError = e.message ?: "网络错误"
                        }
                    }
                    if (saved > 0) {
                        item.done = true
                        updateQueueItem(item, "完成",
                            "@${tweet.handle} · 保存 $saved 个文件" +
                                if (lastError != null) "（部分失败：$lastError）" else "")
                        okLinks++
                    } else {
                        item.failed = true
                        updateQueueItem(item, "失败", lastError ?: "下载失败")
                        failLinks++
                    }
                } catch (e: CanceledSignal) {
                    item.state = "已取消"
                    item.failed = true
                    runOnUiThread { renderQueue() }
                    // Remaining items are marked cancelled by the loop head.
                } catch (e: ParseException) {
                    item.failed = true
                    updateQueueItem(item, "失败", e.message ?: "解析失败")
                    failLinks++
                } catch (e: Exception) {
                    if (cancelRequested.get()) {
                        item.state = "已取消"
                        item.failed = true
                        runOnUiThread { renderQueue() }
                    } else {
                        item.failed = true
                        updateQueueItem(item, "失败", e.message ?: "下载失败")
                        failLinks++
                    }
                }
            }
            runOnUiThread {
                setStatus(when {
                    cancelRequested.get() ->
                        "队列已取消：完成 $okLinks 条（$files 个文件），失败 $failLinks 条。"
                    failLinks == 0 ->
                        "批量完成：$okLinks 条全部成功，共 $files 个文件，已保存到 Movies/XDownloader。"
                    else ->
                        "批量结束：成功 $okLinks 条（$files 个文件），失败 $failLinks 条（已跳过，看队列里的原因）。"
                })
                setBusy(false)
                renderQueue()
                renderHistory()
            }
        }
    }

    private fun updateQueueItem(item: QueueItem, state: String, detail: String) {
        item.state = state
        item.detail = detail
        runOnUiThread { renderQueue() }
    }

    private fun renderQueue() {
        if (!::queueCard.isInitialized) return
        queueCard.visibility = if (queueItems.isEmpty()) View.GONE else View.VISIBLE
        if (queueItems.isEmpty()) return
        val done = queueItems.count { it.done }
        val failed = queueItems.count { it.failed }
        val waiting = queueItems.size - done - failed
        queueSummary.text =
            "共 ${queueItems.size} 条 · 完成 $done · 失败/取消 $failed · 待处理 $waiting" +
                if (busy) " · 顺序执行中" else ""
        queueBox.removeAllViews()
        queueItems.forEachIndexed { i, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = glassBg(14, 0.55f)
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            val stateColor = when {
                item.done -> 0xFF1B8C4A.toInt()
                item.failed -> 0xFFC62828.toInt()
                item.state == "等待中" -> MUTED
                else -> ACCENT
            }
            row.addView(TextView(this).apply {
                text = "${i + 1}. ${item.state}" +
                    if (item.detail.isNotEmpty()) " · ${item.detail}" else ""
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(stateColor)
            })
            row.addView(TextView(this).apply {
                text = item.link
                textSize = 12f
                setTextColor(MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }, matchWrap(topMargin = 2))
            pressAnim(row)
            queueBox.addView(row, matchWrap(topMargin = 8))
            val prev = queuePrevStates[i]
            if (prev != null && prev != item.state) {
                when {
                    item.done -> bounceView(row)
                    item.failed -> shakeView(row)
                    else -> {
                        row.scaleX = 0.97f; row.scaleY = 0.97f
                        row.animate().scaleX(1f).scaleY(1f)
                            .setDuration(420)
                            .setInterpolator(OvershootInterpolator(2f)).start()
                    }
                }
            } else if (prev == null) {
                row.alpha = 0f; row.translationX = dp(26).toFloat()
                row.animate().alpha(1f).translationX(0f)
                    .setStartDelay((i * 55).toLong()).setDuration(480)
                    .setInterpolator(OvershootInterpolator(1.25f)).start()
            }
            queuePrevStates[i] = item.state
        }
    }

    private class CanceledSignal : Exception()

    /** Direct MP4 download with progress / speed / ETA. */
    private fun downloadDirect(
        url: String, outFile: File, index: Int, total: Int, prefix: String = ""
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", UA)
        }
        activeConnection = conn
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw Exception("HTTP $code")
            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            val startAt = System.currentTimeMillis()
            var lastUiAt = 0L
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelRequested.get()) throw CanceledSignal()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastUiAt >= 300) {
                            lastUiAt = now
                            val elapsed = (now - startAt).coerceAtLeast(1) / 1000.0
                            val speed = downloaded / elapsed
                            val pct = if (totalBytes > 0)
                                (downloaded * 100 / totalBytes).toInt() else 0
                            val eta = if (totalBytes > 0 && speed > 0)
                                ((totalBytes - downloaded) / speed).toLong() else -1
                            val msg = buildString {
                                append(prefix)
                                append("正在下载 $index/$total")
                                if (totalBytes > 0) append(" · $pct%")
                                append(" · ").append(formatBytes(downloaded))
                                if (totalBytes > 0) append("/").append(formatBytes(totalBytes))
                                append(" · ").append(formatBytes(speed.toLong())).append("/s")
                                if (eta >= 0) append(" · 剩余 ${eta}秒")
                            }
                            runOnUiThread {
                                setProgressSmooth(pct)
                                setStatus(msg)
                            }
                        }
                    }
                }
            }
            if (cancelRequested.get()) throw CanceledSignal()
        } catch (e: CanceledSignal) {
            outFile.delete()
            throw e
        } catch (e: Exception) {
            outFile.delete()
            if (cancelRequested.get()) throw CanceledSignal()
            throw e
        } finally {
            conn.disconnect()
            activeConnection = null
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "%.0fKB".format(bytes / 1024.0)
        else -> "${bytes}B"
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[^A-Za-z0-9@._-]"""), "_")

    private fun tempDir(): File {
        val dir = File(cacheDir, "downloads")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    // ---------------------------------------------------- yt-dlp fallback

    /** Single-link fallback wrapper (v1 behaviour: auto-download). */
    private fun fallbackDownloadSingle(cause: ParseException) {
        val id = currentTweetId
        if (id == null) {
            runOnUiThread {
                setStatus(cause.message ?: "解析失败")
                setBusy(false)
            }
            return
        }
        runOnUiThread {
            setBusy(true, showCancel = true)
            progressBar.visibility = View.VISIBLE
            progressBar.progress = 0
        }
        try {
            val fileName = fallbackDownloadSync(
                id, currentTweet?.handle?.ifEmpty { null }, "")
            runOnUiThread {
                setStatus("已通过备用引擎保存 $fileName（Movies/XDownloader）")
                setBusy(false)
                renderHistory()
            }
        } catch (e: CanceledSignal) {
            runOnUiThread {
                setStatus("已取消下载。")
                setBusy(false)
            }
        } catch (e: Exception) {
            runOnUiThread {
                setStatus(
                    if (cause.kind == ParseException.Kind.NO_MEDIA)
                        "该帖子没有视频（备用引擎也未找到）。"
                    else
                        "解析失败，已尝试备用引擎仍失败：${e.message ?: "网络错误"}" +
                            "（国内需开代理/VPN；仅支持公开帖子）"
                )
                setBusy(false)
            }
        }
    }

    /**
     * Download best mp4 via embedded yt-dlp. Runs on the executor thread.
     * Returns the saved file name; throws on failure / cancellation.
     */
    private fun fallbackDownloadSync(id: String, handleHint: String?, prefix: String): String {
        val deadline = System.currentTimeMillis() + 90_000
        while (!engineReady && !engineFailed &&
            System.currentTimeMillis() < deadline && !cancelRequested.get()) {
            Thread.sleep(300)
        }
        if (cancelRequested.get()) throw CanceledSignal()
        if (!engineReady) throw Exception("备用引擎初始化失败")

        val outDir = File(tempDir(), "ytdlp-$id").apply {
            deleteRecursively(); mkdirs()
        }
        val request = YoutubeDLRequest("https://x.com/i/status/$id")
        request.addOption("--no-playlist")
        request.addOption("--no-mtime")
        request.addOption("-f", "best[ext=mp4]/best")
        request.addOption("-o", File(outDir, "%(id)s.%(ext)s").absolutePath)
        try {
            YoutubeDL.getInstance().execute(request, processId) { progress, eta, _ ->
                runOnUiThread {
                    setProgressSmooth(progress.toInt())
                    setStatus(prefix + "备用引擎下载中 · ${"%.1f".format(progress)}%" +
                        if (eta > 0) " · 剩余 ${eta}秒" else "")
                }
            }
        } catch (e: YoutubeDL.CanceledException) {
            throw CanceledSignal()
        }
        if (cancelRequested.get()) throw CanceledSignal()
        val file = outDir.listFiles()
            ?.filter { it.isFile && it.length() > 0 }
            ?.maxByOrNull { it.length() }
            ?: throw Exception("备用引擎没有下载到文件")
        val handle = handleHint?.ifEmpty { null } ?: "x"
        val fileName = sanitizeFileName("@${handle}_${id}_1_best.mp4")
        val renamed = File(tempDir(), fileName)
        file.copyTo(renamed, overwrite = true)
        outDir.deleteRecursively()
        publishToGallery(renamed, fileName)
        addHistory(handle, id, fileName, "备用引擎·最高")
        return fileName
    }

    private fun cancelCurrent() {
        cancelRequested.set(true)
        try {
            activeConnection?.disconnect()
        } catch (e: Exception) {
            // Already closed.
        }
        Thread {
            try {
                YoutubeDL.getInstance().destroyProcessById(processId)
            } catch (e: Exception) {
                // Nothing to cancel.
            }
        }.start()
        setStatus("正在取消…")
    }

    // ------------------------------------------------------------ storage

    /**
     * Publish [file] to public Movies/XDownloader so gallery apps see it.
     * Returns a human-readable location, or null if publishing failed
     * (file then stays in the app-specific Movies directory).
     */
    private fun publishToGallery(file: File, displayName: String): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                publishViaMediaStore(file, displayName)
            } else {
                publishLegacy(file, displayName)
            }
        } catch (e: Exception) {
            moveToAppMovies(file, displayName)
            null
        }
    }

    private fun publishViaMediaStore(file: File, displayName: String): String? {
        val collection = MediaStore.Video.Media
            .getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relativePath = Environment.DIRECTORY_MOVIES + "/XDownloader"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri: Uri = contentResolver.insert(collection, values) ?: return null
        try {
            val out = contentResolver.openOutputStream(uri) ?: return null
            out.use { output ->
                FileInputStream(file).use { input -> input.copyTo(output) }
            }
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            contentResolver.update(uri, done, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            return null
        }
        file.delete()
        return "$relativePath/$displayName"
    }

    private fun publishLegacy(file: File, displayName: String): String? {
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
            moveToAppMovies(file, displayName)
            return null
        }
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            "XDownloader"
        )
        if (!publicDir.exists()) publicDir.mkdirs()
        val dest = File(publicDir, displayName)
        file.copyTo(dest, overwrite = true)
        file.delete()
        MediaScannerConnection.scanFile(
            this, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
        return "Movies/XDownloader/$displayName"
    }

    private fun moveToAppMovies(file: File, displayName: String) {
        try {
            val base = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
            val dir = File(base, "XDownloader").apply { if (!exists()) mkdirs() }
            file.copyTo(File(dir, displayName), overwrite = true)
            file.delete()
        } catch (e: Exception) {
            // Keep the temp file; nothing more we can do.
        }
    }

    // ------------------------------------------------------------ history

    private fun historyPrefs() = getSharedPreferences("history", Context.MODE_PRIVATE)

    private fun readHistory(): JSONArray = try {
        JSONArray(historyPrefs().getString("items", "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    private fun addHistory(handle: String, id: String, fileName: String, quality: String) {
        try {
            val arr = readHistory()
            val entry = JSONObject().apply {
                put("t", System.currentTimeMillis())
                put("handle", handle)
                put("id", id)
                put("file", fileName)
                put("quality", quality)
            }
            val out = JSONArray().put(entry)
            for (i in 0 until minOf(arr.length(), 99)) out.put(arr.get(i))
            historyPrefs().edit().putString("items", out.toString()).apply()
        } catch (e: Exception) {
            // History is best-effort.
        }
    }

    private fun historyLink(handle: String, id: String): String =
        if (handle.isNotEmpty() && handle != "x") "https://x.com/$handle/status/$id"
        else "https://x.com/i/status/$id"

    private fun copyLink(link: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("X帖子链接", link))
        markClipboardHandled(link)
        toast("已复制原帖链接")
    }

    private fun deleteHistoryAt(index: Int) {
        val arr = readHistory()
        if (index !in 0 until arr.length()) return
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            if (i != index) out.put(arr.get(i))
        }
        historyPrefs().edit().putString("items", out.toString()).apply()
        renderHistory()
        toast("已删除这条历史")
    }

    private fun confirmClearHistory() {
        if (readHistory().length() == 0) {
            toast("历史已经是空的")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清空下载历史？")
            .setMessage("只清除记录，不会删除已下载到相册的文件。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                historyBox.animate().alpha(0f).translationY(dp(18).toFloat())
                    .setDuration(300).withEndAction {
                        historyPrefs().edit().remove("items").apply()
                        historyBox.alpha = 1f; historyBox.translationY = 0f
                        renderHistory()
                        toast("历史已清空")
                    }.start()
            }
            .show()
    }

    private fun renderHistory() {
        if (!::historyBox.isInitialized) return
        historyBox.removeAllViews()
        val arr = readHistory()
        historyCountText.text =
            if (arr.length() == 0) "暂无记录。下载成功后会显示在这里。"
            else "共 ${arr.length()} 条 · 可重新下载、复制链接或删除单条"
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val handle = e.optString("handle")
            val id = e.optString("id")
            val link = historyLink(handle, id)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = glassBg(16, 0.55f)
                setPadding(dp(14), dp(11), dp(14), dp(12))
            }
            row.addView(TextView(this).apply {
                text = "@$handle · ${e.optString("quality")} · " +
                    fmt.format(Date(e.optLong("t")))
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(INK)
            })
            row.addView(TextView(this).apply {
                text = e.optString("file")
                textSize = 12f
                setTextColor(MUTED)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }, matchWrap(topMargin = 3))
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(10), 0, 0)
            }
            actions.addView(smallButton("重新下载", primary = true).apply {
                setOnClickListener {
                    if (busy) {
                        toast("正在下载，等当前队列结束或先取消")
                        return@setOnClickListener
                    }
                    selectTab(0)
                    urlInput.setText(link)
                    startBatch(listOf(link))
                }
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
            actions.addView(smallButton("复制链接", primary = false).apply {
                setOnClickListener { copyLink(link) }
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
            actions.addView(smallButton("删除", primary = false).apply {
                setOnClickListener {
                    row.animate().alpha(0f)
                        .translationX(dp(60).toFloat()).scaleY(0.85f)
                        .setDuration(300)
                        .withEndAction { deleteHistoryAt(i) }.start()
                }
            }, LinearLayout.LayoutParams(0, dp(40), 1f))
            row.addView(actions, matchWrap())
            pressAnim(row)
            historyBox.addView(row, matchWrap(topMargin = 10))
            row.alpha = 0f; row.translationY = dp(22).toFloat()
            row.animate().alpha(1f).translationY(0f)
                .setStartDelay((i * 45).toLong().coerceAtMost(360))
                .setDuration(480)
                .setInterpolator(OvershootInterpolator(1.2f)).start()
        }
    }

    private fun smallButton(text: String, primary: Boolean): Button =
        pillButton(text, primary).apply { textSize = 13f }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val INK = Color.parseColor("#141824")
        private val MUTED = Color.parseColor("#6B7280")
        private val ACCENT = Color.parseColor("#0088FF")
        private const val KEY_CLIPBOARD = "clipboard_auto"
        private const val KEY_HIGHEST = "highest_first"
        private const val KEY_REMEMBER = "remember_quality"
        private const val KEY_BATCH_ALL = "batch_all_media"
        private const val KEY_FALLBACK = "fallback_enabled"
        private const val KEY_QUALITY_HEIGHT = "quality_height"
        private const val KEY_LAST_CLIP = "last_clip_hash"
    }
}
