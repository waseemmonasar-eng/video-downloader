package com.waseem.videodownloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var urlInput: EditText
    private lateinit var qualitySpinner: Spinner
    private lateinit var downloadButton: Button
    private lateinit var cancelButton: Button
    private lateinit var openButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    @Volatile
    private var engineReady = false

    @Volatile
    private var downloading = false

    @Volatile
    private var currentProcessId: String? = null

    private var lastDownloadedFile: File? = null

    // Label shown to the user -> yt-dlp format selector (null = audio only).
    private val qualities: List<Pair<String, String?>> = listOf(
        "أفضل جودة متاحة" to "bv*+ba/b",
        "1080p (عالية)" to "bv*[height<=1080]+ba/b[height<=1080]/bv*+ba/b",
        "720p" to "bv*[height<=720]+ba/b[height<=720]/bv*+ba/b",
        "480p" to "bv*[height<=480]+ba/b[height<=480]/bv*+ba/b",
        "360p (حجم صغير)" to "bv*[height<=360]+ba/b[height<=360]/bv*+ba/b",
        "صوت فقط MP3" to null
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        qualitySpinner = findViewById(R.id.qualitySpinner)
        downloadButton = findViewById(R.id.downloadButton)
        cancelButton = findViewById(R.id.cancelButton)
        openButton = findViewById(R.id.openButton)
        progressBar = findViewById(R.id.progressBar)
        statusText = findViewById(R.id.statusText)

        qualitySpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            qualities.map { it.first }
        )

        findViewById<Button>(R.id.pasteButton).setOnClickListener { pasteFromClipboard() }
        downloadButton.setOnClickListener { startDownload() }
        cancelButton.setOnClickListener { cancelDownload() }
        openButton.setOnClickListener { openLastFile() }
        findViewById<Button>(R.id.updateButton).setOnClickListener { updateEngine() }

        handleSharedIntent(intent)
        initEngine()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ------------------------------------------------------------------ setup

    private fun initEngine() {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    YoutubeDL.getInstance().init(this@MainActivity)
                    FFmpeg.getInstance().init(this@MainActivity)
                }
                engineReady = true
                downloadButton.isEnabled = true
                statusText.text = getString(R.string.ready)
            } catch (e: Exception) {
                statusText.text = "فشل تجهيز محرك التنزيل: ${e.message ?: "خطأ غير معروف"}"
            }
        }
    }

    private fun updateEngine() {
        if (!engineReady || downloading) return
        statusText.text = "جارٍ تحديث محرك التنزيل…"
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    YoutubeDL.getInstance()
                        .updateYoutubeDL(this@MainActivity, YoutubeDL.UpdateChannel.STABLE)
                }
                statusText.text = "تم تحديث محرك التنزيل ✅"
            } catch (e: Exception) {
                statusText.text = "ما قدرنا نحدّث المحرك، تأكد من الإنترنت وحاول مرة ثانية."
            }
        }
    }

    // ------------------------------------------------------------------ input

    private fun handleSharedIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val url = extractUrl(shared)
            if (url != null) {
                urlInput.setText(url)
                statusText.text = "وصل الرابط ✅ اختر الجودة واضغط تنزيل."
            }
        }
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        val url = text?.let { extractUrl(it) }
        if (url != null) {
            urlInput.setText(url)
        } else {
            toast("ما في رابط في الحافظة. انسخ رابط الفيديو أولاً.")
        }
    }

    private fun extractUrl(text: String): String? =
        Regex("""https?://[^\s]+""").find(text)?.value?.trimEnd('.', ',', ')', '"', '\'')

    private fun validatedUrl(raw: String): String? {
        val url = extractUrl(raw.trim()) ?: return null
        return try {
            val parsed = URL(url)
            if ((parsed.protocol == "http" || parsed.protocol == "https") &&
                !parsed.host.isNullOrBlank()
            ) url else null
        } catch (e: Exception) {
            null
        }
    }

    // --------------------------------------------------------------- download

    private fun startDownload() {
        if (!engineReady) {
            toast("استنى شوية، محرك التنزيل لسا يتجهز…")
            return
        }
        if (downloading) return

        val url = validatedUrl(urlInput.text.toString())
        if (url == null) {
            statusText.text = "الرابط مو صحيح. الصق رابط فيديو كامل يبدأ بـ https://"
            return
        }

        if (Build.VERSION.SDK_INT <= 28 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQUEST_STORAGE
            )
            statusText.text = "اسمح للتطبيق بالحفظ في التنزيلات، وبعدين اضغط تنزيل مرة ثانية."
            return
        }

        val format = qualities[qualitySpinner.selectedItemPosition].second
        val audioOnly = format == null
        val outDir = downloadDir()
        if (!outDir.exists()) outDir.mkdirs()

        val processId = UUID.randomUUID().toString()
        currentProcessId = processId
        downloading = true
        setDownloadingUi(true)
        statusText.text = "جارٍ جلب معلومات الفيديو…"

        scope.launch {
            try {
                val before = outDir.listFiles()?.map { it.absolutePath }?.toSet() ?: emptySet()
                withContext(Dispatchers.IO) {
                    val request = YoutubeDLRequest(url)
                    request.addOption("--no-playlist")
                    request.addOption("--no-mtime")
                    request.addOption("-o", File(outDir, "%(title).150s.%(ext)s").absolutePath)
                    if (audioOnly) {
                        request.addOption("-x")
                        request.addOption("--audio-format", "mp3")
                    } else {
                        request.addOption("-f", format!!)
                        request.addOption("--merge-output-format", "mp4")
                    }
                    YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, _ ->
                                runOnUiThread {
                                    if (progress >= 0f) {
                                        progressBar.progress = progress.toInt().coerceIn(0, 100)
                                        val eta = if (etaInSeconds > 0) {
                                            " — باقي حوالي $etaInSeconds ثانية"
                                        } else ""
                                        statusText.text =
                                            "جارٍ التنزيل… ${progress.toInt()}%$eta"
                                    }
                                }
                    }
                }
                val newFile = outDir.listFiles()
                    ?.filter { it.absolutePath !in before && it.isFile }
                    ?.maxByOrNull { it.lastModified() }
                    ?: outDir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
                lastDownloadedFile = newFile
                progressBar.progress = 100
                statusText.text = if (newFile != null) {
                    "تم التنزيل ✅\n${newFile.name}\nفي مجلد Download/WaseemDownloader"
                } else {
                    "تم التنزيل ✅ شوف مجلد Download/WaseemDownloader"
                }
                openButton.visibility = if (newFile != null) View.VISIBLE else View.GONE
            } catch (e: Exception) {
                statusText.text = arabicError(e)
            } finally {
                downloading = false
                currentProcessId = null
                setDownloadingUi(false)
            }
        }
    }

    private fun cancelDownload() {
        val id = currentProcessId ?: return
        scope.launch(Dispatchers.IO) {
            try {
                YoutubeDL.getInstance().destroyProcessById(id)
            } catch (e: Exception) {
                // Process may already have finished; the download coroutine
                // will report the final state.
            }
        }
        statusText.text = "جارٍ الإلغاء…"
    }

    private fun setDownloadingUi(active: Boolean) {
        downloadButton.isEnabled = !active && engineReady
        cancelButton.visibility = if (active) View.VISIBLE else View.GONE
        progressBar.visibility = if (active) View.VISIBLE else View.GONE
        if (active) progressBar.progress = 0
    }

    private fun downloadDir(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "WaseemDownloader"
    )

    private fun openLastFile() {
        val file = lastDownloadedFile
        if (file == null || !file.exists()) {
            toast("الملف مو موجود، يمكن انحذف أو انتقل.")
            return
        }
        try {
            val uri: Uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file
            )
            val type = if (file.extension.equals("mp3", ignoreCase = true)) {
                "audio/mpeg"
            } else {
                "video/*"
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, type)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "افتح بـ…"))
        } catch (e: Exception) {
            toast("ما قدرنا نفتح الملف، افتحه من مجلد التنزيلات.")
        }
    }

    private fun arabicError(e: Exception): String {
        val msg = (e.message ?: "").lowercase()
        return when {
            "cancel" in msg || "destroy" in msg ->
                "تم إلغاء التنزيل."
            "unsupported url" in msg ->
                "هذا الرابط مو مدعوم. تأكد إنه رابط فيديو من يوتيوب أو فيسبوك أو إنستغرام أو تيك توك أو X."
            "private" in msg || "login" in msg || "sign in" in msg || "cookies" in msg ->
                "هذا الفيديو خاص أو يحتاج تسجيل دخول، ما نقدر ننزله."
            "unavailable" in msg || "removed" in msg || "not found" in msg || "404" in msg ->
                "الفيديو مو متاح، يمكن انحذف أو الرابط غلط."
            "age" in msg ->
                "هذا الفيديو مقيد بالعمر ويحتاج تسجيل دخول."
            "network" in msg || "timed out" in msg || "timeout" in msg ||
                "connection" in msg || "unable to download" in msg ->
                "مشكلة في الإنترنت. تأكد من الاتصال وحاول مرة ثانية."
            else ->
                "فشل التنزيل. جرّب تحديث محرك التنزيل من الزر تحت، أو جرّب جودة ثانية.\n(${e.message?.take(200) ?: ""})"
        }
    }

    private fun toast(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQUEST_STORAGE = 1001
    }
}
