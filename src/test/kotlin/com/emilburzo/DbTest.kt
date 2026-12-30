package com.emilburzo

import com.emilburzo.db.Db
import com.emilburzo.service.Flight
import com.emilburzo.service.Glider
import com.emilburzo.service.Pilot
import com.emilburzo.service.Takeoff
import net.postgis.jdbc.geometry.Point
import org.junit.Assume.assumeNotNull
import org.junit.Before
import org.junit.Test
import java.sql.DriverManager
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull

/** Against an empty PostGIS at TEST_DB_HOST (user and password "postgres"); skipped without one. */
class DbTest {

    private val host: String? = System.getenv("TEST_DB_HOST")

    private fun db() = Db(host = host!!, port = "5432", user = "postgres", pass = "postgres", name = "postgres")

    private fun rows(query: String): List<String> =
        DriverManager.getConnection("jdbc:postgresql://$host/postgres", "postgres", "postgres").use { connection ->
            connection.createStatement().use { statement ->
                if (!statement.execute(query)) return emptyList()
                val rows = statement.resultSet
                generateSequence {
                    if (rows.next()) (1..rows.metaData.columnCount).joinToString("|") { "${rows.getString(it)}" } else null
                }.toList()
            }
        }

    @Before
    fun emptyDatabase() {
        assumeNotNull(host)
        rows("DROP TABLE IF EXISTS flights, pilots, takeoffs, gliders, scrape_tasks")
    }

    private val takeoff = Takeoff(id = null, name = "Igniș", centroid = Point(23.673017, 47.731383).apply { srid = 4326 })
    private val glider = Glider(id = null, name = "ADVANCE Sigma 11", category = "C")
    private val pilot = Pilot(id = null, name = "Székely István", username = "SIG")

    private fun flight(id: Long, startPoint: Point? = Point(27.16835, 47.26312)) = Flight(
        id = id, pilot = pilot, takeoff = takeoff, startTime = Date(1691574120000), startPoint = startPoint,
        type = "FAI triangle", distanceKm = 89.77, score = 125.68, airtime = 402, glider = glider, url = "https://x.org/$id",
    )

    @Test
    fun `stores a flight with everything it refers to`() {
        val db = db()
        val pilotId = db.persist(pilot)
        val takeoffId = db.persist(takeoff)
        val gliderId = db.persist(glider)
        db.persist(flight(1), pilotId, takeoffId, gliderId)
        db.persist(flight(2), pilotId, null, gliderId)

        assertEquals(
            listOf(
                "1|Székely István|SIG|Igniș|23.673017|47.731383|2023-08-09 12:42:00|27.16835|47.26312|4326|FAI triangle|89.77|125.68|402|ADVANCE Sigma 11|C|https://x.org/1",
                "2|Székely István|SIG|null|null|null|2023-08-09 12:42:00|27.16835|47.26312|4326|FAI triangle|89.77|125.68|402|ADVANCE Sigma 11|C|https://x.org/2",
            ),
            rows(
                """
                SELECT f.id, p.name, p.username, t.name, ST_X(t.centroid::geometry), ST_Y(t.centroid::geometry), start_time,
                    ST_X(start_point::geometry), ST_Y(start_point::geometry), ST_SRID(start_point::geometry),
                    type, distance_km, score, airtime, g.name, g.category, url
                FROM flights f JOIN pilots p ON p.id = pilot_id JOIN gliders g ON g.id = glider_id LEFT JOIN takeoffs t ON t.id = takeoff_id
                ORDER BY f.id
                """
            )
        )
        assertFails("the same flight twice") { db.persist(flight(1), pilotId, takeoffId, gliderId) }
    }

    @Test
    fun `finds what it stored, in the next run too`() {
        val ids = db().run { listOf(persist(pilot), persist(takeoff), persist(glider)) }
        val db = db()
        db.persist(flight(1), ids[0], ids[1], ids[2])

        assertEquals(pilot.copy(id = ids[0]), db.findPilot("SIG"))
        assertEquals(takeoff.copy(id = ids[1]), db.findTakeoff("Igniș"))
        assertEquals(glider.copy(id = ids[2]), db.findGlider("ADVANCE Sigma 11"))
        assertEquals(setOf(1L), db.findExistingFlightIds(setOf(1, 2)))

        assertNull(db.findPilot("sig"))
        assertNull(db.findTakeoff("?"))
        assertNull(db.findTakeoff(null))
        assertNull(db.findGlider(""))
        assertEquals(emptySet(), db.findExistingFlightIds(emptySet()))
    }

    @Test
    fun `keeps track of the scrape tasks`() {
        val db = db()
        db.insertScrapeTask("https://x.org/world/", "")
        db.insertScrapeTask("https://x.org/world/", "2026-05-01")
        db.insertScrapeTask("https://x.org/world/", "2026-05-01")
        db.insertScrapeTask("https://x.org/romania/", "")

        val tasks = db.findUnprocessedScrapeTasks(excludeWorld = false)
        assertEquals(listOf("https://x.org/world/ ", "https://x.org/world/ 2026-05-01", "https://x.org/romania/ "), tasks.map { "${it.url} ${it.date}" })
        assertEquals(listOf("https://x.org/romania/"), db.findUnprocessedScrapeTasks(excludeWorld = true).map { it.url })

        db.markScrapeTaskProcessed(tasks[1].id)
        assertEquals(listOf(tasks[0], tasks[2]), db.findUnprocessedScrapeTasks(excludeWorld = false))
    }
}
