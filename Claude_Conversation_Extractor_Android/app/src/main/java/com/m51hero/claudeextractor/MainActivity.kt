package com.m51hero.claudeextractor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.io.FileInputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.util.Base64

private data class Account(
    var id: String = UUID.randomUUID().toString(),
    var label: String = "",
    var email: String = "",
    var password: String = "",
    var status: String = "available",
    var resetAt: String = "",
    var resetNote: String = "",
    var priority: Int = 100,
    var active: Boolean = false
)

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var exportsDir: File
    private lateinit var topBar: LinearLayout
    private val prefs by lazy { getSharedPreferences("cx_secure", MODE_PRIVATE) }
    private val accounts = mutableListOf<Account>()
    private var bulkQueue = ArrayDeque<String>()
    private var bulkTotal = 0
    private var bulkDone = 0
    private var bulkRunning = false
    private var bulkOriginalUrl = ""
    private var currentLimit = JSONObject()
    private var limitHandling = false
    private var limitBulkStarted = false
    private var limitSaveBlocked = false
    private var lastSaveTime = 0L
    private var activeBulkUrl = ""
    private var pendingZip: File? = null
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusRefreshTask = object : Runnable { override fun run() { if (accounts.isNotEmpty()) refreshAccountStatuses(); statusHandler.postDelayed(this, 60000) } }
    private var autoSaveOnLimit = true

    companion object {
        private const val KEY_ALIAS = "ClaudeExtractorAccountKeyV1"
        private const val USER_SELECTOR = "[data-testid=\"user-message\"]"
        private const val ASSIST_SELECTOR = ".font-claude-response, .font-claude-message, [data-testid=\"assistant-message\"]"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportsDir = File(getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "Claude_Exports").apply { mkdirs() }
        loadAccounts()
        autoSaveOnLimit = prefs.getBoolean("auto_save_limit", true)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFF4F4F4.toInt()) }
        topBar = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(8, 6, 8, 4) }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        status = TextView(this).apply { text = "جاهز — الحفظ التلقائي مفعّل"; textSize = 12f; setTextColor(0xFF202020.toInt()); setPadding(5, 8, 5, 8) }
        row1.addView(status, LinearLayout.LayoutParams(0, -2, 1f))
        row1.addView(btn("حفظ الآن") { saveCurrent() })
        row1.addView(btn("الحسابات") { manageAccounts() })
        topBar.addView(row1)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(btn("تصدير كل المحادثات") { startBulkExport() }, LinearLayout.LayoutParams(0, -2, 1f))
        row2.addView(btn("المحفوظات") { showExports() }, LinearLayout.LayoutParams(0, -2, 1f))
        row2.addView(btn("تصدير ZIP") { exportZip() }, LinearLayout.LayoutParams(0, -2, 1f))
        row2.addView(btn("إيقاف") { cancelBulkExport() }, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(row2)
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(btn(if (autoSaveOnLimit) "الحفظ عند انتهاء الحد: ON" else "الحفظ عند انتهاء الحد: OFF") { toggleAutoSaveOnLimit() }, LinearLayout.LayoutParams(0, -2, 1f))
        row3.addView(btn("تشخيص الصفحة") { diagnosePage() }, LinearLayout.LayoutParams(0, -2, 1f))
        row3.addView(btn("تسجيل خروج يدوي") { manualLogout() }, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(row3)
        root.addView(topBar)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    val u = url.orEmpty()
                    if (isClaudeUrl(u)) {
                        injectEngine()
                        if (u.contains("/logout") && pendingAccountId != null) {
                            status.text = "جارٍ إنهاء جلسة الحساب السابق..."
                            web.postDelayed({ if (web.url.orEmpty().contains("/logout")) web.loadUrl("https://claude.ai/login") }, 1800)
                        } else if (u.contains("/login") || u.contains("/login?")) {
                            status.text = "صفحة تسجيل الدخول — سيتم تعبئة بيانات الحساب المختار إن توفرت؛ أكمل التحقق يدوياً"
                            autofillPendingAccount()
                        } else if (pendingAccountId != null && !u.contains("/chat/")) {
                            web.postDelayed({ if (pendingAccountId != null) web.loadUrl("https://claude.ai/login") }, 1200)
                        } else {
                            if (u.contains("/chat/")) pendingAccountId = null
                            status.text = if (bulkRunning) "تصدير جماعي: جارٍ فتح المحادثة" else "مراقبة المحادثة والحفظ التلقائي يعملان"
                            if (bulkRunning && activeBulkUrl == u) scheduleBulkCapture()
                        }
                    } else status.text = "صفحة خارج Claude — الالتقاط متوقف مؤقتاً"
                }
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(RecorderBridge(), "AndroidRecorder")
        }
        root.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        statusHandler.postDelayed(statusRefreshTask, 60000)
        web.loadUrl("https://claude.ai")
    }

    private fun btn(label: String, action: () -> Unit) = Button(this).apply {
        text = label; textSize = 10.5f; isAllCaps = false; setPadding(6, 2, 6, 2); setOnClickListener { action() }
    }

    private fun isClaudeUrl(raw: String): Boolean {
        return try { val h = Uri.parse(raw).host.orEmpty(); h == "claude.ai" || h.endsWith(".claude.ai") } catch (_: Exception) { false }
    }

    private fun injectEngine() {
        val engine = assets.open("extractor.js").bufferedReader().use { it.readText() }
        val recorder = assets.open("recorder.js").bufferedReader().use { it.readText() }
        web.evaluateJavascript(engine + "\n" + recorder, null)
    }

    private fun toggleAutoSaveOnLimit() {
        autoSaveOnLimit = !autoSaveOnLimit
        prefs.edit().putBoolean("auto_save_limit", autoSaveOnLimit).apply()
        status.text = if (autoSaveOnLimit) "الحفظ والتصدير عند انتهاء الحد مفعّلان" else "تنبيه انتهاء الحد فقط — لن يتم التبديل التلقائي"
        (topBar.getChildAt(2) as? LinearLayout)?.let { row -> (row.getChildAt(0) as? Button)?.text = if (autoSaveOnLimit) "الحفظ عند انتهاء الحد: ON" else "الحفظ عند انتهاء الحد: OFF" }
    }

    private fun diagnosePage() {
        web.evaluateJavascript("(()=>btoa(unescape(encodeURIComponent(JSON.stringify(window.__cx ? window.__cx.diagnose({userSel:'[data-testid=\"user-message\"]',assistSel:'.font-claude-response, .font-claude-message, [data-testid=\"assistant-message\"]',limitPatterns:[]}):{error:'extractor not loaded'})))))()") { raw ->
            try {
                val decoded = String(Base64.decode(raw?.trim('"') ?: "", Base64.DEFAULT), Charsets.UTF_8)
                val clip = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clip.setPrimaryClip(ClipData.newPlainText("Claude page diagnostics", decoded))
                AlertDialog.Builder(this).setTitle("تشخيص الصفحة").setMessage("تم إنشاء تقرير هيكل الصفحة ونسخه إلى الحافظة. لا يتضمن نص المحادثة.").setPositiveButton("إغلاق", null).show()
            } catch (e: Exception) { status.text = "تعذّر إنشاء التشخيص: ${e.message}" }
        }
    }

    private fun manualLogout() {
        AlertDialog.Builder(this).setTitle("تسجيل خروج يدوي").setMessage("سيتم فتح صفحة تسجيل الخروج في Claude. هل تريد المتابعة؟")
            .setPositiveButton("متابعة") { _, _ -> web.loadUrl("https://claude.ai/logout") }
            .setNegativeButton("إلغاء", null).show()
    }

    private fun saveCurrent() {
        if (!::web.isInitialized) return
        web.evaluateJavascript("window.__androidCxSave && window.__androidCxSave('manual')", null)
        status.text = "جارٍ جمع المحادثة وفحص اكتمالها..."
    }

    private inner class RecorderBridge {
        @JavascriptInterface fun onConversation(payload: String) { runOnUiThread {
            val result = savePayload(payload, if (bulkRunning) "bulk" else "auto")
            val warnings = result.optJSONArray("warnings")
            val unsaved = result.optJSONArray("unsaved")
            if (limitHandling && !bulkRunning) {
                if (!result.optBoolean("verified") || (warnings?.length() ?: 0) > 0 || (unsaved?.length() ?: 0) > 0) limitSaveBlocked = true
                if (!limitBulkStarted) { limitBulkStarted = true; startBulkExportForLimit() }
            }
            if (bulkRunning && web.url.orEmpty().contains("/chat/") && result.optBoolean("verified")) {
                bulkDone++
                if ((warnings?.length() ?: 0) > 0 || (unsaved?.length() ?: 0) > 0 || result.optBoolean("preserved_old")) limitSaveBlocked = limitSaveBlocked || limitHandling
                status.text = "التصدير الجماعي: $bulkDone/$bulkTotal — تم التحقق من الحفظ"
                openNextBulk()
            } else if (bulkRunning && web.url.orEmpty().contains("/chat/")) {
                status.text = "تعذّر التحقق من المحادثة الحالية؛ أوقفت التصدير الجماعي لحماية البيانات"
                if (limitHandling) {
                    limitSaveBlocked = true; bulkRunning = false; bulkQueue.clear()
                    if (bulkOriginalUrl.isNotBlank()) web.loadUrl(bulkOriginalUrl)
                    web.postDelayed({ finishLimitFlow("توقف التصدير بسبب فشل التحقق") }, 1800)
                } else cancelBulkExport()
            }
        } }
        @JavascriptInterface fun onStatus(message: String) { runOnUiThread { status.text = message } }
        @JavascriptInterface fun onLoginSubmitted() { runOnUiThread { pendingAccountId = null; status.text = "تم إرسال بيانات الدخول؛ أكمل أي تحقق إضافي يظهر." } }
        @JavascriptInterface fun onBulkLinks(payload: String) { runOnUiThread { handleBulkLinks(payload) } }
        @JavascriptInterface fun onEmptyConversation(url: String) { runOnUiThread {
            if (limitHandling) limitSaveBlocked = true
            if (bulkRunning && url == activeBulkUrl) { bulkDone++; status.text = "تخطّيت محادثة لم تظهر رسائلها؛ لا أعتبرها محفوظة"; openNextBulk() }
            else if (limitHandling && !limitBulkStarted) { limitBulkStarted = true; startBulkExportForLimit() }
        } }
        @JavascriptInterface fun onLimitDetected(payload: String) { runOnUiThread { handleLimit(payload) } }
    }

    private fun savePayload(payload: String, source: String): JSONObject {
        val result = JSONObject()
        try {
            val obj = JSONObject(payload)
            val messages = obj.optJSONArray("messages") ?: JSONArray()
            if (messages.length() == 0) { status.text = "لم تظهر رسائل قابلة للحفظ"; return result.put("verified", false) }
            val url = obj.optString("url", web.url.orEmpty())
            if (!isClaudeUrl(url) || !url.contains("/chat/")) return result.put("verified", false)
            val idMatch = Regex("/chat/([A-Za-z0-9_-]{8,})").find(Uri.parse(url).path.orEmpty())
            val chatId = idMatch?.groupValues?.get(1) ?: sha256(url).take(16)
            val title = safeName(obj.optString("title", "محادثة Claude"))
            val dir = findOrCreateChatDir(chatId, title)
            val blobs = obj.optJSONObject("blobs") ?: JSONObject()
            val unsaved = JSONArray()
            val savedAttachments = JSONArray()
            val messagesOut = JSONArray()
            var users = 0; var assistants = 0
            for (i in 0 until messages.length()) {
                val m = messages.optJSONObject(i) ?: continue
                val role = m.optString("role", "assistant")
                if (role == "user") users++ else assistants++
                val files = m.optJSONArray("files") ?: JSONArray()
                for (j in 0 until files.length()) {
                    val f = files.optJSONObject(j) ?: continue
                    val name = f.optString("name", "attachment")
                    val urlFile = f.optString("url", "")
                    val blob = if (urlFile.isNotBlank()) blobs.optJSONObject(urlFile) else null
                    val savedPath = persistBlob(blob, dir, name, urlFile)
                    val saved = savedPath != null
                    f.put("content_saved", saved).put("saved_file", savedPath ?: "")
                    val record = JSONObject().put("kind", "file").put("name", name).put("path", savedPath ?: "").put("saved", saved)
                    savedAttachments.put(record)
                    if (!saved) unsaved.put(JSONObject().put("message", i + 1).put("kind", "file").put("name", name))
                }
                val arts = m.optJSONArray("artifacts") ?: JSONArray()
                for (j in 0 until arts.length()) {
                    val a = arts.optJSONObject(j) ?: continue
                    val artName = a.optString("title", "Artifact")
                    val content = a.optString("content", "")
                    val artifactFile = File(dir, "artifacts/${safeName(artName)}.txt")
                    val saved = content.isNotBlank() && writeVerified(artifactFile, content)
                    a.put("content_saved", saved).put("saved_file", if (saved) artifactFile.relativeTo(dir).path else "")
                    savedAttachments.put(JSONObject().put("kind", "artifact").put("name", artName).put("path", if(saved) artifactFile.relativeTo(dir).path else "").put("saved", saved))
                    if (!saved) unsaved.put(JSONObject().put("message", i + 1).put("kind", "artifact").put("name", artName))
                }
                val images = m.optJSONArray("images") ?: JSONArray()
                for (j in 0 until images.length()) {
                    val im = images.optJSONObject(j) ?: continue
                    val src = im.optString("src", "")
                    val blob = if (src.isNotBlank()) blobs.optJSONObject(src) else null
                    val savedPath = persistBlob(blob, dir, "image_${i+1}_${j+1}", src)
                    val saved = savedPath != null
                    im.put("content_saved", saved).put("saved_file", savedPath ?: "")
                    if (!saved) unsaved.put(JSONObject().put("message", i + 1).put("kind", "image").put("name", im.optString("alt", "image")))
                }
                val copy = JSONObject(m.toString())
                messagesOut.put(copy)
            }
            val verify = obj.optJSONObject("verify") ?: JSONObject()
            val warnings = JSONArray()
            if (obj.optBoolean("gap") || verify.optBoolean("gapUp")) warnings.put("gap")
            if (obj.optBoolean("ambiguous") || verify.optBoolean("ambiguous")) warnings.put("ambiguous")
            if (verify.optBoolean("streaming")) warnings.put("still_streaming")
            if (!verify.optBoolean("firstOk", false)) warnings.put("first_not_confirmed")
            if (!verify.optBoolean("lastOk", false)) warnings.put("last_not_confirmed")
            if (verify.has("consistent") && !verify.optBoolean("consistent")) warnings.put("passes_differ")
            if (unsaved.length() > 0) warnings.put("attachments_not_saved")
            val content = JSONObject().put("title", obj.optString("title", "Claude conversation"))
                .put("url", url).put("captured_at", obj.optString("captured_at", ""))
                .put("messages", messagesOut).put("attachments", savedAttachments)
                .put("verification", verify).put("warnings", warnings)
            val oldMetaFile = File(dir, "meta.json")
            var oldMeta = JSONObject()
            if (oldMetaFile.exists()) try { oldMeta = JSONObject(oldMetaFile.readText()) } catch (_: Exception) {}
            val oldHashes = oldMeta.optJSONArray("message_text_hashes") ?: JSONArray()
            val newHashes = JSONArray()
            for (i in 0 until messagesOut.length()) newHashes.put(sha256(messagesOut.getJSONObject(i).optString("role") + "|" + messagesOut.getJSONObject(i).optString("text")))
            val olderNotLoaded = oldHashes.length() > newHashes.length()
            if (olderNotLoaded) warnings.put("older_not_loaded")
            val digest = sha256(content.toString(2).toByteArray(Charsets.UTF_8))
            val md = buildMarkdown(content, warnings)
            if (olderNotLoaded && oldHashes.length() > newHashes.length()) {
                val revisions = File(dir, "revisions").apply { mkdirs() }
                writeVerified(File(revisions, "partial_${System.currentTimeMillis()}.json"), content.toString(2))
                val preserved = verifySaved(dir)
                status.text = "المسح الحالي لم يُظهر كل الرسائل المحفوظة سابقاً؛ احتفظت بالنسخة الأقدم ولم أستبدلها"
                return result.put("verified", preserved).put("count", messagesOut.length()).put("preserved_old", true)
                    .put("warnings", warnings).put("unsaved", unsaved).put("folder", dir.absolutePath)
            }
            val txt = buildText(content)
            val links = buildLinks(messagesOut)
            val manifest = JSONObject()
            writeVerified(File(dir, "conversation.json"), content.toString(2), manifest)
            writeVerified(File(dir, "conversation.md"), md, manifest)
            writeVerified(File(dir, "conversation.txt"), txt, manifest)
            val linksFile = File(dir, "links.txt")
            if (links.isNotBlank()) writeVerified(linksFile, links, manifest) else linksFile.delete()
            val unsavedFile = File(dir, "attachments_not_saved.txt")
            if (unsaved.length() > 0) writeVerified(unsavedFile, renderUnsaved(unsaved), manifest) else unsavedFile.delete()
            val manifestKeys = dir.walkTopDown().filter { it.isFile && it.name != "meta.json" && !it.name.endsWith(".tmp") }.toList()
            manifestKeys.forEach { f -> manifest.put(f.relativeTo(dir).path.replace('\\','/'), sha256(f.readBytes())) }
            val meta = JSONObject().put("chat_id", chatId).put("title", content.optString("title"))
                .put("url", url).put("message_count", messagesOut.length()).put("user_count", users)
                .put("assistant_count", assistants).put("content_hash", digest).put("content_hash_algo", "SHA-256")
                .put("verification", verify).put("warnings", warnings).put("completeness", if (warnings.length() == 0) "complete" else "partial")
                .put("files", manifest).put("message_text_hashes", newHashes)
                .put("first_saved", oldMeta.optString("first_saved", now())).put("last_saved", now())
                .put("source", "Android WebView; Windows V2 extractor engine")
            writeVerified(File(dir, "meta.json"), meta.toString(2))
            val verified = verifySaved(dir)
            result.put("verified", verified).put("count", messagesOut.length()).put("folder", dir.absolutePath)
                .put("warnings", warnings).put("unsaved", unsaved).put("digest", digest)
            if (verified) {
                status.text = "حُفظت ${messagesOut.length()} رسالة — ${if (warnings.length() == 0) "الاكتمال مؤكد" else "تحذيرات: ${warnings.length()}"}"
                lastSaveTime = System.currentTimeMillis()
            } else status.text = "الحفظ تم لكن فشل التحقق من سلامة الملفات — لن أسمح بالتبديل"
            return result
        } catch (e: Exception) {
            status.text = "فشل الحفظ: ${e.message ?: e.javaClass.simpleName}"
            return result.put("verified", false).put("error", e.toString())
        }
    }

    private fun containsOrderedHashes(shorter: JSONArray, longer: JSONArray): Boolean {
        if (shorter.length() == 0) return true
        var i = 0
        for (j in 0 until longer.length()) if (shorter.optString(i) == longer.optString(j)) { i++; if (i == shorter.length()) return true }
        return false
    }

    private fun findOrCreateChatDir(id: String, title: String): File {
        exportsDir.listFiles()?.filter { it.isDirectory }?.forEach { d ->
            val meta = File(d, "meta.json")
            if (meta.exists()) try { if (JSONObject(meta.readText()).optString("chat_id") == id) return d } catch (_: Exception) {}
        }
        return File(exportsDir, "${title}_${id.take(8)}").apply { mkdirs() }
    }

    private fun persistBlob(blob: JSONObject?, dir: File, preferred: String, source: String): String? {
        if (blob == null || blob.optString("b64").isBlank()) return null
        return try {
            val bytes = Base64.decode(blob.getString("b64"), Base64.DEFAULT)
            val ext = extension(blob.optString("mime"), source)
            val folder = File(dir, "attachments").apply { mkdirs() }
            val name = "${sha256(bytes).take(16)}$ext"
            val file = File(folder, name)
            file.writeBytes(bytes)
            if (sha256(file.readBytes()) == sha256(bytes)) file.relativeTo(dir).path.replace('\\','/') else null
        } catch (_: Exception) { null }
    }

    private fun extension(mime: String, src: String): String {
        return when (mime.substringBefore(';').lowercase(Locale.US)) {
            "image/png" -> ".png"; "image/jpeg", "image/jpg" -> ".jpg"; "image/gif" -> ".gif"
            "image/webp" -> ".webp"; "image/svg+xml" -> ".svg"; "application/pdf" -> ".pdf"
            "text/plain" -> ".txt"; "application/zip" -> ".zip"
            else -> Regex("\\.(pdf|txt|zip|png|jpe?g|gif|webp)(?:\\?|$)", RegexOption.IGNORE_CASE).find(src)?.value?.substringBefore('?') ?: ".bin"
        }
    }

    private fun writeVerified(file: File, text: String, manifest: JSONObject? = null): Boolean {
        file.parentFile?.mkdirs()
        val bytes = text.toByteArray(Charsets.UTF_8)
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(bytes)
        if (sha256(tmp.readBytes()) != sha256(bytes)) return false
        if (!tmp.renameTo(file)) { file.writeBytes(bytes); tmp.delete() }
        val ok = file.exists() && sha256(file.readBytes()) == sha256(bytes)
        if (ok && manifest != null) manifest.put(file.name, sha256(bytes))
        return ok
    }

    private fun verifySaved(dir: File): Boolean {
        return try {
            val jsonFile = File(dir, "conversation.json"); val mdFile = File(dir, "conversation.md"); val metaFile = File(dir, "meta.json")
            if (!jsonFile.exists() || !mdFile.exists() || !metaFile.exists()) return false
            val data = JSONObject(jsonFile.readText()); val meta = JSONObject(metaFile.readText())
            val msgs = data.optJSONArray("messages") ?: return false
            if (msgs.length() == 0 || meta.optInt("message_count") != msgs.length()) return false
            val stored = meta.optString("content_hash")
            if (stored.isBlank() || sha256(jsonFile.readBytes()) != stored) return false
            // File-level hashes are independently checked for every item listed in the manifest.
            val files = meta.optJSONObject("files") ?: return false
            val keys = files.keys()
            while (keys.hasNext()) {
                val rel = keys.next()
                val f = File(dir, rel)
                if (!f.exists() || sha256(f.readBytes()) != files.optString(rel)) return false
            }
            true
        } catch (_: Exception) { false }
    }

    private fun buildMarkdown(data: JSONObject, warnings: JSONArray): String = buildString {
        append("# ").append(data.optString("title")).append("\n\n")
        append("الرابط: ").append(data.optString("url")).append("\n\n")
        val messages = data.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            append("## ").append(if (m.optString("role") == "user") "أنت" else "Claude").append("\n\n")
            append(m.optString("md").ifBlank { m.optString("text") }).append("\n\n---\n\n")
        }
        if (warnings.length() > 0) append("\n## تحذيرات الاكتمال\n\n").append(warnings.toString())
    }

    private fun buildText(data: JSONObject): String = buildString {
        append(data.optString("title")).append("\n").append(data.optString("url")).append("\n\n")
        val messages = data.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until messages.length()) { val m = messages.optJSONObject(i) ?: continue; append(if (m.optString("role") == "user") "أنت" else "Claude").append(":\n").append(m.optString("text")).append("\n\n") }
    }

    private fun buildLinks(messages: JSONArray): String = buildString {
        for (i in 0 until messages.length()) {
            val links = messages.optJSONObject(i)?.optJSONArray("links") ?: continue
            for (j in 0 until links.length()) append(links.optJSONObject(j)?.optString("href") ?: links.optString(j)).append('\n')
        }
    }

    private fun renderUnsaved(items: JSONArray): String = buildString {
        append("العناصر التالية لم يُحفظ محتواها، حُفظ اسمها فقط.\n\n")
        for (i in 0 until items.length()) { val o = items.optJSONObject(i) ?: continue; append("رسالة ").append(o.optInt("message")).append(" — ").append(o.optString("kind")).append(" — ").append(o.optString("name")).append('\n') }
    }

    private fun safeName(value: String): String = value.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim().trim('.').take(60).ifBlank { "Claude_Conversation" }
    private fun sha256(value: String): String = sha256(value.toByteArray(Charsets.UTF_8))
    private fun sha256(value: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
    private fun now(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date())

    // ------------------------------ Bulk export of sidebar conversations
    private fun startBulkExport() {
        if (bulkRunning) { status.text = "التصدير الجماعي يعمل بالفعل"; return }
        bulkOriginalUrl = web.url.orEmpty()
        status.text = "جارٍ جمع روابط المحادثات الظاهرة في الشريط الجانبي..."
        web.evaluateJavascript("window.__androidCxRequestBulkLinks && window.__androidCxRequestBulkLinks()", null)
    }

    private fun handleBulkLinks(payload: String) {
        try {
            val parsed = JSONArray(payload)
            val links = mutableListOf<String>()
            for (i in 0 until parsed.length()) {
                val u = parsed.optString(i)
                if (u.contains("claude.ai/chat/")) links.add(u)
            }
            val current = web.url.orEmpty()
            bulkQueue = ArrayDeque(links.distinct().filter { it != current })
            bulkTotal = bulkQueue.size; bulkDone = 0
            if (limitHandling) {
                if (bulkQueue.isEmpty()) finishLimitFlow()
                else { bulkRunning = true; status.text = "بدأ حفظ المحادثات قبل تبديل الحساب: $bulkTotal"; openNextBulk() }
            } else if (bulkQueue.isEmpty()) {
                status.text = "لم أجد محادثات قديمة إضافية ظاهرة في الشريط الجانبي"
            } else {
                bulkRunning = true
                status.text = "بدأ التصدير الجماعي: ${bulkTotal} محادثة"
                openNextBulk()
            }
        } catch (e: Exception) {
            if (limitHandling) finishLimitFlow("تعذّر قراءة روابط المحادثات: ${e.message}")
            else status.text = "تعذّر قراءة روابط المحادثات: ${e.message}"
        }
    }

    private fun openNextBulk() {
        if (!bulkRunning) return
        if (bulkQueue.isEmpty()) {
            bulkRunning = false
            status.text = "انتهى التصدير الجماعي: ${bulkDone}/${bulkTotal} محادثة. جارٍ الرجوع للمحادثة الأصلية."
            if (bulkOriginalUrl.isNotBlank()) web.loadUrl(bulkOriginalUrl)
            if (limitHandling) web.postDelayed({ finishLimitFlow() }, 1800)
            return
        }
        activeBulkUrl = bulkQueue.removeFirst()
        web.loadUrl(activeBulkUrl)
    }

    private fun scheduleBulkCapture() {
        web.postDelayed({
            if (!bulkRunning) return@postDelayed
            web.evaluateJavascript("window.__androidCxSave && window.__androidCxSave('bulk')", null)
            // onConversation callback advances the queue after save+verification.
        }, 2600)
    }

    private fun cancelBulkExport() {
        if (!bulkRunning) { status.text = "لا يوجد تصدير جماعي قيد التشغيل"; return }
        bulkRunning = false; bulkQueue.clear(); status.text = "تم إيقاف التصدير الجماعي"
        if (limitHandling) {
            limitSaveBlocked = true
            if (bulkOriginalUrl.isNotBlank()) web.loadUrl(bulkOriginalUrl)
            web.postDelayed({ finishLimitFlow("أوقف المستخدم التصدير الجماعي") }, 1800)
        } else if (bulkOriginalUrl.isNotBlank()) web.loadUrl(bulkOriginalUrl)
    }

    // ------------------------------ Limit handling and account switching
    private fun handleLimit(payload: String) {
        if (limitHandling) return
        if (!autoSaveOnLimit) { status.text = "تم اكتشاف انتهاء الحد؛ الحفظ والتبديل التلقائي متوقفان حسب الإعداد"; return }
        limitHandling = true
        limitBulkStarted = false
        limitSaveBlocked = false
        try { currentLimit = JSONObject(payload) } catch (_: Exception) { currentLimit = JSONObject() }
        status.text = "تم اكتشاف انتهاء الحد — حفظ المحادثة والتحقق منها أولاً"
        web.evaluateJavascript("window.__androidCxSave && window.__androidCxSave('manual')", null)
        // Fallback in case the current page has no extractable message or the bridge does not respond.
        web.postDelayed({ if (limitHandling && !limitBulkStarted) { limitSaveBlocked = true; limitBulkStarted = true; startBulkExportForLimit() } }, 90000)
    }

    private fun startBulkExportForLimit() {
        bulkOriginalUrl = web.url.orEmpty()
        web.evaluateJavascript("window.__androidCxRequestBulkLinks && window.__androidCxRequestBulkLinks()", null)
    }

    private fun finishLimitFlow(extra: String = "") {
        bulkRunning = false
        val active = accounts.firstOrNull { it.active }
        if (active != null) {
            active.status = "exhausted"
            val resetRaw = currentLimit.optString("resets", "")
            val reset = parseReset(resetRaw)
            active.resetAt = reset ?: ""
            active.resetNote = if (reset == null) resetRaw else ""
            saveAccounts()
        }
        val candidate = if (active == null) null else accounts.filter { !it.active && it.status == "available" }.sortedWith(compareBy<Account> { it.priority }.thenBy { it.label }).firstOrNull()
        if (bulkOriginalUrl.isNotBlank() && web.url != bulkOriginalUrl) web.loadUrl(bulkOriginalUrl)
        if (limitSaveBlocked) {
            status.text = "لم يتم اقتراح تبديل الحساب لأن اكتمال حفظ محادثة واحدة أو أكثر غير مؤكد. راجع ملفات attachments_not_saved والتحذيرات. $extra"
            limitHandling = false
            return
        }
        if (candidate == null) {
            status.text = "انتهى الحد وتم حفظ ما أمكن. لا يوجد حساب بديل متاح. $extra"
            limitHandling = false
            return
        }
        AlertDialog.Builder(this).setTitle("انتهى الحد اليومي")
            .setMessage("تم حفظ المحادثات والتحقق من الملفات. الحساب البديل المقترح: ${candidate.label.ifBlank { candidate.email }}\nالأولوية: ${candidate.priority}\n\nهل توافق على الانتقال؟")
            .setPositiveButton("موافقة والانتقال") { _, _ -> switchToAccount(candidate) }
            .setNegativeButton("إلغاء") { _, _ -> status.text = "تم حفظ المحادثات. لم يتم تبديل الحساب."; limitHandling = false }
            .setOnCancelListener { limitHandling = false }.show()
    }

    private fun switchToAccount(account: Account) {
        accounts.forEach { it.active = it.id == account.id }
        saveAccounts()
        pendingAccountId = account.id
        status.text = "جارٍ تسجيل خروج الحساب السابق بعد التحقق من الحفظ، ثم فتح الحساب البديل. CAPTCHA والتحقق الثنائي بيدك."
        web.loadUrl("https://claude.ai/logout")
    }

    private var pendingAccountId: String? = null
    private fun autofillPendingAccount() {
        val id = pendingAccountId ?: return
        val account = accounts.firstOrNull { it.id == id } ?: return
        val email = JSONObject.quote(account.email); val password = JSONObject.quote(account.password)
        val js = """(async()=>{const wait=ms=>new Promise(r=>setTimeout(r,ms));const fill=(el,v)=>{if(!el)return;el.focus();el.value=v;el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));};let e=document.querySelector('input[type=email],input[name=email],input[autocomplete=username]');let p=document.querySelector('input[type=password],input[autocomplete=current-password]');if(e)fill(e,$email);if(!p){const b=document.querySelector('button[type=submit]');if(b)b.click();await wait(6500);p=document.querySelector('input[type=password],input[autocomplete=current-password]');}if(p){fill(p,$password);const b=document.querySelector('button[type=submit]');if(b){b.click();AndroidRecorder.onLoginSubmitted();AndroidRecorder.onStatus('تم إرسال بيانات الدخول. إذا ظهر CAPTCHA أو تحقق ثنائي، أكمله يدوياً.');}else AndroidRecorder.onStatus('تمت تعبئة البيانات؛ اضغط زر تسجيل الدخول يدوياً.');}else AndroidRecorder.onStatus('لم يظهر حقل كلمة المرور؛ أكمل تسجيل الدخول يدوياً.');})()"""
        web.postDelayed({ web.evaluateJavascript(js, null) }, 1400)
        limitHandling = false
    }

    private fun parseReset(raw: String): String? {
        if (raw.isBlank()) return null
        val now = System.currentTimeMillis()
        try { val parsed = java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli(); return if (parsed > now) java.time.Instant.ofEpochMilli(parsed).toString() else null } catch (_: Exception) {}
        try { val parsed = java.time.LocalDateTime.parse(raw).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli(); return if (parsed > now) java.time.Instant.ofEpochMilli(parsed).toString() else null } catch (_: Exception) {}
        val m = Regex("(?i)^in\\s+(\\d+)\\s*(minutes?|mins?|m|hours?|hrs?|h|days?|d)$").matchEntire(raw.trim())
        if (m != null) {
            val n = m.groupValues[1].toLong(); val u = m.groupValues[2].lowercase(Locale.US)
            val ms = n * when { u.startsWith("m") -> 60000L; u.startsWith("h") -> 3600000L; else -> 86400000L }
            return java.time.Instant.ofEpochMilli(now + ms).toString()
        }
        for (pattern in listOf("h:mm a", "h a", "HH:mm")) try {
            val fmt = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
            val d = fmt.parse(raw) ?: continue
            val cal = java.util.Calendar.getInstance(); val parsedCal = java.util.Calendar.getInstance().apply { time = d }
            cal.set(java.util.Calendar.HOUR_OF_DAY, parsedCal.get(java.util.Calendar.HOUR_OF_DAY)); cal.set(java.util.Calendar.MINUTE, parsedCal.get(java.util.Calendar.MINUTE)); cal.set(java.util.Calendar.SECOND, 0)
            if (cal.timeInMillis <= now) cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
            return java.time.Instant.ofEpochMilli(cal.timeInMillis).toString()
        } catch (_: Exception) {}
        return null
    }

    // ------------------------------ Encrypted account store (Android Keystore AES-GCM)
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }

    private fun encrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val all = Base64.decode(value, Base64.DEFAULT); val iv = all.copyOfRange(0, 12); val encrypted = all.copyOfRange(12, all.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun saveAccounts() {
        val arr = JSONArray()
        accounts.forEach { a -> arr.put(JSONObject().put("id",a.id).put("label",a.label).put("email",a.email).put("password",a.password)
            .put("status",a.status).put("reset_at",a.resetAt).put("reset_note",a.resetNote).put("priority",a.priority).put("active",a.active)) }
        try { prefs.edit().putString("accounts_enc", encrypt(arr.toString())).apply() }
        catch (e: Exception) { status.text = "فشل تشفير الحسابات: ${e.message}" }
    }

    private fun loadAccounts() {
        accounts.clear()
        val encrypted = prefs.getString("accounts_enc", null) ?: return
        try {
            val arr = JSONArray(decrypt(encrypted))
            for (i in 0 until arr.length()) { val o = arr.getJSONObject(i); accounts.add(Account(o.optString("id"),o.optString("label"),o.optString("email"),o.optString("password"),o.optString("status","available"),o.optString("reset_at"),o.optString("reset_note"),o.optInt("priority",100),o.optBoolean("active"))) }
        } catch (e: Exception) { Toast.makeText(this, "تعذّر فك تشفير الحسابات على هذا الجهاز", Toast.LENGTH_LONG).show() }
        refreshAccountStatuses()
    }

    private fun refreshAccountStatuses() {
        var changed = false
        val nowMs = System.currentTimeMillis()
        accounts.filter { it.status == "exhausted" && it.resetAt.isNotBlank() }.forEach { a ->
            try {
                val resetMs = try { java.time.Instant.parse(a.resetAt).toEpochMilli() } catch (_: Exception) { java.time.OffsetDateTime.parse(a.resetAt).toInstant().toEpochMilli() }
                if (resetMs <= nowMs) { a.status = "available"; a.resetAt = ""; a.resetNote = ""; changed = true }
            } catch (_: Exception) { }
        }
        if (changed) saveAccounts()
    }

    private fun manageAccounts() {
        val names = accounts.sortedWith(compareBy<Account> { it.priority }.thenBy { it.label }).map { "${if(it.active) "● " else ""}${it.label.ifBlank { it.email }} — ${it.status} — أولوية ${it.priority}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("إدارة الحسابات المشفّرة")
            .setItems(names) { _, which -> accountActions(accounts.sortedWith(compareBy<Account> { it.priority }.thenBy { it.label })[which]) }
            .setPositiveButton("إضافة حساب") { _, _ -> editAccount(null) }
            .setNeutralButton("حالة الحسابات") { _, _ -> showAccountStatus() }
            .setNegativeButton("إغلاق", null).show()
    }

    private fun accountActions(a: Account) {
        val options = arrayOf("تعديل الحساب", "تعيينه نشطاً", "تغيير الأولوية", "حذف الحساب")
        AlertDialog.Builder(this).setTitle(a.label.ifBlank { a.email }).setItems(options) { _, which -> when(which) {
            0 -> editAccount(a); 1 -> { accounts.forEach { it.active = it.id == a.id }; saveAccounts(); manageAccounts() }
            2 -> changePriority(a); 3 -> AlertDialog.Builder(this).setMessage("حذف الحساب؟").setPositiveButton("حذف") { _, _ -> accounts.removeAll { it.id == a.id }; saveAccounts(); manageAccounts() }.setNegativeButton("إلغاء",null).show()
        } }.setNegativeButton("رجوع") { _, _ -> manageAccounts() }.show()
    }

    private fun editAccount(existing: Account?) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(22, 8, 22, 0) }
        fun field(hintText: String, value: String = "", password: Boolean = false): EditText = EditText(this).apply { hint = hintText; setText(value); if(password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val label = field("اسم تعريفي", existing?.label.orEmpty()); val email = field("البريد الإلكتروني", existing?.email.orEmpty()); val pass = field("كلمة المرور", existing?.password.orEmpty(), true); val priority = field("الأولوية — الرقم الأقل أولاً", (existing?.priority ?: 100).toString())
        box.addView(label); box.addView(email); box.addView(pass); box.addView(priority)
        AlertDialog.Builder(this).setTitle(if(existing == null) "إضافة حساب" else "تعديل الحساب")
            .setMessage("كلمة المرور تُشفّر باستخدام Android Keystore على هذا الجهاز. CAPTCHA والتحقق الثنائي لا يتم تجاوزهما.")
            .setView(box).setPositiveButton("حفظ") { _, _ ->
                val p = priority.text.toString().toIntOrNull() ?: 100
                val a = existing ?: Account()
                a.label = label.text.toString().trim(); a.email = email.text.toString().trim(); a.password = pass.text.toString(); a.priority = p
                if (a.email.isBlank()) { Toast.makeText(this,"البريد مطلوب",Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                if (existing == null) accounts.add(a)
                saveAccounts(); manageAccounts()
            }.setNegativeButton("إلغاء", null).show()
    }

    private fun changePriority(a: Account) {
        val input = EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; setText(a.priority.toString()) }
        AlertDialog.Builder(this).setTitle("أولوية الحساب").setView(input).setPositiveButton("حفظ") { _, _ -> a.priority = input.text.toString().toIntOrNull() ?: a.priority; saveAccounts(); manageAccounts() }.setNegativeButton("إلغاء",null).show()
    }

    private fun showAccountStatus() {
        if (accounts.isEmpty()) { Toast.makeText(this,"لا توجد حسابات",Toast.LENGTH_SHORT).show(); return }
        val text = accounts.sortedWith(compareBy<Account> { it.priority }.thenBy { it.label }).joinToString("\n\n") { a -> "${if(a.active) "● نشط" else "○"} ${a.label.ifBlank { a.email }}\n${a.email}\nالحالة: ${a.status}\nالأولوية: ${a.priority}\nالتجدد: ${a.resetAt.ifBlank { a.resetNote.ifBlank { "غير معروف" } }}" }
        AlertDialog.Builder(this).setTitle("حالة الحسابات").setMessage(text).setPositiveButton("إغلاق",null).show()
    }

    private fun exportZip() {
        try {
            val dirs = exportsDir.listFiles()?.filter { it.isDirectory } ?: emptyList()
            if (dirs.isEmpty()) { Toast.makeText(this, "لا توجد محادثات لتصديرها", Toast.LENGTH_SHORT).show(); return }
            val zip = File(cacheDir, "Claude_Exports_${System.currentTimeMillis()}.zip")
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                dirs.forEach { dir ->
                    dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.forEach { file ->
                        val rel = file.relativeTo(exportsDir).path.replace('\\','/')
                        out.putNextEntry(ZipEntry(rel))
                        FileInputStream(file).use { input -> input.copyTo(out) }
                        out.closeEntry()
                    }
                }
            }
            pendingZip = zip
            val intent = android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
                type = "application/zip"
                putExtra(android.content.Intent.EXTRA_TITLE, zip.name)
            }
            startActivityForResult(intent, 912)
        } catch (e: Exception) { Toast.makeText(this, "فشل تجهيز ZIP: ${e.message}", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Deprecated in Android API; retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 912 && resultCode == RESULT_OK && data?.data != null) {
            try {
                val source = pendingZip ?: return
                contentResolver.openOutputStream(data.data!!)?.use { out -> source.inputStream().use { it.copyTo(out) } }
                Toast.makeText(this, "تم تصدير ملف ZIP", Toast.LENGTH_LONG).show()
            } catch (e: Exception) { Toast.makeText(this, "فشل تصدير ZIP: ${e.message}", Toast.LENGTH_LONG).show() }
            finally { pendingZip?.delete(); pendingZip = null }
        } else if (requestCode == 912) { pendingZip?.delete(); pendingZip = null }
    }

    private fun showExports() {
        val dirs = exportsDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (dirs.isEmpty()) { Toast.makeText(this,"لا توجد محادثات محفوظة بعد",Toast.LENGTH_SHORT).show(); return }
        AlertDialog.Builder(this).setTitle("المحادثات المحفوظة (${dirs.size})").setItems(dirs.map { it.name }.toTypedArray()) { _, which ->
            val d = dirs[which]; val meta = File(d,"meta.json"); val count = try { JSONObject(meta.readText()).optInt("message_count") } catch (_:Exception) { 0 }
            val files = arrayOf("فتح ملخص المحادثة", "نسخ مسار المجلد", "التحقق من سلامة الحفظ")
            AlertDialog.Builder(this).setTitle(d.name).setMessage("الرسائل: $count\nالمسار: ${d.absolutePath}")
                .setItems(files) { _, action -> when(action) {
                    0 -> { val f=File(d,"conversation.md"); AlertDialog.Builder(this).setTitle("ملخص المحادثة").setMessage(if(f.exists()) f.readText().take(12000) else "لا يوجد ملف").setPositiveButton("إغلاق",null).show() }
                    1 -> { val cm=getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager; cm.setPrimaryClip(ClipData.newPlainText("path",d.absolutePath)); Toast.makeText(this,"تم نسخ المسار",Toast.LENGTH_SHORT).show() }
                    2 -> Toast.makeText(this,if(verifySaved(d)) "التحقق ناجح — SHA-256 سليم" else "فشل التحقق من سلامة الملفات",Toast.LENGTH_LONG).show()
                } }.setNegativeButton("إغلاق",null).show()
        }.setNegativeButton("إغلاق",null).show()
    }

    override fun onResume() { super.onResume(); if (accounts.isNotEmpty()) refreshAccountStatuses(); statusHandler.removeCallbacks(statusRefreshTask); statusHandler.postDelayed(statusRefreshTask, 60000) }
    override fun onDestroy() { statusHandler.removeCallbacks(statusRefreshTask); if (::web.isInitialized) { web.removeJavascriptInterface("AndroidRecorder"); web.destroy() }; super.onDestroy() }

    override fun onBackPressed() { if (::web.isInitialized && web.canGoBack()) web.goBack() else super.onBackPressed() }
}
