package com.emilburzo

import com.emilburzo.service.http.DIRECT
import com.emilburzo.service.http.Http
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Test
import java.net.InetSocketAddress
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Against a stand-in for the browser service. */
class HttpTest {

    private var status = 200
    private var answer = ""
    private val requests = mutableListOf<Pair<String?, String>>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            requests += exchange.requestHeaders.getFirst("Content-Type") to exchange.requestBody.readBytes().decodeToString()
            val bytes = answer.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}/content"
    private val http = Http(browserlessUrl = url)

    @After
    fun stop() = server.stop(0)

    private fun assertSent(expected: String) {
        val (contentType, body) = requests.single()
        assertEquals("application/json", contentType?.substringBefore(";"))
        assertEquals(ObjectMapper().readTree(expected), ObjectMapper().readTree(body))
    }

    @Test
    fun `asks for a page without a proxy`() {
        answer = "<p>Igniș</p>"

        assertEquals("<p>Igniș</p>", http.getJsContent("https://x.org/#a[b]=1"))
        assertSent("""{"url":"https://x.org/#a[b]=1","waitFor":".XClist","gotoOptions":{"timeout":60000}}""")
    }

    @Test
    fun `asks for a page through a proxy`() {
        http.getJsContent("https://x.org/", proxy = DIRECT)

        assertSent("""{"url":"https://x.org/","waitFor":".XClist","gotoOptions":{"timeout":60000},"proxy":"direct"}""")
    }

    @Test
    fun `passes the timeout on`() {
        http.getJsContent("https://x.org/", proxy = "http://a:1", timeoutMs = 25_000)

        assertSent("""{"url":"https://x.org/","waitFor":".XClist","gotoOptions":{"timeout":25000},"proxy":"http://a:1"}""")
    }

    @Test
    fun `reads the JSON the browser shows`() {
        answer = """<html><body><pre>{"id":1,"a":"b &amp;  c"}</pre></body></html>"""

        assertEquals("""{"id":1,"a":"b &  c"}""", http.getJsonContent("https://x.org/api"))
    }

    @Test
    fun `fails on an error, with its text`() {
        status = 500
        answer = "net::ERR_PROXY_CONNECTION_FAILED"

        val error = assertFailsWith<RuntimeException> { http.getJsContent("https://x.org/") }
        assertContains(error.message!!, "HTTP 500")
        assertContains(error.message!!, "net::ERR_PROXY_CONNECTION_FAILED")
        assertFailsWith<RuntimeException> { http.getContent(url) }
    }
}
