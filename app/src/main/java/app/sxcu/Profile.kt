package app.sxcu

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.Strictness
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.util.Locale

internal class UploaderError(message: String) : Exception(message)
internal fun requireConfig(condition: Boolean, message: String) {
    if (!condition) throw UploaderError(message)
}
internal enum class Destination(val title: String, val flag: String, val bit: Int) {
    IMAGE("Images", "ImageUploader", 1), TEXT("Text", "TextUploader", 2),
    FILE("Files", "FileUploader", 4), SHORTEN("URL shortener", "URLShortener", 8)
}

/** All images go to the image host, anything else to the file host, unless mixed batches are split. */
internal fun uploadKind(isImage: Boolean, allImages: Boolean, splitMixed: Boolean, hasImageHost: Boolean): Destination =
    if (hasImageHost && isImage && (allImages || splitMixed)) Destination.IMAGE else Destination.FILE
/** Loopback and RFC 1918 addresses, where plain HTTP stays on the local network. */
internal fun isPrivateHost(host: String): Boolean {
    if (host == "localhost" || host == "::1") return true
    val parts = host.split('.').map { part -> part.toIntOrNull()?.takeIf { it in 0..255 } ?: return false }
    if (parts.size != 4) return false
    val (a, b) = parts
    return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
}
internal enum class Body { None, MultipartFormData, FormURLEncoded, JSON, XML, Binary }
internal enum class Method { GET, POST, PUT, PATCH, DELETE }
internal val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()

internal class Profile(
    val name: String, val method: Method, val endpoint: String, val parameters: Map<String, String>,
    val headers: Map<String, String>, val body: Body, val arguments: Map<String, String>,
    val fileField: String, val data: String, val url: String, val error: String,
    private val flags: Set<Destination>,
) {
    val hostLabel: String = requestPrefix(endpoint).toHttpUrlOrNull()?.host
        ?.takeUnless { endpoint.substringBefore('/', "").contains('{') ||
            endpoint.substringAfter("://", endpoint).substringBefore('/').substringBefore('?').contains('{') }
        ?: "Dynamic endpoint"

    /** Scheme, host and any non-default port, for showing where a request goes. */
    val originLabel: String = requestPrefix(endpoint).toHttpUrlOrNull()?.takeIf { hostLabel != "Dynamic endpoint" }?.let {
        val host = if (':' in it.host) "[${it.host}]" else it.host
        "${it.scheme}://$host" + if (it.port == HttpUrl.defaultPort(it.scheme)) "" else ":${it.port}"
    } ?: "Dynamic endpoint"

    fun preferred(kind: Destination): Boolean = kind in flags

    fun supports(kind: Destination): Boolean = when (kind) {
        Destination.IMAGE, Destination.FILE -> method != Method.GET &&
            (body == Body.Binary || (body == Body.MultipartFormData && fileField.isNotBlank()))
        Destination.TEXT -> method != Method.GET || body == Body.None
        Destination.SHORTEN -> body != Body.Binary && (method != Method.GET || body == Body.None)
    }

    companion object {
        const val MAX_BYTES = 512 * 1024
        fun parse(sxcu: String): Profile {
            val root = try { gson.fromJson(sxcu.removePrefix("\uFEFF"), JsonObject::class.java) }
            catch (_: Exception) { throw UploaderError("This is not a valid SXCU JSON object.") }
                ?: throw UploaderError("This is not a valid SXCU JSON object.")
            fun string(key: String): String {
                val field = root.entrySet().lastOrNull { it.key.equals(key, true) }?.value
                if (field == null || field.isJsonNull) return ""
                if (field.isJsonPrimitive) return field.asString
                throw UploaderError("Invalid $key in SXCU.")
            }
            fun fields(key: String): Map<String, String> {
                val field = root.entrySet().lastOrNull { it.key.equals(key, true) }?.value
                if (field == null || field.isJsonNull) return emptyMap()
                if (!field.isJsonObject) throw UploaderError("Invalid $key in SXCU.")
                return field.asJsonObject.entrySet().associate { (k, v) ->
                    k to when {
                        v.isJsonNull -> ""
                        v.isJsonPrimitive -> v.asString
                        else -> throw UploaderError("Invalid value in SXCU $key.")
                    }
                }
            }
            val version = string("Version").split('.').mapNotNull { it.toIntOrNull() }
            requireConfig(version.isEmpty() || (version.first() > 13 ||
                version.first() == 13 && (version.getOrElse(1) { 0 } > 7 ||
                version.getOrElse(1) { 0 } == 7 && version.getOrElse(2) { 0 } > 1)),
                "Re-export legacy SXCU files in ShareX v21 to update their syntax.")
            val endpoint = string("RequestURL").trim()
            requireConfig(endpoint.isNotEmpty(), "The SXCU has no RequestURL.")
            val method = enumValue<Method>(string("RequestMethod"), Method.POST)
            val body = enumValue<Body>(string("Body"), Body.None)
            val dest = string("DestinationType")
            val bits = dest.toIntOrNull()
            val list = dest.split(',').map { it.trim() }
            val flags = Destination.entries.filterTo(linkedSetOf()) { item ->
                (bits != null && bits and item.bit != 0) || list.any { it.equals(item.flag, true) }
            }
            if (flags.isEmpty() && !dest.equals("None", true) && dest.isNotBlank() && bits != 0) {
                throw UploaderError("This SXCU does not list an upload or shortening destination.")
            }
            // ShareX treats inline query pairs as parameters; explicit Parameters takes priority.
            val parameters = LinkedHashMap(fields("Parameters"))
            val parts = splitEndpoint(endpoint)
            val inline = linkedMapOf<String, MutableList<String>>()
            parts.second?.split('&')?.filter { it.isNotEmpty() }?.forEach { pair ->
                val key = queryDecode(pair.substringBefore('='))
                val value = queryDecode(pair.substringAfter('=', ""))
                inline.getOrPut(key) { mutableListOf() }.add(value)
            }
            inline.forEach { (key, values) -> parameters.putIfAbsent(key, values.joinToString(",")) }
            val body1 = string("Data")
            val templates = listOf(endpoint, string("URL"), string("ErrorMessage")) + parameters.values +
                fields("Headers").values + fields("Arguments").values
            templates.forEach(::checkFunctions)
            (templates + body1).forEach(::checkNameTokens)
            val display = string("Name").trim().ifEmpty {
                requestPrefix(parts.first).toHttpUrlOrNull()?.host ?: "Unnamed uploader"
            }
            return Profile(display, method, parts.first, parameters, fields("Headers"), body, fields("Arguments"),
                string("FileFormName"), body1, string("URL"), string("ErrorMessage"), flags).also { profile ->
                requireConfig(Destination.entries.any(profile::supports), "No supported destination matches this request format.")
            }
        }
        private val escapes = Regex("""\\.""")
        private val call = Regex("""\{([^\{\}:|]*)""")
        private val functions = setOf("base64", "filename", "header", "input", "inputbox", "prompt", "json",
            "outputbox", "random", "regex", "response", "responseurl", "select", "xml")
        private val desktopTokens = Regex("%(?:uln|un|cn|pn|rf)")
        private fun checkFunctions(template: String) = call.findAll(template.replace(escapes, "")).forEach {
            requireConfig(it.groupValues[1].lowercase(Locale.ROOT) in functions, "This SXCU uses an unsupported template function.")
        }
        private fun checkNameTokens(template: String) = requireConfig(
            !desktopTokens.containsMatchIn(template.replace(escapes, "")), "This SXCU uses a desktop-only name token.")
        private inline fun <reified T : Enum<T>> enumValue(s: String, default: T): T =
            if (s.isEmpty()) default else s.toIntOrNull()?.let { enumValues<T>().getOrNull(it) }
                ?: enumValues<T>().find { it.name.equals(s, true) }
                ?: throw UploaderError("Unknown SXCU ${T::class.simpleName}.")

        private fun queryDecode(value: String): String = try { URLDecoder.decode(value, "UTF-8") }
            catch (_: IllegalArgumentException) { value }

        private fun splitEndpoint(s: String): Pair<String, String?> {
            var depth = 0
            var escaped = false
            var query = -1
            var end = s.length
            for ((i, ch) in s.withIndex()) {
                if (escaped) { escaped = false; continue }
                when (ch) {
                    '\\' -> escaped = true
                    '{' -> depth++
                    '}' -> depth--
                    '?' -> if (depth == 0 && query < 0) query = i
                    '#' -> if (depth == 0) { end = i; break }
                }
            }
            return if (query < 0) s.substring(0, end) to null else
                s.substring(0, query) to s.substring(query + 1, end)
        }
    }
}

/** Honors a UTF-32, UTF-16 or UTF-8 byte order mark like .NET's StreamReader; UTF-8 otherwise. */
internal fun decodeText(data: ByteArray): String {
    fun starts(vararg mark: Int) = data.size >= mark.size && mark.indices.all { data[it] == mark[it].toByte() }
    val charset = when {
        starts(0xff, 0xfe, 0, 0) -> Charsets.UTF_32LE
        starts(0, 0, 0xfe, 0xff) -> Charsets.UTF_32BE
        starts(0xff, 0xfe) -> Charsets.UTF_16LE
        starts(0xfe, 0xff) -> Charsets.UTF_16BE
        else -> Charsets.UTF_8
    }
    return String(data, charset).removePrefix("\uFEFF")
}

internal fun requestPrefix(url: String): String = when {
    url.startsWith("//") -> "https:$url"
    url.contains("://") -> url
    else -> "https://$url"
}

internal fun httpLink(text: String): String? {
    val value = text.trim()
    if (value.length > 16384 || value.any { it.isWhitespace() || it.isISOControl() || it == '\\' ||
        it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' } ||
        !value.lowercase(Locale.ROOT).let { it.startsWith("https://") || it.startsWith("http://") }) return null
    val url = value.toHttpUrlOrNull() ?: return null
    return value.takeIf { url.username.isEmpty() && url.password.isEmpty() }
}

/** Change only the display name and retain fields newer or external SXCU clients need. */
internal fun renameProfile(raw: String, name: String): String {
    val label = name.trim()
    requireConfig(label.isNotEmpty() && label.length <= 100 && label.none { it.isISOControl() }, "Enter a name up to 100 characters.")
    val root = gson.fromJson(raw, JsonObject::class.java)
    root.keySet().filter { it.equals("Name", ignoreCase = true) }.forEach { root.remove(it) }
    root.addProperty("Name", label)
    return root.toString()
}
