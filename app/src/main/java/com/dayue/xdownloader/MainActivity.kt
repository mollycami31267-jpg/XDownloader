package com.dayue.xdownloader

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
 * X下载器：粘贴/分享 X (Twitter) 公开帖子链接，解析并下载其中的视频/GIF。
 *
 * 主解析走 X 官方 syndication 接口（见 [XSyndication]），失败时自动
 * 降级到内置 yt-dlp。只支持公开帖子，不登录、不使用 Cookie。
 * 文件保存到系统相册 Movies/XDownloader。
 */
class MainActivity : Activity() {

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

    // -------------------------------------------------------------- views

    private lateinit var urlInput: EditText
    private lateinit var parseButton: Button
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var cancelButton: Button
    private lateinit var resultBox: LinearLayout
    private lateinit var coverImage: ImageView
    private lateinit var authorText: TextView
    private lateinit var tweetText: TextView
    private lateinit var mediaBox: LinearLayout
    private lateinit var downloadSelectedButton: Button
    private lateinit var downloadAllButton: Button
    private lateinit var historyBox: LinearLayout

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        renderHistory()
        initEngine()
        handleIntent(intent, autoParse = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent, autoParse = true)
    }

    private fun handleIntent(intent: Intent?, autoParse: Boolean) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }?.trim()
        if (!text.isNullOrEmpty()) {
            urlInput.setText(text)
            if (autoParse) startParse()
        }
    }

    // ----------------------------------------------------------------- UI

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        // Header: black bar, white 𝕏 logo text.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        header.addView(TextView(this).apply {
            text = "𝕏  X下载器"
            setTextColor(Color.WHITE)
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        })
        header.addView(TextView(this).apply {
            text = "仅支持公开帖子；国内使用需代理/VPN（走系统网络）"
            setTextColor(0xFFBDBDBD.toInt())
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        urlInput = EditText(this).apply {
            hint = "粘贴 X 帖子链接，如 https://x.com/NASA/status/…"
            textSize = 15f
            setSingleLine(false)
            maxLines = 3
            background = roundedBg(Color.WHITE, 0xFFBDBDBD.toInt(), 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        body.addView(urlInput, matchWrap())

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val pasteButton = blackButton("粘贴", outline = true).apply {
            setOnClickListener { pasteFromClipboard() }
        }
        parseButton = blackButton("解析").apply {
            setOnClickListener { startParse() }
        }
        inputRow.addView(pasteButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginEnd = dp(10)
        })
        inputRow.addView(parseButton, LinearLayout.LayoutParams(0, dp(48), 2f))
        body.addView(inputRow, matchWrap())

        statusText = TextView(this).apply {
            text = "粘贴链接后点「解析」，也可以从 X App 分享到这里。"
            setTextColor(0xFF424242.toInt())
            textSize = 14f
            setPadding(0, dp(14), 0, 0)
        }
        body.addView(statusText, matchWrap())

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        body.addView(progressBar, matchWrap(topMargin = 10))

        cancelButton = blackButton("取消下载", outline = true).apply {
            visibility = View.GONE
            setOnClickListener { cancelCurrent() }
        }
        body.addView(cancelButton, matchWrap(topMargin = 10))

        // ---- parse result ----
        resultBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(16), 0, 0)
        }
        coverImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFFEEEEEE.toInt())
            visibility = View.GONE
        }
        resultBox.addView(coverImage, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(200)))
        authorText = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            setPadding(0, dp(12), 0, 0)
        }
        resultBox.addView(authorText, matchWrap())
        tweetText = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFF424242.toInt())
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
        downloadSelectedButton = blackButton("下载选中").apply {
            setOnClickListener { startDownload(selectedOnly = true) }
        }
        downloadAllButton = blackButton("下载全部", outline = true).apply {
            setOnClickListener { startDownload(selectedOnly = false) }
        }
        dlRow.addView(downloadSelectedButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply {
            marginEnd = dp(10)
        })
        dlRow.addView(downloadAllButton, LinearLayout.LayoutParams(0, dp(50), 1f))
        resultBox.addView(dlRow, matchWrap())
        resultBox.addView(TextView(this).apply {
            text = "GIF 在 X 上实际是 MP4，保存为 .mp4 文件。文件保存到相册 Movies/XDownloader。"
            textSize = 12f
            setTextColor(0xFF757575.toInt())
            setPadding(0, dp(8), 0, 0)
        }, matchWrap())
        body.addView(resultBox, matchWrap())

        // ---- history ----
        val historyHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(24), 0, dp(6))
        }
        historyHeader.addView(TextView(this).apply {
            text = "下载历史"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        historyHeader.addView(TextView(this).apply {
            text = "清空"
            textSize = 14f
            setTextColor(0xFF757575.toInt())
            setPadding(dp(12), dp(6), dp(4), dp(6))
            setOnClickListener { clearHistory() }
        })
        body.addView(historyHeader, matchWrap())
        historyBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(historyBox, matchWrap())

        root.addView(ScrollView(this).apply { addView(body) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun matchWrap(topMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { this.topMargin = dp(topMargin) }

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun blackButton(text: String, outline: Boolean = false): Button =
        Button(this).apply {
            this.text = text
            textSize = 16f
            isAllCaps = false
            if (outline) {
                setTextColor(Color.BLACK)
                background = roundedBg(Color.WHITE, Color.BLACK, 10)
            } else {
                setTextColor(Color.WHITE)
                background = roundedBg(Color.BLACK, Color.BLACK, 10)
            }
        }

    private fun setStatus(msg: String) {
        statusText.text = msg
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        val text = if (clip != null && clip.itemCount > 0)
            clip.getItemAt(0).coerceToText(this)?.toString() else null
        if (text.isNullOrBlank()) {
            toast("剪贴板是空的")
        } else {
            urlInput.setText(text.trim())
            startParse()
        }
    }

    private fun setBusy(b: Boolean, showCancel: Boolean = false) {
        busy = b
        parseButton.isEnabled = !b
        downloadSelectedButton.isEnabled = !b
        downloadAllButton.isEnabled = !b
        cancelButton.visibility = if (b && showCancel) View.VISIBLE else View.GONE
        if (!b) progressBar.visibility = View.GONE
    }

    // ------------------------------------------------------------- engine

    /** yt-dlp fallback engine; init in background so parsing isn't blocked. */
    private fun initEngine() {
        Thread {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                engineReady = true
            } catch (e: Exception) {
                engineFailed = true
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
                when (e.kind) {
                    ParseException.Kind.INVALID,
                    ParseException.Kind.PRIVATE -> runOnUiThread {
                        setStatus(e.message ?: "解析失败")
                        setBusy(false)
                    }
                    else -> {
                        // 403 / network / no media: try the yt-dlp fallback.
                        runOnUiThread { setStatus("解析失败，正在尝试备用引擎…") }
                        fallbackDownload(e)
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
        // 1) status URL anywhere in the text (share text often wraps it)
        Regex("""(?:status|statuses)/(\d+)""").find(input)?.let { return it.groupValues[1] }
        // 2) bare numeric id
        if (input.matches(Regex("""\d{5,}"""))) return input
        // 3) any URL (t.co etc.): follow redirects and look again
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

    // ------------------------------------------------------ result render

    private fun showTweet(tweet: TweetInfo) {
        currentTweet = tweet
        resultBox.visibility = View.VISIBLE
        authorText.text = if (tweet.name.isNotEmpty())
            "${tweet.name}  @${tweet.handle}" else "@${tweet.handle}"
        tweetText.text = tweet.text
        tweetText.visibility = if (tweet.text.isEmpty()) View.GONE else View.VISIBLE

        mediaBox.removeAllViews()
        tweet.media.forEachIndexed { index, item ->
            mediaBox.addView(mediaRow(index, item), matchWrap(topMargin = 10))
        }
        loadCover(tweet.media.firstOrNull()?.coverUrl)
    }

    private fun mediaRow(index: Int, item: MediaItem): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(0xFFFAFAFA.toInt(), 0xFFE0E0E0.toInt(), 10)
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val check = CheckBox(this).apply {
            isChecked = item.checked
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
            setTextColor(Color.BLACK)
        })
        box.addView(titleRow)

        // Quality chips: 最高 + each mp4 variant (best first).
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chips = mutableListOf<TextView>()
        fun refreshChips() {
            chips.forEachIndexed { ci, chip ->
                val selected = (ci - 1) == item.selectedChip
                chip.setTextColor(if (selected) Color.WHITE else Color.BLACK)
                chip.background = roundedBg(
                    if (selected) Color.BLACK else Color.WHITE, Color.BLACK, 16)
            }
        }
        val labels = listOf("最高") + item.variants.map { it.label }
        labels.forEachIndexed { ci, label ->
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    item.selectedChip = ci - 1
                    refreshChips()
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

    private class CanceledSignal : Exception()

    /** Direct MP4 download with progress / speed / ETA. */
    private fun downloadDirect(url: String, outFile: File, index: Int, total: Int) {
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
                                append("正在下载 $index/$total")
                                if (totalBytes > 0) append(" · $pct%")
                                append(" · ").append(formatBytes(downloaded))
                                if (totalBytes > 0) append("/").append(formatBytes(totalBytes))
                                append(" · ").append(formatBytes(speed.toLong())).append("/s")
                                if (eta >= 0) append(" · 剩余 ${eta}秒")
                            }
                            runOnUiThread {
                                progressBar.progress = pct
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

    /**
     * Runs on the executor thread when syndication parsing fails
     * (403 / network / no media). Downloads best mp4 via embedded yt-dlp.
     */
    private fun fallbackDownload(cause: ParseException) {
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
            // Wait briefly for engine init (first run extracts Python/FFmpeg).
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
            YoutubeDL.getInstance().execute(request, processId) { progress, eta, _ ->
                runOnUiThread {
                    progressBar.progress = progress.toInt().coerceIn(0, 100)
                    setStatus("备用引擎下载中 · ${"%.1f".format(progress)}%" +
                        if (eta > 0) " · 剩余 ${eta}秒" else "")
                }
            }
            if (cancelRequested.get()) throw CanceledSignal()
            val file = outDir.listFiles()
                ?.filter { it.isFile && it.length() > 0 }
                ?.maxByOrNull { it.length() }
                ?: throw Exception("备用引擎没有下载到文件")
            val handle = currentTweet?.handle?.ifEmpty { null } ?: "x"
            val fileName = sanitizeFileName("@${handle}_${id}_1_best.mp4")
            val renamed = File(tempDir(), fileName)
            file.copyTo(renamed, overwrite = true)
            outDir.deleteRecursively()
            val where = publishToGallery(renamed, fileName)
            addHistory(handle, id, fileName, "备用引擎·最高")
            runOnUiThread {
                setStatus("已通过备用引擎保存 $fileName" +
                    (if (where != null) "（$where）" else "（应用目录）"))
                setBusy(false)
                renderHistory()
            }
        } catch (e: CanceledSignal) {
            runOnUiThread {
                setStatus("已取消下载。")
                setBusy(false)
            }
        } catch (e: YoutubeDL.CanceledException) {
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

    private fun addHistory(handle: String, id: String, fileName: String, quality: String) {
        try {
            val arr = JSONArray(historyPrefs().getString("items", "[]"))
            val entry = JSONObject().apply {
                put("t", System.currentTimeMillis())
                put("handle", handle)
                put("id", id)
                put("file", fileName)
                put("quality", quality)
            }
            val out = JSONArray().put(entry)
            for (i in 0 until minOf(arr.length(), 49)) out.put(arr.get(i))
            historyPrefs().edit().putString("items", out.toString()).apply()
        } catch (e: Exception) {
            // History is best-effort.
        }
    }

    private fun clearHistory() {
        historyPrefs().edit().remove("items").apply()
        renderHistory()
        toast("历史已清空")
    }

    private fun renderHistory() {
        historyBox.removeAllViews()
        val arr = try {
            JSONArray(historyPrefs().getString("items", "[]"))
        } catch (e: Exception) {
            JSONArray()
        }
        if (arr.length() == 0) {
            historyBox.addView(TextView(this).apply {
                text = "暂无记录。下载成功后会显示在这里，点一条可复制原帖链接。"
                textSize = 13f
                setTextColor(0xFF757575.toInt())
            }, matchWrap())
            return
        }
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val handle = e.optString("handle")
            val id = e.optString("id")
            val row = TextView(this).apply {
                text = "@$handle · ${e.optString("quality")} · " +
                    "${fmt.format(Date(e.optLong("t")))}\n${e.optString("file")}"
                textSize = 13f
                setTextColor(0xFF212121.toInt())
                background = roundedBg(0xFFFAFAFA.toInt(), 0xFFE0E0E0.toInt(), 8)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener {
                    val link = if (handle.isNotEmpty() && handle != "x")
                        "https://x.com/$handle/status/$id"
                    else "https://x.com/i/status/$id"
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("X帖子链接", link))
                    toast("已复制原帖链接")
                }
            }
            historyBox.addView(row, matchWrap(topMargin = 8))
        }
    }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
