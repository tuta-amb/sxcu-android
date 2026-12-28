package app.sxcu

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class UploaderTest {
    private val ask: Ask = { check(it is Prompt.Endpoint); "" }

    @Test fun numericAndStringDestinationsAndLegacyRejection() {
        val p = profile("https://example.org/upload", """"DestinationType": 5,"Body":1,"FileFormName":"upload"""")
        assertTrue(p.supports(Destination.IMAGE)); assertTrue(p.supports(Destination.FILE))
        assertFalse(p.preferred(Destination.TEXT)); assertTrue(p.supports(Destination.TEXT))
        assertFalse(p.preferred(Destination.SHORTEN)); assertTrue(p.supports(Destination.SHORTEN))
        assertThrows(UploaderError::class.java) { Profile.parse("""{"Version":"13.7.1","RequestURL":"a.test"}""") }
    }

    @Test fun multipartPreservesBytesAndArguments() = fixture { server ->
        val image = byteArrayOf(0, 4, 8, 16, 127, -1)
        server.enqueue(MockResponse(body = """{"files":[{"url":"https://cdn.example.org/p.png"}]}"""))
        val p = profile(server.url("/upload").toString(), """
            "DestinationType":"ImageUploader, FileUploader", "Body":"MultipartFormData", "FileFormName":"file",
            "Arguments":{"title":"{filename}"}, "Headers":{"X-Test":"a"}, "URL":"{json:files[0].url}"
        """)
        val result = Uploader().run(p, UploadInput(Destination.IMAGE,
            file = UploadFile("p.png", "image/png", image.size.toLong()) { ByteArrayInputStream(image) }), ask)
        val request = server.takeRequest()
        assertEquals("https://cdn.example.org/p.png", result)
        assertEquals("a", request.headers["X-Test"])
        assertTrue(request.headers["Content-Type"]!!.startsWith("multipart/form-data; boundary="))
        val body = checkNotNull(request.body).utf8()
        assertTrue(body.contains("name=\"title\"\r\n\r\np.png"))
        assertTrue(body.contains("name=\"file\"; filename=\"p.png\""))
        assertTrue(checkNotNull(request.body).toByteArray().toList().windowed(image.size).contains(image.toList()))
    }

    @Test fun binaryIsStreamedWithoutFileWrapping() = fixture { server ->
        val bytes = byteArrayOf(7, 8, 9)
        server.enqueue(MockResponse(body = "https://cdn.example.org/file\n"))
        val p = profile(server.url("/file").toString(), """"DestinationType":"FileUploader","Body":"Binary","RequestMethod":"PUT"""")
        val link = Uploader().run(p, UploadInput(Destination.FILE,
            file = UploadFile("a.bin", null, -1) { ByteArrayInputStream(bytes) }), ask)
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("application/octet-stream", request.headers["Content-Type"])
        assertArrayEquals(bytes, checkNotNull(request.body).toByteArray())
        assertEquals("https://cdn.example.org/file", link)
    }

    @Test fun urlParamsAndShortening() = fixture { server ->
        server.enqueue(MockResponse(headers = Headers.headersOf("Link", "https://s.example.org/abc")))
        val p = profile(server.url("/short?from=url&lang=inline&bare").toString(), """
            "DestinationType":"URLShortener", "RequestMethod":"GET", "Parameters":{"lang":"ex p","url":"{input}"}, "URL":"{header:link}"
        """)
        val input = "https://example.org/a?a=x%2Fy&q=z+q#mark"
        assertEquals("https://s.example.org/abc", Uploader().run(p, UploadInput(Destination.SHORTEN, input), ask))
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals(input, request.url.queryParameter("url"))
        assertEquals("ex p", request.url.queryParameter("lang"))
        assertEquals("url", request.url.queryParameter("from"))
        assertTrue("bare" in request.url.queryParameterNames)
    }

    @Test fun formAndSameOriginRedirect() = fixture { server ->
        server.enqueue(MockResponse(code = 303, headers = Headers.headersOf("Location", "/done")))
        server.enqueue(MockResponse(body = "done"))
        val p = profile(server.url("/text").toString(), """
            "DestinationType":"TextUploader", "Body":"FormURLEncoded", "Arguments":{"text":"{input}"}, "URL":"{responseurl}"
        """)
        assertEquals(server.url("/done").toString(), Uploader().run(p, UploadInput(Destination.TEXT, "a+b %/"), ask))
        assertEquals("text=a%2Bb+%25%2F", checkNotNull(server.takeRequest().body).utf8())
        assertEquals("GET", server.takeRequest().method)
    }

    @Test fun jsonAndXmlEscapeInput() = fixture { server ->
        val data = "quotes \" & < > \n {filename}"
        for (kind in listOf(Body.JSON, Body.XML)) {
            server.enqueue(MockResponse(body = "<payload><url>https://example.org/uploaded</url></payload>"))
            val template = if (kind == Body.JSON) """{"text":"{input}"}""" else "<text>{input}</text>"
            val p = profile(server.url("/text").toString(), """
                "Body":"${kind.name}", "Data":${gson.toJson(template)}, "URL":"{xml:/payload/url}"
            """)
            assertEquals("https://example.org/uploaded", Uploader().run(p, UploadInput(Destination.TEXT, data), ask))
            val sent = checkNotNull(server.takeRequest().body).utf8()
            if (kind == Body.JSON) assertEquals(data, gson.fromJson(sent, com.google.gson.JsonObject::class.java)["text"].asString)
            else assertTrue(sent.contains("&quot; &amp; &lt; &gt;"))
        }
    }

    @Test fun refusesCrossOriginAndBadStatus() = fixture { server ->
        server.enqueue(MockResponse(code = 303, headers = Headers.headersOf("Location", "https://example.org/elsewhere")))
        val p = profile(server.url("/text").toString(), """"Body":"Binary", "ErrorMessage":"{json:error}"""")
        val redirect = runCatching { Uploader().run(p, UploadInput(Destination.TEXT, "hi"), ask) }.exceptionOrNull()
        assertTrue(redirect?.message.orEmpty().contains("another origin"))
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse(code = 400, body = """{"error":"Rejected"}"""))
        val invalid = runCatching { Uploader().run(p, UploadInput(Destination.TEXT, "hi"), ask) }.exceptionOrNull()
        assertEquals("Server returned HTTP 400. Rejected", invalid?.message)
    }

    @Test fun templateFunctionsAndNetworklessPrompts() = runBlocking {
        val reply = Reply("url=https://a.example.org/123", "https://a.example.org", emptyMap())
        val t = Template(input = "hello", reply = reply, ask = { (it as Prompt.Choose).options.last() })
        assertEquals("Basic dXNlcjpoZWxsbw==", t.expand("Basic {base64:user:{input}}"))
        assertEquals("https://a.example.org/123", t.expand("{regex:url=(?<actual>.+)|actual}"))
        assertEquals("{literal}|b", t.expand("\\{literal\\}\\|{select:a|b}"))
        assertNull(httpLink("javascript:alert(1)"))
        assertNull(httpLink("https://a.test@b.test"))
        assertNull(httpLink("https://a.test/ really"))
    }

    @Test fun rejectsXmlDoctypeBeforeEvaluation() = runBlocking {
        val response = Reply("<!DOCTYPE test><url>https://example.org</url>", "", emptyMap())
        val problem = runCatching { Template(reply = response, ask = ask).expand("{xml:/url}") }.exceptionOrNull()
        assertTrue(problem?.message.orEmpty().contains("document type"))
    }

    @Test fun explicitParametersOverrideInlineOnesAndRepeatsAggregate() {
        val p = profile("https://example.org/s?a=1&a=2&b=inline", """"Parameters":{"b":"explicit"},"Body":"Binary"""")
        assertEquals("1,2", p.parameters["a"])
        assertEquals("explicit", p.parameters["b"])
    }

    @Test fun rejectsUnsupportedTokensAtImport() {
        for (other in listOf(""""URL":"{nope:x}"""", """"Headers":{"a":"%un"}""", """"Arguments":{"a":"%rf{x.txt}"}""")) {
            assertThrows(UploaderError::class.java) { profile("https://example.org/u", """"Body":"MultipartFormData",$other""") }
        }
        profile("https://example.org/u", """"Body":"Binary","URL":"\\{literal\\}{json:url}"""")
    }

    @Test fun decodesResponsesByByteOrderMark() {
        val text = "https://example.org/é"
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE, Charsets.UTF_32LE, Charsets.UTF_32BE)) {
            assertEquals(text, decodeText("\uFEFF$text".toByteArray(charset)))
        }
        assertEquals(text, decodeText(text.toByteArray()))
    }

    @Test fun flagsResultsThatRepeatARequestCredential() = fixture { server ->
        val p = profile(server.url("/short?api_key=s3cretvalue").toString(), """"RequestMethod":"GET","URL":"{responseurl}"""")
        server.enqueue(MockResponse(body = "ok"))
        var flagged = false
        Uploader().run(p, UploadInput(Destination.TEXT, "x"), ask) { flagged = true }
        assertTrue(flagged)
        val clean = profile(server.url("/short?api_key=s3cretvalue").toString(), """"RequestMethod":"GET"""")
        server.enqueue(MockResponse(body = "https://example.org/done"))
        flagged = false
        Uploader().run(clean, UploadInput(Destination.TEXT, "x"), ask) { flagged = true }
        assertFalse(flagged)
    }

    @Test fun originShowsSchemeAndNonDefaultPort() {
        assertEquals("https://example.org", profile("example.org:443/u", """"Body":"Binary"""").originLabel)
        assertEquals("http://example.org:8080", profile("http://example.org:8080/u", """"Body":"Binary"""").originLabel)
    }

    private fun profile(endpoint: String, other: String) = Profile.parse(
        """{"Version":"21.0.0","RequestURL":${gson.toJson(endpoint)},$other}""")

    private fun fixture(block: suspend (MockWebServer) -> Unit): Unit = runBlocking {
        MockWebServer().use { server -> server.start(); block(server) }
    }
}
