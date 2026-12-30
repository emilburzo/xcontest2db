package com.emilburzo.db

import com.emilburzo.service.Flight
import com.emilburzo.service.Glider
import com.emilburzo.service.Pilot
import com.emilburzo.service.ScrapeTask
import com.emilburzo.service.Takeoff
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.notLike
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.joda.time.DateTime
import com.emilburzo.service.TIMEZONE
import org.joda.time.DateTimeZone
import java.util.*

/**
 * Created by emil on 07.12.2019.
 */
fun toLocalDateTime(date: Date): DateTime {
    return DateTime(date.time, DateTimeZone.forID(TIMEZONE))
}

internal const val MAX_PROXY_FAILURES = 3

class Db(
    host: String = System.getenv("DB_HOST"),
    port: String = System.getenv("DB_PORT") ?: "5432",
    user: String = System.getenv("DB_USER") ?: "xcontest",
    pass: String = System.getenv("DB_PASS"),
    name: String = System.getenv("DB_NAME") ?: "xcontest"
) {

    init {
        Database.connect(
            url = "jdbc:postgresql://$host:$port/$name",
            driver = "org.postgresql.Driver",
            user = user,
            password = pass
        )

        // create tables if they don't already exist
        transaction {
            SchemaUtils.create(DbFlight, DbScrapeTask, DbWorkingProxy)
            exec("ALTER TABLE working_proxies ADD COLUMN IF NOT EXISTS failures INT DEFAULT 0 NOT NULL")
        }
    }

    fun persist(flight: Flight, pilotId: Long, takeoffId: Long?, gliderId: Long) {
        val start = requireNotNull(flight.startPoint) { "flight ${flight.id} has no start point" }

        transaction {
            DbFlight.insert {
                it[id] = flight.id
                it[pilot] = EntityID(pilotId, DbPilot)
                if (takeoffId != null) {
                    it[takeoff] = EntityID(takeoffId, DbTakeoff)
                }
                it[startTime] = toLocalDateTime(flight.startTime)
                it[startPoint] = start
                it[type] = flight.type
                it[distanceKm] = flight.distanceKm
                it[score] = flight.score
                it[airtime] = flight.airtime
                it[glider] = EntityID(gliderId, DbGlider)
                it[url] = flight.url
            }
        }
    }

    fun persist(pilot: Pilot): Long {
        return transaction {
            DbPilot.insertAndGetId {
                it[name] = pilot.name
                it[username] = pilot.username
            }.value
        }
    }

    fun persist(takeoff: Takeoff): Long {
        val point = requireNotNull(takeoff.centroid) { "takeoff '${takeoff.name}' has no centroid" }

        return transaction {
            DbTakeoff.insertAndGetId {
                it[name] = takeoff.name
                it[centroid] = point
            }.value
        }
    }

    fun persist(glider: Glider): Long {
        return transaction {
            DbGlider.insertAndGetId {
                it[name] = glider.name
                it[category] = glider.category
            }.value
        }
    }

    fun findExistingFlightIds(ids: Set<Long>): Set<Long> {
        return transaction {
            DbFlight.select(DbFlight.id).where { DbFlight.id.inList(ids) }
                .map { it[DbFlight.id] }
                .toSet()
        }
    }

    fun findPilot(username: String): Pilot? {
        return transaction {
            DbPilot.selectAll().where { DbPilot.username.eq(username) }
                .limit(1)
                .map {
                    Pilot(
                        id = it[DbPilot.id].value,
                        name = it[DbPilot.name],
                        username = it[DbPilot.username]
                    )
                }.firstOrNull()
        }
    }

    fun findGlider(name: String): Glider? {
        return transaction {
            DbGlider.selectAll().where { DbGlider.name.eq(name) }
                .limit(1)
                .map {
                    Glider(
                        id = it[DbGlider.id].value,
                        name = it[DbGlider.name],
                        category = it[DbGlider.category]
                    )
                }.firstOrNull()
        }
    }

    fun findTakeoff(name: String?): Takeoff? {
        name ?: return null

        return transaction {
            DbTakeoff.selectAll().where { DbTakeoff.name.eq(name) }
                .limit(1)
                .map {
                    Takeoff(
                        id = it[DbTakeoff.id].value,
                        name = it[DbTakeoff.name],
                        centroid = it[DbTakeoff.centroid]
                    )
                }.firstOrNull()
        }
    }

    /** With how many times each has failed since it last worked. */
    fun findWorkingProxies(): Map<String, Int> {
        return transaction {
            DbWorkingProxy.selectAll().associate { it[DbWorkingProxy.url] to it[DbWorkingProxy.failures] }
        }
    }

    fun proxyWorked(url: String) {
        transaction {
            DbWorkingProxy.upsert {
                it[DbWorkingProxy.url] = url
                it[failures] = 0
            }
        }
    }

    /** Does nothing for a proxy that never worked. */
    fun proxyFailed(url: String) {
        transaction {
            DbWorkingProxy.update({ DbWorkingProxy.url eq url }) { it[failures] = failures + 1 }
            DbWorkingProxy.deleteWhere { failures greaterEq MAX_PROXY_FAILURES }
        }
    }

    fun insertScrapeTask(url: String, date: String) {
        transaction {
            DbScrapeTask.insertIgnore {
                it[DbScrapeTask.url] = url
                it[DbScrapeTask.date] = date
            }
        }
    }

    fun findUnprocessedScrapeTasks(excludeWorld: Boolean): List<ScrapeTask> {
        return transaction {
            val query = DbScrapeTask.selectAll().where { DbScrapeTask.processed eq false }

            if (excludeWorld) {
                query.andWhere { DbScrapeTask.url notLike "%world%" }
            }

            query.orderBy(DbScrapeTask.id)
                .map {
                    ScrapeTask(
                        id = it[DbScrapeTask.id].value,
                        url = it[DbScrapeTask.url],
                        date = it[DbScrapeTask.date],
                    )
                }
        }
    }

    fun markScrapeTaskProcessed(taskId: Long) {
        transaction {
            DbScrapeTask.update({ DbScrapeTask.id eq taskId }) {
                it[processed] = true
            }
        }
    }
}

