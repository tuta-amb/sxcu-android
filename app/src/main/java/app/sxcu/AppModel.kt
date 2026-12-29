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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ThemeMode(val label: String) {
    SYSTEM("System"), LIGHT("Light"), DARK("Dark");
    fun dark(systemDark: Boolean) = if (this == SYSTEM) systemDark else this == DARK
}
internal enum class FollowUp { NONE, SHARE, QR }
internal data class Tasks(val shorten: Boolean = false, val copy: Boolean = false, val followUp: FollowUp = FollowUp.NONE)
internal data class ProfileRecord(val id: String, val raw: String, val profile: Profile)
internal data class PickedFile(val uri: Uri, val name: String, val mime: String?, val length: Long)
internal enum class InputTab(val title: String) { FILE("File"), TEXT("Text"), URL("URL") }
internal data class ResultLink(val url: String, val shortened: Boolean, val warning: String? = null, val sensitive: Boolean = false)
internal data class ResultItem(val id: String, val title: String, val progress: Transfer? = null, val phase: String? = "Waiting",
    val link: ResultLink? = null, val failure: String? = null, val destination: String? = null)
internal data class AutoEffect(val rowId: String, val link: String, val copy: Boolean, val share: Boolean)

internal data class ActivePrompt(val id: Long, val prompt: Prompt, val item: String?, val stage: String?, val batch: Boolean)

internal const val ALWAYS = "always"

internal class AppModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("uploaders", 0)
    private val resolver = app.contentResolver
    private val uploader = Uploader()
    private var work: Job? = null
    private var batchId = 0L
    private val promptLock = Mutex()
    private var promptAnswer: CompletableDeferred<String>? = null
    private var promptId = 0L
    var prompt by mutableStateOf<ActivePrompt?>(null)
        private set
    var themeMode by mutableStateOf(ThemeMode.entries.firstOrNull { it.name == prefs.getString("theme", "") } ?: ThemeMode.SYSTEM)
        private set
    var oled by mutableStateOf(prefs.getBoolean("oled", false))
        private set
    var settings by mutableStateOf(false)
    fun changeTheme(mode: ThemeMode, black: Boolean = oled) {
        themeMode = mode
        oled = black
        prefs.edit().putString("theme", mode.name).putBoolean("oled", black).apply()
    }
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
    var picked by mutableStateOf(emptyList<PickedFile>())
        private set
    var splitMixed by mutableStateOf(prefs.getBoolean("split_mixed", false))
        private set
    fun changeSplitMixed(value: Boolean) {
        splitMixed = value
        prefs.edit().putBoolean("split_mixed", value).apply()
    }
    var text by mutableStateOf("")
    var url by mutableStateOf("")
    var results by mutableStateOf(emptyList<ResultItem>())
        private set
    var notice by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var managing by mutableStateOf(false)
    var qr by mutableStateOf<String?>(null)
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

    fun rename(id: String, name: String) = task {
        val record = profiles.firstOrNull { it.id == id } ?: throw UploaderError("This profile no longer exists.")
        val next = withContext(Dispatchers.IO) {
            val raw = renameProfile(record.raw, name)
            record.copy(raw = raw, profile = Profile.parse(raw))
        }
        store(profiles.map { if (it.id == id) next else it })
    }
    fun export(id: String, uri: Uri) = task {
        val record = profiles.firstOrNull { it.id == id } ?: throw UploaderError("This profile no longer exists.")
        requireConfig(uri.scheme == "content", "Choose a location in Android's file picker.")
        notice = null
        withContext(NonCancellable) {
            notice = withContext(Dispatchers.IO) {
                try {
                    val out = resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException()
                    out.use { it.write(record.raw.toByteArray(Charsets.UTF_8)) }
                } catch (_: Exception) {
                    throw UploaderError("Export failed. The chosen location may contain an incomplete file.")
                }
                val name = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull()
                when {
                    name == null -> "Exported. Check that the file ends in .sxcu."
                    name.endsWith(".sxcu", ignoreCase = true) -> "SXCU exported"
                    else -> "Exported. Rename the file to end in .sxcu."
                }
            }
        }
    }
    fun clearNotice() { notice = null }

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
    fun pick(uris: List<Uri>) = task {
        if (uris.isNotEmpty()) {
            setFiles(uris, null)
            shareInput = false
        }
    }
    private suspend fun setFiles(uris: List<Uri>, fallbackMime: String?) {
        requireConfig(uris.size <= 40, "Choose up to 40 files at a time.")
        val files = uris.distinct().map { describe(it, fallbackMime) }
        picked = files
        tab = InputTab.FILE
    }
    private val PickedFile.isImage: Boolean get() = mime?.startsWith("image/") == true
    private fun kindFor(file: PickedFile) = uploadKind(file.isImage, picked.all { it.isImage }, splitMixed,
        selected(Destination.IMAGE) != null)
    fun inputDestinations(): List<Destination> = when (tab) {
        InputTab.FILE -> picked.map(::kindFor).distinct().ifEmpty { listOf(Destination.FILE) }
        InputTab.TEXT -> listOf(Destination.TEXT)
        InputTab.URL -> listOf(Destination.SHORTEN)
    }
    fun receive(intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return
        // Reopening from Recents replays the old share. Sharing uploads at once, so never replay it.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (busy) { error = "An upload or import is still running. Share again once it finishes."; return }
        task {
            picked = emptyList(); text = ""; url = ""; pendingEffect = null; results = emptyList(); qr = null; shareInput = false
            @Suppress("DEPRECATION")
            val streams = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            } else listOfNotNull(if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            val clip = intent.clipData
            requireConfig((clip?.itemCount ?: 0) <= 40, "Choose up to 40 files at a time.")
            val items = if (clip == null) emptyList() else List(clip.itemCount, clip::getItemAt)
            val uris = (streams + items.mapNotNull { it.uri }).filter { it.scheme == "content" }.distinct()
            val shared = (intent.getCharSequenceExtra(Intent.EXTRA_TEXT) ?: items.singleOrNull()?.text)?.toString()
                ?: items.singleOrNull()?.uri?.toString()?.let(::httpLink)
            when {
                uris.isNotEmpty() -> {
                    requireConfig(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0,
                        "The sending app didn't grant access to these files.")
                    requireConfig(streams.all { it.scheme == "content" }, "Some shared files are not accessible.")
                    setFiles(uris, intent.type)
                }
                intent.action == Intent.ACTION_SEND && !shared.isNullOrBlank() -> {
                    requireConfig(shared.length <= 1_048_576, "Shared text is too long.")
                    if (httpLink(shared) != null) { url = shared.trim(); tab = InputTab.URL }
                    else { text = shared; tab = InputTab.TEXT }
                }
                else -> throw UploaderError("No supported text, URL, or file was shared.")
            }
            managing = false
            settings = false
            shareInput = true
            jumpToInput++
            // A share is the request to upload. Endpoint and credential prompts still apply.
            send()
        }
    }
    suspend fun ask(value: Prompt): String = askFor(value, null, null, false)
    private suspend fun askFor(value: Prompt, item: String?, stage: String?, batch: Boolean, profileId: String? = null): String = promptLock.withLock {
        withContext(Dispatchers.Main.immediate) {
            // Checked under the lock, so queued items in a batch see an approval just given.
            val remember = if (value is Prompt.PlainHttp && profileId != null) "http_ok $profileId ${value.origin}" else null
            if (remember != null && prefs.getBoolean(remember, false)) return@withContext ""
            val waiting = CompletableDeferred<String>()
            promptAnswer = waiting
            prompt = ActivePrompt(++promptId, value, item, stage, batch)
            val answer = try { waiting.await() } finally { prompt = null; promptAnswer = null }
            if (remember != null && answer == ALWAYS) { prefs.edit().putBoolean(remember, true).apply(); "" } else answer
        }
    }
    fun respond(id: Long, value: String?) {
        if (prompt?.id != id) return
        if (value == null) promptAnswer?.cancel() else promptAnswer?.complete(value)
    }
    fun cancelBatch(id: Long) { if (prompt?.id == id) stop() }
    fun shareWasCleared() { error = "Android closed the app. Share the item again if you still need it." }
    fun consumeEffect() { pendingEffect = null }

    fun submit() = task { send() }
    private suspend fun send() {
        val items = when (tab) {
            InputTab.FILE -> picked.map { file ->
                file.name to UploadInput(kindFor(file), file = UploadFile(file.name, file.mime, file.length) {
                    resolver.openInputStream(file.uri) ?: throw FileNotFoundException()
                })
            }.also { requireConfig(it.isNotEmpty(), "Choose a file first.") }
            InputTab.TEXT -> {
                requireConfig(text.isNotEmpty(), "Paste or enter text first.")
                listOf("Text" to UploadInput(Destination.TEXT, text))
            }
            InputTab.URL -> {
                val value = httpLink(url) ?: throw UploaderError("Enter an HTTP(S) URL.")
                listOf("URL" to UploadInput(Destination.SHORTEN, value))
            }
        }
        val profilesByKind = items.map { it.second.kind }.distinct().associateWith { kind ->
            selected(kind) ?: throw UploaderError("Select an SXCU for ${kind.title.lowercase()} first.")
        }
        val follow = tasks
        val shortener = selected(Destination.SHORTEN)
        val counts = items.groupingBy { it.first }.eachCount()
        val originalFiles = picked
        val originalTab = tab
        val originalShare = shareInput
        val batchRows = items.mapIndexed { i, (name, data) ->
            val host = profilesByKind.getValue(data.kind).profile.originLabel
            val via = shortener?.profile?.originLabel?.takeIf { follow.shorten && data.kind != Destination.SHORTEN }
            ResultItem(UUID.randomUUID().toString(), if ((counts[name] ?: 0) > 1) "${i + 1}. $name" else name,
                destination = "To $host" + via?.let { ", then $it" }.orEmpty())
        }
        results = batchRows
        val currentBatch = ++batchId
        val started = List(items.size) { AtomicBoolean(false) }
        val finished = BooleanArray(items.size)
        val batch = Semaphore(4)
        try {
            coroutineScope {
                items.forEachIndexed { i, (_, data) -> launch {
                    val row = batchRows[i]
                    suspend fun question(value: Prompt, stage: String, profileId: String): String {
                        withContext(Dispatchers.Main.immediate) { update(row.id) { it.copy(phase = "Waiting for confirmation") } }
                        return askFor(value, row.title, stage, items.size > 1, profileId)
                    }
                    try {
                        batch.withPermit {
                            val stage = if (data.kind == Destination.SHORTEN) "Shorten" else "Upload"
                            update(row.id) { it.copy(phase = "Preparing") }
                            var credential = false
                            val target = profilesByKind.getValue(data.kind)
                            var link = uploader.run(target.profile, data, { question(it, stage, target.id) },
                                progress = { launchProgress(currentBatch, row.id, it) },
                                onStarting = { started[i].set(true) }) { credential = true }
                            var shortened = data.kind == Destination.SHORTEN
                            var warning: String? = null
                            update(row.id) { it.copy(link = ResultLink(link, shortened)) }
                            if (follow.shorten && !shortened && !credential) {
                                if (shortener == null) warning = "No shortener selected."
                                else try {
                                    update(row.id) { it.copy(phase = "Shortening", progress = null) }
                                    link = uploader.run(shortener.profile, UploadInput(Destination.SHORTEN, link), { question(it, "Shorten", shortener.id) },
                                        progress = { launchProgress(currentBatch, row.id, it, allowLink = true) }) { credential = true }
                                    shortened = true
                                } catch (e: UploaderError) {
                                    warning = "Shortening failed: ${e.message}"
                                }
                            }
                            if (credential) warning = "This URL may contain credentials. Automatic actions were skipped."
                            update(row.id) { it.copy(link = ResultLink(link, shortened, warning, credential), phase = null) }
                            finished[i] = !credential
                        }
                    } catch (e: CancellationException) {
                        val status = if (started[i].get()) "Canceled. The server may have received it." else "Not sent."
                        update(row.id) { old -> old.copy(phase = null, failure = if (old.link == null) status else null,
                            link = old.link?.copy(warning = "Shortening canceled.")) }
                        throw e
                    } catch (e: Exception) {
                        val detail = operationError(e)
                        update(row.id) { old -> old.copy(phase = null, failure = if (old.link == null) detail else null,
                            link = old.link?.copy(warning = detail)) }
                    }
                } }
            }
            val first = finished.indexOfFirst { it }
            if (first >= 0) {
                val id = batchRows[first].id
                val link = results.firstOrNull { it.id == id }?.link?.url
                if (link != null) {
                    if (follow.followUp == FollowUp.QR) qr = id
                    if (follow.copy || follow.followUp == FollowUp.SHARE) {
                        pendingEffect = AutoEffect(id, link, follow.copy, follow.followUp == FollowUp.SHARE)
                    }
                }
            }
        } finally {
            // Only items that never began a network call stay ready for another attempt.
            if (originalTab == InputTab.FILE) picked = originalFiles.filterIndexed { i, _ -> !started[i].get() }
            if (originalTab == InputTab.TEXT && started[0].get()) text = ""
            if (originalTab == InputTab.URL && started[0].get()) url = ""
            shareInput = originalShare && started.any { !it.get() }
            results = results.map { row -> if (row.phase != null) row.copy(phase = null, failure = "Not sent.") else row }
        }
    }
    private fun launchProgress(batch: Long, id: String, transfer: Transfer, allowLink: Boolean = false) {
        viewModelScope.launch {
            if (batch != batchId) return@launch
            update(id) { row ->
                if (row.phase == null || (!allowLink && row.link != null)) row
                else row.copy(progress = transfer, phase = if (transfer.waitingForReply) "Waiting for server" else "Uploading")
            }
        }
    }
    private fun update(id: String, change: (ResultItem) -> ResultItem) {
        val i = results.indexOfFirst { it.id == id }
        if (i >= 0) results = results.toMutableList().apply { this[i] = change(this[i]) }
    }
    fun shortenResult(id: String) = task {
        val row = results.firstOrNull { it.id == id } ?: return@task
        val current = row.link ?: return@task
        val shortener = selected(Destination.SHORTEN) ?: return@task
        if (current.shortened) return@task
        // Tapping the chain is the go-ahead. Only a credential-bearing URL asks again.
        if (current.sensitive) askFor(Prompt.Shorten(shortener.profile.originLabel), row.title, "Shorten", false)
        update(id) { it.copy(phase = "Shortening", progress = null) }
        try {
            var sensitive = false
            val shorter = uploader.run(shortener.profile, UploadInput(Destination.SHORTEN, current.url),
                { askFor(it, row.title, "Shorten", false, shortener.id) }) { sensitive = true }
            val warning = if (sensitive) "This URL may contain credentials." else null
            update(id) { it.copy(link = ResultLink(shorter, true, warning, sensitive)) }
        } finally { update(id) { it.copy(phase = null) } }
    }
    fun dismissItem(id: String) {
        if (busy || results.none { it.id == id }) return
        results = results.filterNot { it.id == id }
        if (pendingEffect?.rowId == id) pendingEffect = null
        if (results.isEmpty()) dismissResult()
    }
    fun dismissResult() { results = emptyList(); qr = null; pendingEffect = null; error = null }
    private fun operationError(e: Exception): String = when (e) {
        is UploaderError -> e.message ?: "Couldn't finish the operation."
        is SecurityException -> "Android no longer grants access to that file. Select it again."
        else -> "Couldn't open the file or finish the operation."
    }
    fun clearError() { error = null }
    fun stop() { work?.cancel() }
    private fun task(block: suspend () -> Unit) {
        if (busy) return
        error = null
        busy = true
        work = viewModelScope.launch {
            try { loading.join(); block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = operationError(e) }
            finally { busy = false }
        }
    }
}
