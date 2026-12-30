package com.emilburzo.service.http

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger(Http::class.java)

class Http(private val browserlessUrl: String = BROWSERLESS_URL) {

    private val client = HttpClient(CIO) {
        engine { requestTimeout = 120 * 1000 }
        install(ContentNegotiation) { jackson() }
    }

    /**
     * slower, but handles javascript by using headless chrome
     */
    fun getJsContent(url: String, waitFor: String = ".XClist", proxy: String? = null, timeoutMs: Int = 60_000): String {
        return runBlocking {
            val response = client.post(browserlessUrl) {
                contentType(ContentType.Application.Json)
                setBody(BrowserlessContent(url, waitFor = waitFor, gotoOptions = BrowserlessGotoOptions(timeoutMs), proxy = proxy))
            }
            if (!response.status.isSuccess()) {
                throw RuntimeException("Playwright service returned HTTP ${response.status.value} for $url: ${response.bodyAsText()}")
            }
            response.bodyAsText()
        }
    }

    /**
     * xcontest's API refuses plain requests from our IP, so it has to be fetched
     * through the browser as well — chrome renders the JSON body inside a <pre>.
     */
    fun getJsonContent(url: String, proxy: String? = null): String {
        val content = getJsContent(url, waitFor = "body", proxy = proxy)
        return Jsoup.parse(content).selectFirst("pre")?.wholeText() ?: content
    }

    /**
     * fastest, simple http get, no javascript support
     */
    fun getContent(url: String): String {
        return runBlocking {
            val response = client.get(url)
            if (!response.status.isSuccess()) {
                throw RuntimeException("HTTP ${response.status.value} for $url")
            }
            response.bodyAsText()
        }
    }

    /**
     * Fetch free proxy list from free-proxy-list.net, returning the proxies
     * as "scheme://host:port" strings, shuffled randomly.
     */
    fun fetchFreeProxies(): List<String> {
        // network errors come out of ktor's coroutines without our frames, so say what failed
        val proxies = try {
            parseFreeProxyList(getContent(FREE_PROXY_LIST_URL))
        } catch (e: Exception) {
            throw IllegalStateException("failed to load the free proxy list", e)
        }
        log.info("fetched ${proxies.size} free proxies")
        return proxies.shuffled()
    }
}

private val HOST_PORT = Regex("[\\w.-]+:\\d+")

/**
 * The scheme the browser needs for each listed protocol. HTTP and HTTPS are both
 * HTTP proxies, and many of the HTTP ones tunnel https too.
 */
private val PROXY_SCHEMES = mapOf("http" to "http", "https" to "http", "socks4" to "socks4", "socks5" to "socks5")

/**
 * Columns are looked up by their header so that a layout change fails loudly
 * instead of quietly yielding no proxies.
 */
fun parseFreeProxyList(html: String): List<String> {
    val table = Jsoup.parse(html).selectFirst(".fpl-list table")
        ?: error("free proxy list table not found, the page structure has probably changed")

    val headers = table.select("thead th").map { it.text().filterNot(Char::isWhitespace).lowercase() }
    val address = headers.indexOf("ip:port")
    val protocol = headers.indexOf("protocol")
    check(address >= 0 && protocol >= 0) { "unexpected free proxy list columns: $headers" }

    return table.select("tbody tr").mapNotNull { row ->
        val cells = row.select("td").map { it.text().filterNot(Char::isWhitespace) }
        val hostPort = cells.getOrNull(address)?.takeIf { HOST_PORT.matches(it) }
        val scheme = PROXY_SCHEMES[cells.getOrNull(protocol)?.lowercase()]

        if (scheme != null && hostPort != null) "$scheme://$hostPort" else null
    }
}
