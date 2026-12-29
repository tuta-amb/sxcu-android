package app.sxcu

import com.jayway.jsonpath.JsonPath
import java.io.StringReader
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory
import org.w3c.dom.Node
import org.xml.sax.InputSource

internal data class Reply(val text: String, val url: String, val headers: Map<String, List<String>>)
internal sealed interface Prompt {
    data class Input(val title: String, val initial: String) : Prompt
    data class Choose(val options: List<String>) : Prompt
    data class Output(val title: String, val message: String) : Prompt
    data class Shorten(val origin: String, val sensitive: Boolean) : Prompt
    data class Change(val from: String, val to: String) : Prompt
    data class Endpoint(val origin: String, val insecure: Boolean) : Prompt
}
internal typealias Ask = suspend (Prompt) -> String

internal class Template(
    val input: String = "", val filename: String = "", val reply: Reply? = null,
    private val encode: Boolean = false, private val ask: Ask,
) {
    suspend fun expand(source: String): String = Parser(source).parse()
    private inner class Parser(private val source: String) {
        private var i = 0
        suspend fun parse(): String {
            val value = segment(emptySet(), 0)
            return value
        }
        private suspend fun segment(stops: Set<Char>, depth: Int): String {
            requireConfig(depth < 32, "SXCU template is nested too deeply.")
            val out = StringBuilder()
            while (i < source.length && source[i] !in stops) {
                when (val c = source[i++]) {
                    '\\' -> {
                        requireConfig(i < source.length, "Incomplete escape in SXCU template.")
                        out.append(source[i++])
                    }
                    '{' -> {
                        val name = segment(setOf(':', '}'), depth + 1).lowercase(Locale.ROOT)
                        val args = mutableListOf<String>()
                        if (i < source.length && source[i] == ':') {
                            do { i++; args.add(segment(setOf('|', '}'), depth + 1)) }
                            while (i < source.length && source[i] == '|')
                        }
                        requireConfig(i < source.length && source[i++] == '}', "Unclosed SXCU template expression.")
                        out.append(call(name, args))
                    }
                    '}', '|' -> throw UploaderError("Escape literal braces and pipes in SXCU templates.")
                    else -> out.append(c)
                }
                requireConfig(out.length <= 2_097_152, "Expanded SXCU template is too long.")
            }
            return out.toString()
        }
    }
    private fun fromResponse(): Reply = reply ?: throw UploaderError("A response function was used in the request.")
    private suspend fun call(name: String, args: List<String>): String {
        fun arg(i: Int = 0): String = args.getOrNull(i) ?: throw UploaderError("Missing parameter in SXCU function.")
        return when (name) {
            "input" -> if (encode) percent(input) else input
            "filename" -> if (encode) percent(filename) else filename
            "response" -> fromResponse().text
            "responseurl" -> fromResponse().url
            "header" -> fromResponse().headers.entries.find { it.key.equals(arg(), true) }?.value?.joinToString(",").orEmpty()
            "base64" -> Base64.getEncoder().encodeToString(arg().toByteArray())
            "random" -> { arg(1); args.random() }
            "select" -> args.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.let { ask(Prompt.Choose(it)) }.orEmpty()
            "inputbox", "prompt" -> ask(Prompt.Input(args.firstOrNull() ?: "Input", args.getOrElse(1) { "" }))
            "outputbox" -> { ask(Prompt.Output(if (args.size > 1) arg() else "Output", if (args.size > 1) arg(1) else arg())); "" }
            "json" -> json(if (args.size > 1) arg() else fromResponse().text, args.getOrElse(1) { arg() })
            "xml" -> xml(if (args.size > 1) arg() else fromResponse().text, args.getOrElse(1) { arg() })
            "regex" -> regex(if (args.size > 2) arg() else fromResponse().text,
                if (args.size > 2) arg(1) else arg(), args.getOrElse(if (args.size > 2) 2 else 1) { "" })
            else -> throw UploaderError("Unsupported SXCU template function.")
        }
    }
}

private fun json(source: String, path: String): String {
    if (source.isEmpty() || path.isEmpty()) return ""
    requireConfig(path.length <= 4096, "The SXCU JSONPath is too long.")
    val query = when {
        path == "$" || path.startsWith("$.") || path.startsWith("$[") -> path
        path.startsWith("[") -> "$$path"
        else -> "$.$path"
    }
    try {
        val found: Any? = JsonPath.read(source, query)
        val value = if (found is List<*>) {
            requireConfig(found.size <= 1, "JSONPath selected more than one value.")
            found.singleOrNull()
        } else found
        return when (value) { is String, is Number, is Boolean -> value.toString(); else -> "" }
    } catch (_: com.jayway.jsonpath.PathNotFoundException) { return "" }
    catch (e: UploaderError) { throw e }
    catch (_: Exception) { throw UploaderError("Could not read the JSON response with this SXCU path.") }
}

private fun xml(source: String, path: String): String {
    if (source.isEmpty() || path.isEmpty()) return ""
    requireConfig(path.length <= 4096, "The SXCU XPath is too long.")
    requireConfig(!source.contains("<!DOCTYPE"), "XML document type declarations are not allowed.")
    return try {
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw org.xml.sax.SAXException("External entities disabled") }
        builder.setErrorHandler(org.xml.sax.helpers.DefaultHandler())
        val doc = builder.parse(InputSource(StringReader(source)))
        val node = XPathFactory.newInstance().newXPath().evaluate(path, doc, XPathConstants.NODE) as Node?
        node?.textContent.orEmpty()
    } catch (_: Exception) { throw UploaderError("Could not read the XML response with this SXCU path.") }
}

private fun regex(source: String, pattern: String, group: String): String {
    if (source.isEmpty() || pattern.isEmpty()) return ""
    requireConfig(pattern.length <= 4096, "The SXCU regex is too long.")
    val deadline = System.nanoTime() + 300_000_000L
    fun guarded(text: String): CharSequence = object : CharSequence {
        override val length get() = text.length
        override fun get(index: Int): Char {
            if (System.nanoTime() > deadline || Thread.currentThread().isInterrupted) throw UploaderError("SXCU regex timed out.")
            return text[index]
        }
        override fun subSequence(startIndex: Int, endIndex: Int) = guarded(text.substring(startIndex, endIndex))
        override fun toString() = text
    }
    return try {
        val matcher = java.util.regex.Pattern.compile(pattern).matcher(guarded(source))
        if (!matcher.find()) "" else when {
            group.isEmpty() -> matcher.group().orEmpty()
            group.toIntOrNull() != null -> matcher.group(group.toInt()).orEmpty()
            else -> matcher.group(group).orEmpty()
        }
    } catch (e: UploaderError) { throw e }
    catch (_: Exception) { throw UploaderError("Invalid SXCU regex or capture group.") }
    catch (_: StackOverflowError) { throw UploaderError("SXCU regex is too complex.") }
}

private const val HEX = "0123456789ABCDEF"
internal fun percent(value: String, form: Boolean = false): String = buildString {
    for (b in value.toByteArray()) {
        val unsigned = b.toInt() and 255
        val c = unsigned.toChar()
        when {
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._" ||
                (!form && c == '~') || (form && c in "!*()") -> append(c)
            form && c == ' ' -> append('+')
            else -> { append('%'); append(HEX[unsigned shr 4]); append(HEX[unsigned and 15]) }
        }
    }
}

private val nameTokens = Regex("""\\.|%(?:radjective|ranimal|remoji|(?:rna|rn|ra|rx|rX|rf)(?:\{[^\}]*\})?|unix|width|height|mon2|mon|guid|GUID|yy|mo|mi|ms|wy|w2|pm|uln|un|cn|d|y|h|s|w|n)""")
internal fun nameTokens(source: String, time: ZonedDateTime, escaped: Boolean): String = nameTokens.replace(source) { match ->
    val token = match.value
    if (token.startsWith('\\')) return@replace if (escaped) token else token
    val key = token.substringAfter('%').substringBefore('{')
    fun pad(value: Int, size: Int = 2) = value.toString().padStart(size, '0')
    when (key) {
        "unix" -> time.toEpochSecond().toString()
        "y" -> time.year.toString(); "yy" -> pad(time.year % 100)
        "mo" -> pad(time.monthValue); "d" -> pad(time.dayOfMonth)
        "h" -> pad(if ("%pm" in source) (time.hour + 11) % 12 + 1 else time.hour)
        "mi" -> pad(time.minute); "s" -> pad(time.second); "ms" -> pad(time.nano / 1_000_000, 3)
        "pm" -> if (time.hour < 12) "AM" else "PM"
        "wy" -> time.get(WeekFields.of(Locale.getDefault()).weekOfWeekBasedYear()).toString()
        "mon", "mon2" -> time.month.getDisplayName(TextStyle.FULL, if (key == "mon2") Locale.ENGLISH else Locale.getDefault())
        "w", "w2" -> time.dayOfWeek.getDisplayName(TextStyle.FULL, if (key == "w2") Locale.ENGLISH else Locale.getDefault())
        "guid" -> UUID.randomUUID().toString(); "GUID" -> UUID.randomUUID().toString().uppercase(Locale.ROOT)
        "n" -> "\r\n"
        "width", "height" -> ""
        "rna", "rn", "ra", "rx", "rX" -> {
            val alphabet = when (key) {
                "rn" -> "0123456789"; "rx" -> HEX.lowercase(Locale.ROOT); "rX" -> HEX
                "rna" -> "23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz"
                else -> "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
            }
            val n = if ('{' in token) token.substringAfter('{').dropLast(1).toIntOrNull() ?: 0 else 1
            requireConfig(n in 0..4096, "SXCU random name length is out of range.")
            buildString { repeat(n) { append(alphabet.random()) } }
        }
        else -> throw UploaderError("This SXCU uses an unsupported desktop name token.")
    }
}
