package app.sxcu

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import okio.source
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class UploadFile(val name: String, val mime: String?, val length: Long, val open: () -> InputStream)
internal data class UploadInput(val kind: Destination, val text: String = "", val file: UploadFile? = null) {
    val filename: String get() = file?.name ?: if (kind == Destination.TEXT) "text-${System.currentTimeMillis()}.txt" else ""
}

internal data class Transfer(val sent: Long, val total: Long?, val bytesPerSecond: Long, val waitingForReply: Boolean = false, val hasBody: Boolean = true) {
    val fraction: Float? get() = total?.takeIf { it > 0 }?.let { (sent.toDouble() / it).coerceIn(0.0, 1.0).toFloat() }
}

internal class Uploader(private val http: OkHttpClient = client()) {
    /** [onCredential] fires when the returned URL repeats a credential that was sent in the request. */
    suspend fun run(profile: Profile, input: UploadInput, ask: Ask, progress: ((Transfer) -> Unit)? = null,
        onStarting: () -> Unit = {}, onCredential: () -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        try {
            val fname = input.filename
            val secrets = mutableListOf<String>()
            var request = buildRequest(profile, input, fname, ask, secrets)
            val endpoint = request.url
            if (!endpoint.isHttps || profile.originLabel != origin(endpoint)) {
                ask(Prompt.Endpoint(origin(endpoint), !endpoint.isHttps))
            }
            if (progress != null) {
                val body = request.body
                if (body != null && body.contentLength() != 0L) request = request.newBuilder().method(request.method, tracked(body, progress)).build()
                else progress(Transfer(0, null, 0, waitingForReply = true, hasBody = false))
            }
            onStarting()
            val reply = response(request).let { first ->
                var result = first
                var hops = 0
                while (result.status in REDIRECTS) {
                    requireConfig(++hops <= 5, "Too many redirects from the uploader.")
                    val next = result.reply.headers.entries.find { it.key.equals("Location", true) }?.value?.firstOrNull()
                        ?.let(request.url::resolve) ?: throw UploaderError("The server did not specify a valid redirect URL.")
                    requireConfig(origin(next) == origin(endpoint) && next.username.isEmpty() && next.password.isEmpty(),
                        "The uploader redirected to another origin. Use its final endpoint in the SXCU.")
                    val mayGet = request.method == "GET" || result.status == 303 ||
                        (result.status in setOf(301, 302) && request.method == "POST")
                    requireConfig(mayGet, "The uploader requested a redirect that would send the upload again.")
                    request = request.newBuilder().url(next).get().removeHeader("Content-Type").build()
                    result = response(request)
                }
                result
            }
            val expansion = Template(filename = fname, reply = reply.reply, encode = true, ask = ask)
            if (reply.status !in 200..299) {
                val detail = try { expansion.expand(profile.error).trim().take(500) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { "" }
                throw UploaderError("Server returned HTTP ${reply.status}." + if (detail.isEmpty()) "" else " $detail")
            }
            val value = if (profile.url.isEmpty()) reply.reply.text else expansion.expand(profile.url)
            val link = httpLink(value) ?: throw UploaderError("The request succeeded, but the SXCU did not return an HTTP(S) URL. Check its URL template before resending.")
            val decoded = runCatching { URLDecoder.decode(link, "UTF-8") }.getOrDefault(link)
            val resultHasAuth = link.toHttpUrlOrNull()?.queryParameterNames?.any(::sensitiveQueryName) == true
            if (resultHasAuth || secrets.any { it.length >= 4 && (it in link || it in decoded) }) onCredential()
            link
        } catch (e: UploaderError) { throw e }
        catch (e: CancellationException) { throw e }
        catch (_: javax.net.ssl.SSLException) { throw UploaderError("Couldn't establish a trusted TLS connection.") }
        catch (_: java.net.SocketTimeoutException) { throw UploaderError("The request timed out. The server may still have received it.") }
        catch (_: IOException) { throw UploaderError("Couldn't read the selected file or complete the network request.") }
        catch (_: IllegalArgumentException) { throw UploaderError("The SXCU produced an invalid HTTP request.") }
    }

    private suspend fun buildRequest(
        profile: Profile, input: UploadInput, fname: String, ask: Ask, secrets: MutableList<String>,
    ): Request {
        val kind = input.kind
        requireConfig(profile.supports(kind), "The selected SXCU does not support ${kind.title.lowercase()}.")
        val file = input.file
        requireConfig((kind == Destination.IMAGE || kind == Destination.FILE) == (file != null), "Select a file first.")
        if (kind == Destination.SHORTEN) requireConfig(httpLink(input.text) != null, "Enter an HTTP(S) URL.")
        val raw = Template(input.text, fname, ask = ask)
        val encoded = Template(input.text, fname, encode = true, ask = ask)
        val time = ZonedDateTime.now()
        suspend fun render(value: String) = raw.expand(nameTokens(value, time, escaped = true))
        val base = requestPrefix(encoded.expand(profile.endpoint)).toHttpUrlOrNull()
            ?: throw UploaderError("The SXCU produced an invalid HTTP(S) endpoint.")
        requireConfig(base.username.isEmpty() && base.password.isEmpty(), "Put credentials in SXCU headers, not in the endpoint URL.")
        val inline = ArrayList<String>()
        for ((name, expr) in profile.parameters) {
            val value = render(expr)
            if (name.isNotEmpty()) inline += percent(name, true) + if (value.isEmpty()) "" else "=${percent(value, true)}"
        }
        val url = base.newBuilder().fragment(null).encodedQuery((listOfNotNull(base.encodedQuery) + inline)
            .filter { it.isNotEmpty() }.joinToString("&").ifEmpty { null }).build()
        url.queryParameterNames.filter(credentialName::containsMatchIn).forEach { name ->
            secrets += url.queryParameterValues(name).filterNotNull()
        }
        val builder = Request.Builder().url(url).header("User-Agent", "SXCU-Android/1.1")
        var overrideType: String? = null
        for ((header, expr) in profile.headers) {
            requireConfig(header.lowercase() !in BLOCKED_HEADERS, "The SXCU attempts to override an HTTP transport header.")
            val value = render(expr)
            if (credentialName.containsMatchIn(header)) secrets += listOf(value, value.substringAfterLast(' '))
            if (header.equals("Content-Type", true)) overrideType = value else builder.header(header, value)
        }
        val type = overrideType?.toMediaType()
        fun dataBody(): RequestBody = if (file == null) input.text.toByteArray().toRequestBody("text/plain".toMediaType())
            else object : RequestBody() {
                override fun contentType() = file.mime?.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
                override fun contentLength() = file.length
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { file.open().source().use { sink.writeAll(it) } }
            }
        val body = when (profile.body) {
            Body.None -> if (profile.method in setOf(Method.POST, Method.PUT, Method.PATCH)) ByteArray(0).toRequestBody() else null
            Body.Binary -> dataBody()
            Body.MultipartFormData -> {
                requireConfig(type == null || (type.type == "multipart" && type.subtype == "form-data"),
                    "Multipart uploads must use the generated form-data boundary.")
                val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                var parts = 0
                for ((name, expr) in profile.arguments) if (name.isNotEmpty()) {
                    val value = render(expr)
                    if (credentialName.containsMatchIn(name)) secrets += value
                    multipart.addFormDataPart(name, value); parts++
                }
                if (profile.fileField.isNotBlank() && kind != Destination.SHORTEN) {
                    multipart.addFormDataPart(profile.fileField, fname, dataBody()); parts++
                }
                if (parts == 0) {
                    val emptyBoundary = java.util.UUID.randomUUID().toString()
                    "--$emptyBoundary--\r\n".toByteArray().toRequestBody("multipart/form-data; boundary=$emptyBoundary".toMediaType())
                } else multipart.build()
            }
            Body.FormURLEncoded -> {
                val form = ArrayList<String>()
                for ((name, expr) in profile.arguments) {
                    val value = render(expr)
                    if (credentialName.containsMatchIn(name)) secrets += value
                    form += percent(name, true) + if (value.isEmpty()) "" else "=${percent(value, true)}"
                }
                form.joinToString("&").toByteArray().toRequestBody("application/x-www-form-urlencoded".toMediaType())
            }
            Body.JSON, Body.XML -> {
                collectStructuredSecrets(profile.body, profile.data, secrets)
                val bytes = bodyFields.replace(nameTokens(profile.data, time, escaped = false)) { match ->
                    val value = if (match.value.equals("{input}", true)) input.text else fname
                    if (profile.body == Body.JSON) jsonString(value).drop(1).dropLast(1) else value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                        .replace("\"", "&quot;").replace("'", "&apos;")
                }.toByteArray()
                bytes.toRequestBody((if (profile.body == Body.JSON) "application/json" else "application/xml").toMediaType())
            }
        }
        val finalBody = if (type != null && body != null && profile.body != Body.MultipartFormData) object : RequestBody() {
            override fun contentType() = type
            override fun contentLength() = body.contentLength()
            override fun isOneShot() = body.isOneShot()
            override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        } else body
        if (finalBody == null && overrideType != null) builder.header("Content-Type", overrideType)
        return builder.method(profile.method.name, finalBody).build()
    }

    private fun collectStructuredSecrets(type: Body, source: String, secrets: MutableList<String>) {
        // Only consider named credential fields. Don't mistake uploaded text for a secret.
        if (type == Body.JSON) {
            fun visit(node: com.google.gson.JsonElement, depth: Int) {
                if (depth >= 20) return
                if (node.isJsonArray) node.asJsonArray.forEach { visit(it, depth + 1) }
                if (node.isJsonObject) node.asJsonObject.entrySet().forEach { (key, value) ->
                    if (credentialName.containsMatchIn(key) && value.isJsonPrimitive) secrets += value.asString
                    else visit(value, depth + 1)
                }
            }
            runCatching { visit(gson.fromJson(source, com.google.gson.JsonElement::class.java), 0) }
        } else {
            simpleXmlField.findAll(source).forEach { field ->
                if (credentialName.containsMatchIn(field.groupValues[1])) secrets += field.groupValues[2]
            }
        }
    }

    private fun tracked(body: RequestBody, report: (Transfer) -> Unit) = object : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun isOneShot() = body.isOneShot()
        override fun writeTo(sink: BufferedSink) {
            val total = contentLength().takeIf { it >= 0 }
            var last = System.nanoTime()
            var lastSent = 0L
            var sent = 0L
            report(Transfer(0, total, 0))
            fun update(now: Long) {
                val rate = ((sent - lastSent) / ((now - last).coerceAtLeast(1_000_000) / 1e9)).toLong()
                report(Transfer(sent, total, rate))
                last = now
                lastSent = sent
            }
            val output = object : ForwardingSink(sink) {
                override fun write(source: Buffer, byteCount: Long) {
                    super.write(source, byteCount)
                    sent += byteCount
                    val now = System.nanoTime()
                    if (now - last >= 200_000_000) update(now)
                }
            }.buffer()
            body.writeTo(output)
            output.emit()
            report(Transfer(sent, total, 0, waitingForReply = true))
        }
    }

    private data class HttpResult(val status: Int, val reply: Reply)
    private suspend fun response(request: Request): HttpResult = suspendCancellableCoroutine { cont ->
        val call = http.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        val text = if (r.code in REDIRECTS) "" else {
                            val bytes = Buffer()
                            val source = r.body.source()
                            while (bytes.size <= MAX_REPLY) {
                                if (source.read(bytes, minOf(8192L, MAX_REPLY + 1 - bytes.size)) == -1L) break
                            }
                            requireConfig(bytes.size <= MAX_REPLY, "The server response is too large to parse.")
                            decodeText(bytes.readByteArray())
                        }
                        cont.resume(HttpResult(r.code, Reply(text, r.request.url.toString(), r.headers.toMultimap())))
                    }
                } catch (e: Exception) { cont.resumeWithException(e) }
            }
        })
    }

    companion object {
        private const val MAX_REPLY = 1_048_576L
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val BLOCKED_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection", "proxy-authorization", "upgrade", "te", "trailer")
        private val simpleXmlField = Regex("<([A-Za-z_][A-Za-z0-9_:-]*)>([^<]{1,8192})</\\1>")
        private fun sensitiveQueryName(key: String): Boolean {
            val k = key.lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }
            return k in setOf("key", "apikey", "token", "accesstoken", "authtoken", "sessiontoken", "password", "passwd",
                "sig", "signature", "policy", "credential", "auth", "authorization") ||
                k.startsWith("xamz") || k.startsWith("xgoog") || k.endsWith("signature")
        }
        private val credentialName = Regex("key|token|secret|auth|passw|pwd|credential|session|sig", RegexOption.IGNORE_CASE)
        // Android's ICU engine, unlike the JVM running unit tests, rejects a bare closing brace.
        private val bodyFields = Regex("\\{(?:input|filename)\\}", RegexOption.IGNORE_CASE)
        private val jsonWriter = com.google.gson.GsonBuilder().disableHtmlEscaping().create()
        private fun jsonString(value: String) = jsonWriter.toJson(value)
        private fun origin(url: HttpUrl) = url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString().removeSuffix("/")
        private fun client() = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).build()
    }
}
