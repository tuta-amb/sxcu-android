package app.sxcu

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.Locale
import java.util.UUID

internal enum class FollowUp { NONE, SHARE, QR }
internal data class Tasks(val shorten: Boolean = false, val copy: Boolean = false, val followUp: FollowUp = FollowUp.NONE)
internal data class ProfileRecord(val id: String, val raw: String, val profile: Profile)
internal data class PickedFile(val uri: Uri, val name: String, val mime: String?, val length: Long)
internal enum class InputTab(val title: String) { FILE("File"), TEXT("Text"), URL("URL") }
internal data class ResultLink(val url: String, val shortened: Boolean, val warning: String? = null)
internal data class AutoEffect(val link: String, val copy: Boolean, val share: Boolean)

internal class AppModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("uploaders", 0)
    private val resolver = app.contentResolver
    private val uploader = Uploader()
    private var work: Job? = null
    private var promptAnswer: CompletableDeferred<String>? = null
    var prompt by mutableStateOf<Prompt?>(null)
        private set
    var profiles by mutableStateOf(emptyList<ProfileRecord>())
        private set
    var profilesLoaded by mutableStateOf(false)
        private set
    var selection by mutableStateOf(Destination.entries.associateWith { prefs.getString("dest_${it.name}", null) })
        private set
    var tasks by mutableStateOf(Tasks(prefs.getBoolean("shorten", false), prefs.getBoolean("copy", false),
        FollowUp.entries.firstOrNull { it.name == prefs.getString("follow_up", "") } ?: FollowUp.NONE))
        private set
    var tab by mutableStateOf(InputTab.FILE)
    var picked by mutableStateOf<PickedFile?>(null)
        private set
    var documentKind by mutableStateOf(Destination.FILE)
    var text by mutableStateOf("")
    var url by mutableStateOf("")
    var result by mutableStateOf<ResultLink?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var managing by mutableStateOf(false)
    var qr by mutableStateOf(false)
    var pendingEffect by mutableStateOf<AutoEffect?>(null)
        private set
    var jumpToInput by mutableStateOf(0)
        private set
    var shareInput by mutableStateOf(false)
        private set
    var hasHandledLaunchIntent = false
    private val loading = viewModelScope.launch {
        profiles = withContext(Dispatchers.IO) { loadProfiles() }
        profilesLoaded = true
    }

    private fun loadProfiles(): List<ProfileRecord> = prefs.getString("profiles", null)?.let { stored ->
        try {
            com.google.gson.JsonParser.parseString(stored).asJsonObject.entrySet().mapNotNull { (id, value) ->
                runCatching { ProfileRecord(id, value.asString, Profile.parse(value.asString)) }.getOrNull()
            }
        } catch (_: Exception) { emptyList() }
    } ?: emptyList()

    fun selected(kind: Destination): ProfileRecord? = profiles.firstOrNull { it.id == selection[kind] && it.profile.supports(kind) }
    fun choose(kind: Destination, id: String?) {
        selection = selection + (kind to id)
        prefs.edit().putString("dest_${kind.name}", id).apply()
    }
    fun changeTasks(value: Tasks) {
        tasks = value
        prefs.edit().putBoolean("shorten", value.shorten).putBoolean("copy", value.copy)
            .putString("follow_up", value.followUp.name).apply()
    }
    private suspend fun store(next: List<ProfileRecord>) {
        val json = com.google.gson.JsonObject().apply { next.forEach { addProperty(it.id, it.raw) } }.toString()
        withContext(NonCancellable) {
            val saved = withContext(Dispatchers.IO) { prefs.edit().putString("profiles", json).commit() }
            requireConfig(saved, "Couldn't save profiles to device storage.")
            profiles = next
        }
    }
    fun import(uri: Uri, replace: String?) = task {
        val record = withContext(Dispatchers.IO) {
            requireConfig(uri.scheme == "content", "Select a document from Android's file picker.")
            val data = (resolver.openInputStream(uri) ?: throw FileNotFoundException()).use {
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = it.read(buffer)
                    if (read < 0) break
                    requireConfig(bytes.size() + read <= Profile.MAX_BYTES, "The SXCU is larger than 512 KB.")
                    bytes.write(buffer, 0, read)
                }
                bytes.toByteArray()
            }
            val sxcu = decodeText(data)
            ProfileRecord(replace ?: UUID.randomUUID().toString(), sxcu, Profile.parse(sxcu))
        }
        if (replace != null) {
            val old = profiles.firstOrNull { it.id == replace } ?: throw UploaderError("This profile no longer exists.")
            if (old.profile.originLabel != record.profile.originLabel) {
                ask(Prompt.Change(old.profile.originLabel, record.profile.originLabel))
            }
            store(profiles.map { if (it.id == replace) record else it })
            Destination.entries.filter { selection[it] == replace && !record.profile.supports(it) }.forEach { choose(it, null) }
        } else {
            requireConfig(profiles.size < 40, "Remove an existing SXCU before importing more than 40 profiles.")
            store(profiles + record)
            Destination.entries.filter { selection[it] == null && record.profile.preferred(it) && record.profile.supports(it) }
                .forEach { choose(it, record.id) }
        }
    }
    fun delete(id: String) = task {
        store(profiles.filterNot { it.id == id })
        Destination.entries.filter { selection[it] == id }.forEach { choose(it, null) }
    }

    private suspend fun describe(uri: Uri, fallbackMime: String?): PickedFile = withContext(Dispatchers.IO) {
        requireConfig(uri.scheme == "content", "Only files shared through Android's document providers are supported.")
        var name: String? = null
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                it.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { col -> col >= 0 }?.let { col -> name = it.getString(col) }
                it.getColumnIndex(OpenableColumns.SIZE).takeIf { col -> col >= 0 && !it.isNull(col) }?.let { col -> size = it.getLong(col) }
            }
        }
        val label = name.orEmpty().substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }.take(200).ifBlank { "upload" }
        val mime = resolver.getType(uri)?.takeUnless { it == "application/octet-stream" }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(label.substringAfterLast('.', "").lowercase(Locale.ROOT))
            ?: fallbackMime?.takeUnless { '*' in it }
        PickedFile(uri, label, mime, size)
    }
    fun pick(uri: Uri) = task {
        val found = describe(uri, null)
        setFile(found)
        shareInput = false
    }
    private fun setFile(file: PickedFile) {
        picked = file
        documentKind = if (file.mime?.startsWith("image/") == true) Destination.IMAGE else Destination.FILE
        tab = InputTab.FILE
    }
    fun receive(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        if (busy) { error = "An upload or import is still running. Share again once it finishes."; return }
        task {
            picked = null; text = ""; url = ""; pendingEffect = null; result = null; qr = false; shareInput = false
            @Suppress("DEPRECATION")
            val stream = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            val item = intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)
            val uri = stream?.takeIf { it.scheme == "content" } ?: item?.uri?.takeIf { it.scheme == "content" }
            val shared = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: item?.text)?.toString()
                ?: item?.uri?.toString()?.let(::httpLink)
            when {
                uri != null -> {
                    requireConfig(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0,
                        "The sending app didn't grant access to that file.")
                    setFile(describe(uri, intent.type))
                }
                !shared.isNullOrBlank() -> {
                    requireConfig(shared.length <= 1_048_576, "Shared text is too long.")
                    if (httpLink(shared) != null) { url = shared.trim(); tab = InputTab.URL }
                    else { text = shared; tab = InputTab.TEXT }
                }
                else -> throw UploaderError("No supported text, URL, or file was shared.")
            }
            managing = false
            shareInput = true
            jumpToInput++
        }
    }
    suspend fun ask(value: Prompt): String = withContext(Dispatchers.Main.immediate) {
        val waiting = CompletableDeferred<String>()
        promptAnswer = waiting
        prompt = value
        try { waiting.await() } finally { prompt = null; promptAnswer = null }
    }
    fun respond(value: String?) {
        if (value == null) promptAnswer?.cancel() else promptAnswer?.complete(value)
    }
    fun shareWasCleared() { error = "Android closed the app. Share the item again if you still need it." }
    fun consumeEffect() { pendingEffect = null }

    fun submit() = task {
        val data = when (tab) {
            InputTab.FILE -> {
                val file = picked ?: throw UploaderError("Choose a file first.")
                UploadInput(documentKind, file = UploadFile(file.name, file.mime, file.length) {
                    resolver.openInputStream(file.uri) ?: throw FileNotFoundException()
                })
            }
            InputTab.TEXT -> {
                requireConfig(text.isNotEmpty(), "Paste or enter text first.")
                UploadInput(Destination.TEXT, text)
            }
            InputTab.URL -> UploadInput(Destination.SHORTEN, httpLink(url) ?: throw UploaderError("Enter an HTTP(S) URL."))
        }
        val active = selected(data.kind)?.profile ?: throw UploaderError("Select an SXCU for ${data.kind.title.lowercase()} first.")
        val follow = tasks
        val shortener = selected(Destination.SHORTEN)?.profile
        var credential = false
        var link = uploader.run(active, data, ::ask) { credential = true }
        var shortened = data.kind == Destination.SHORTEN
        var warning: String? = null
        if (follow.shorten && !shortened && !credential) {
            if (shortener == null) warning = "Upload succeeded. No shortener is selected; showing the original URL."
            else try {
                link = uploader.run(shortener, UploadInput(Destination.SHORTEN, link), ::ask) { credential = true }
                shortened = true
            } catch (e: CancellationException) {
                // A cancel in the second stage must not hide a completed upload.
                result = ResultLink(link, false, "Upload succeeded. Shortening was canceled.")
                throw e
            } catch (e: UploaderError) {
                warning = "Upload succeeded. Shortening failed: ${e.message}"
            }
        }
        if (credential) warning = "This URL contains a credential from the request. Automatic actions were skipped."
        result = ResultLink(link, shortened, warning)
        qr = !credential && follow.followUp == FollowUp.QR
        pendingEffect = if (credential) null else AutoEffect(link, follow.copy, follow.followUp == FollowUp.SHARE)
        picked = null; text = ""; url = ""; shareInput = false
    }
    fun shortenResult() = task {
        val current = result ?: return@task
        val shortener = selected(Destination.SHORTEN)?.profile ?: throw UploaderError("Select an SXCU URL shortener first.")
        var warning: String? = null
        val shorter = uploader.run(shortener, UploadInput(Destination.SHORTEN, current.url), ::ask) {
            warning = "This URL contains a credential from the request."
        }
        result = ResultLink(shorter, true, warning)
    }
    fun dismissResult() { result = null; qr = false; pendingEffect = null; error = null }
    fun clearError() { error = null }
    fun stop() { work?.cancel() }
    private fun task(block: suspend () -> Unit) {
        if (busy) return
        error = null
        busy = true
        work = viewModelScope.launch {
            try { loading.join(); block() }
            catch (e: CancellationException) { throw e }
            catch (e: UploaderError) { error = e.message }
            catch (_: SecurityException) { error = "Android no longer grants access to that file. Select it again." }
            catch (_: Exception) { error = "Couldn't open the file or finish the operation." }
            finally { busy = false }
        }
    }
}
