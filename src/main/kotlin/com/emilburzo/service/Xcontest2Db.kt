package com.emilburzo.service

import com.emilburzo.db.Db
import com.emilburzo.service.http.DIRECT
import com.emilburzo.service.http.Http
import com.emilburzo.service.http.PROXY_TRY_TIMEOUT_MS
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.slf4j.LoggerFactory
import java.time.Year
import kotlin.jvm.javaClass
import kotlin.random.Random

private val log = LoggerFactory.getLogger(Xcontest2Db::class.java)

private val BASE_URLS = setOf(
    "https://www.xcontest.org/world/en/flights/",
)

class Xcontest2Db(
    private val db: Db,
    private val http: Http,
) {

    private val sites = Sites(http)

    fun fetchRecent() {
        log.info("fetching recent flights")

        val useProxy = System.getenv("USE_FREE_PROXY")?.lowercase() == "true"

        if (useProxy) {
            // without proxies nothing gets fetched, so fail the job rather than pass quietly
            val proxies = http.fetchFreeProxies()
            check(proxies.isNotEmpty()) { "no free proxies available, cannot fetch recent flights" }

            fetchRecentWithProxies(proxies)
        } else {
            processFlights(flightsListDoc = Jsoup.parse(http.getJsContent(FLIGHTS_RECENT_URL_WORLD)), world = true)
            processFlights(flightsListDoc = Jsoup.parse(http.getJsContent(FLIGHTS_RECENT_URL_ROMANIA)), world = false)
        }
    }

    internal fun fetchRecentWithProxies(proxies: List<String>) = withFirstWorkingProxy(rememberedFirst(proxies)) { proxy ->
        val romaniaDoc = try {
            fetchRomania(proxy)
        } catch (e: Exception) {
            db.proxyFailed(proxy)
            throw e
        }
        if (proxy != DIRECT) db.proxyWorked(proxy)

        processFlights(romaniaDoc, world = false, proxy = proxy)

        // Also try the world URL with this proxy — it may return additional
        // flights not in the Romania league. The country filter hash depends on
        // xcontest's API cache and may silently fail without JWT, but the
        // isTakeoffInRomania filter in the mapper prevents non-Romanian data.
        try {
            val worldDoc = Jsoup.parse(http.getJsContent(FLIGHTS_RECENT_URL_WORLD, proxy = proxy))
            processFlights(worldDoc, world = true, proxy = proxy)
        } catch (e: Exception) {
            log.warn("world URL failed with proxy $proxy (continuing with romania only): ${e.message}")
        }
    }

    /** The list changes with every fetch, and those no longer on it often still work. */
    private fun rememberedFirst(proxies: List<String>): List<String> {
        val failures = db.findWorkingProxies()
        log.info("remembered ${failures.size} proxies, ${failures.count { it.value == 0 }} worked the last time")
        return failures.keys.shuffled().sortedBy { failures[it] } + (proxies - failures.keys)
    }

    /**
     * Also the test of the proxy: the Romania URL doesn't depend on hash-based
     * country filtering or JWT, so it's a reliable one.
     */
    private fun fetchRomania(proxy: String): Document {
        val doc = Jsoup.parse(http.getJsContent(FLIGHTS_RECENT_URL_ROMANIA, proxy = proxy, timeoutMs = PROXY_TRY_TIMEOUT_MS))
        val flights = mapFlights(doc, world = false)
        check(flights.isNotEmpty()) { "0 flights for romania" }

        log.info("proxy $proxy works — got ${flights.size} romania flights")
        return doc
    }

    fun populate() {
        log.info("populating scrape tasks")

        for (url in BASE_URLS) {
            val world = url.contains("/world/")

            val initialUrl = if (world) "$url#flights[sort]=reg@filter[country]=RO" else url
            val overviewDoc = Jsoup.parse(http.getJsContent(initialUrl))
            val overviewLastPageOffset = getLastPageOffset(overviewDoc, world) ?: 0

            log.info("$url: overview last page offset = $overviewLastPageOffset")

            if (overviewLastPageOffset < 900) {
                log.info("$url: under 1000-item cap, creating single task")
                db.insertScrapeTask(url, "")
            } else {
                log.info("$url: hit 1000-item cap, splitting by date")
                val dates = extractAvailableDatesWithRetry(initialUrl, overviewDoc)

                for (date in dates) {
                    db.insertScrapeTask(url, date)
                }
            }

            delay()
        }

        log.info("populate complete")
    }

    fun scrape() {
        val tasks = db.findUnprocessedScrapeTasks(excludeWorld = false)
        log.info("found ${tasks.size} unprocessed scrape tasks")

        for (task in tasks.shuffled()) {
            val world = task.url.contains("/world/")
            log.info("processing task #${task.id}: url=${task.url}, date=${task.date}")

            try {
                if (task.date.isEmpty()) {
                    scrapeWithoutDateFilter(task.url, world)
                } else {
                    scrapeWithDateFilter(task.url, task.date, world)
                }

                db.markScrapeTaskProcessed(task.id)
                log.info("marked task #${task.id} as processed")
            } catch (e: Exception) {
                log.error("failed to process task #${task.id}: ${e.message}")
            }

            delay()
        }

        log.info("scrape complete")
    }

    private fun scrapeWithoutDateFilter(url: String, world: Boolean) {
        val initialUrl = if (world) "$url#flights[sort]=reg@filter[country]=RO" else url
        val overviewDoc = Jsoup.parse(http.getJsContent(initialUrl))
        val lastPageOffset = getLastPageOffset(overviewDoc, world) ?: 0

        processFlights(overviewDoc, world)

        for (offset in 100..lastPageOffset step 100) {
            val urlPaged = if (world) {
                "$url#flights[sort]=reg@filter[country]=RO@flights[start]=$offset"
            } else {
                "$url#flights[start]=$offset"
            }
            log.info("processing: $urlPaged")

            val flightsListDocPaged = Jsoup.parse(http.getJsContent(urlPaged))
            processFlights(flightsListDocPaged, world)

            delay()
        }
    }

    private fun scrapeWithDateFilter(url: String, date: String, world: Boolean) {
        val dateUrl = if (world) {
            "$url#flights[sort]=reg@filter[country]=RO@filter[date]=$date"
        } else {
            "$url#filter[date]=$date"
        }
        log.info("processing date: $date for $url")

        val firstPageDoc = Jsoup.parse(http.getJsContent(dateUrl))
        val lastPageOffset = getLastPageOffset(firstPageDoc, world) ?: 0

        log.info("date $date: last page offset = $lastPageOffset")

        processFlights(firstPageDoc, world)

        for (offset in 100..lastPageOffset step 100) {
            val urlPaged = if (world) {
                "$url#flights[sort]=reg@filter[country]=RO@filter[date]=$date@flights[start]=$offset"
            } else {
                "$url#filter[date]=$date@flights[start]=$offset"
            }
            log.info("processing: $urlPaged")

            val flightsListDocPaged = Jsoup.parse(http.getJsContent(urlPaged))
            processFlights(flightsListDocPaged, world)

            delay()
        }
    }

    private fun extractAvailableDatesWithRetry(url: String, initialDoc: Document, maxRetries: Int = 10): List<String> {
        val dates = extractAvailableDatesFromDoc(initialDoc)
        if (dates.isNotEmpty()) {
            log.info("found ${dates.size} dates for $url")
            return dates
        }

        for (attempt in 1..maxRetries) {
            log.warn("found 0 dates for $url, retrying ($attempt/$maxRetries)...")
            delay(minutes = Random.nextInt(1, 4))

            val retryDoc = Jsoup.parse(http.getJsContent(url))
            val retryDates = extractAvailableDatesFromDoc(retryDoc)
            if (retryDates.isNotEmpty()) {
                log.info("found ${retryDates.size} dates for $url on retry $attempt")
                return retryDates
            }
        }

        error("no dates found for $url after $maxRetries retries but it exceeds the 1000-item cap")
    }

    private fun getLastPageOffset(flightsListDoc: Document, world: Boolean): Int? {
        val needle = if (world) "last page" else "ultima pagină"
        val pgEdges = flightsListDoc.select(".pg-edge")
        for (pgEdge in pgEdges) {
            if (pgEdge.attr("title") == needle) {
                val href = pgEdge.attr("href")
                return href.split("=").lastOrNull()?.toInt()
            }
        }

        return null
    }

    private fun processFlights(flightsListDoc: Document, world: Boolean, proxy: String? = null) {
        val flightsAll = mapFlights(flightsListDoc, world)
        log.info("parsed ${flightsAll.size} flights")

        // fetch the ones we already know
        val existingFlightIds = getExistingFlightIds(flightsAll)
        log.info("found ${existingFlightIds.size} existing flights")

        // excluding those we already know about
        val flights = flightsAll.filterNot { it.id in existingFlightIds }
        log.info("found ${flights.size} new flights")

        // persist
        val volume = mapVolume(flightsListDoc) ?: Year.now().toString()
        val persisted = flights.count { persist(it, volume, proxy) }
        log.info("persisted $persisted of ${flights.size} flights")
    }

    private fun getExistingFlightIds(flights: List<Flight>): Set<Long> {
        val flightIds = flights.map { it.id }.toSet()
        return db.findExistingFlightIds(flightIds)
    }

    /**
     * @return whether the flight was persisted — a flight we can't place on the
     * map yet is left alone rather than stored with made up coordinates, so the
     * next run picks it up again (it never enters the "existing flights" set).
     */
    private fun persist(flight: Flight, volume: String, proxy: String?): Boolean {
        val takeoff = resolveTakeoff(flight.takeoff, volume, proxy)
        val startPoint = flight.startPoint ?: takeoff?.centroid

        if (startPoint == null) {
            log.error(
                "could not resolve coordinates for takeoff '${flight.takeoff?.name}' " +
                        "(site ${flight.takeoff?.siteId}), leaving flight ${flight.id} for the next run"
            )
            return false
        }

        val pilotId = getOrCreate(flight.pilot)
        val takeoffId = getOrCreate(takeoff)
        val gliderId = getOrCreate(flight.glider)

        log.info("trying to persist flight: $flight, pilotId: $pilotId, takeoffId: $takeoffId, gliderId: $gliderId")

        db.persist(
            flight = flight.copy(startPoint = startPoint),
            pilotId = pilotId,
            takeoffId = takeoffId,
            gliderId = gliderId,
        )

        return true
    }

    /**
     * Fills in the coordinates of takeoffs the flights list only gave us a site
     * id for (see [mapTakeoffSiteId]), looking first in our own takeoffs table —
     * which keeps start points consistent with the flights we already have and
     * covers every takeoff we have scraped before — and falling back to
     * xcontest's sites API for sites we have never seen.
     */
    private fun resolveTakeoff(takeoff: Takeoff?, volume: String, proxy: String?): Takeoff? {
        takeoff ?: return null

        if (takeoff.centroid != null) {
            return takeoff
        }

        val known = db.findTakeoff(takeoff.name)
        if (known?.centroid != null) {
            return takeoff.copy(id = known.id, centroid = known.centroid)
        }

        val siteId = takeoff.siteId ?: return takeoff
        val position = sites.findPosition(siteId, volume, proxy) ?: return takeoff
        log.info("resolved new takeoff '${takeoff.name}' to $position via site $siteId")

        return takeoff.copy(centroid = position)
    }

    private fun getOrCreate(glider: Glider): Long {
        val db = db.findGlider(glider.name)
        if (db != null) {
            return db.id!!
        }
        return this.db.persist(glider)
    }

    private fun getOrCreate(takeoff: Takeoff?): Long? {
        takeoff ?: return null

        if (takeoff.name == "?") {
            return null
        }

        // already looked up while resolving the coordinates
        takeoff.id?.let { return it }

        val existing = db.findTakeoff(takeoff.name)
        if (existing != null) {
            return existing.id
        }
        return db.persist(takeoff)
    }

    private fun getOrCreate(pilot: Pilot): Long {
        val db = db.findPilot(pilot.username)
        if (db != null) {
            return db.id!!
        }
        return this.db.persist(pilot)
    }

}

/**
 * Calls [fetch] with each proxy until one doesn't throw. Only when all of them
 * failed is it called with [DIRECT], whose failure is the caller's.
 */
fun withFirstWorkingProxy(proxies: List<String>, fetch: (String) -> Unit) {
    for (proxy in proxies) {
        log.info("trying proxy: $proxy")
        try {
            return fetch(proxy)
        } catch (e: Exception) {
            log.warn("proxy $proxy failed: ${e.message}")
        }
    }

    log.warn("all ${proxies.size} proxies failed, trying a direct connection")
    fetch(DIRECT)
}

private val DATE_PATTERN = Regex("\\d{4}-\\d{2}-\\d{2}")

/**
 * Extract available dates from the date filter dropdown in the rendered HTML.
 *
 * The dropdown is a <select> inside the filter form. The value attribute
 * may be a bare date ("2025-09-30") or include a flight count suffix
 * ("2025-09-30 [10]"). We extract the YYYY-MM-DD portion in either case.
 */
fun extractAvailableDatesFromDoc(doc: Document): List<String> {
    for (select in doc.select("select")) {
        val options = select.select("option")
        val dateValues = options.mapNotNull { option ->
            val value = option.attr("value")
            DATE_PATTERN.find(value)?.value
        }
        if (dateValues.isNotEmpty()) {
            return dateValues
        }
    }
    return emptyList()
}

private fun delay(minutes: Int = Random.nextInt(5, 30)) {
    val sleepMillis = minutes * 60 * 1000L
    log.info("sleeping for $minutes minutes...")
    Thread.sleep(sleepMillis)
}