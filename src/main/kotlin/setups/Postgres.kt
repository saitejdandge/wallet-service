package com.ledger.setups

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.server.application.*
import javax.sql.DataSource

/**
 * Makes a pool of connections to a Postgres database.
 *
 * Every request borrows its own connection from the pool and gives it back when it is done,
 * so several transactions can run at the same time and Postgres decides who waits (row locks).
 *
 * In order to connect to your running Postgres process,
 * please specify the following parameters in your configuration file:
 * - postgres.url -- Url of your running database process, usually "jdbc:postgresql://host:port/database".
 * - postgres.user -- Username for database connection
 * - postgres.password -- Password for database connection
 * - postgres.poolSize -- (optional) how many connections the pool may open, 10 by default
 *
 * @param embedded -- if [true] defaults to an embedded database for tests that runs locally in the same process.
 * In this case you don't have to provide any parameters in configuration file, and you don't have to run a process.
 *
 * @return [DataSource] the pool. It is closed when the application stops.
 * */
fun Application.connectToPostgres(embedded: Boolean): DataSource {
    val config = environment.config
    val hikari = HikariConfig()

    if (embedded) {
        log.info("Using embedded H2 database for testing; add postgres.url to the configuration to use postgres")
        hikari.jdbcUrl = "jdbc:h2:mem:test;DB_CLOSE_DELAY=-1"
        hikari.username = "root"
        hikari.password = ""
    } else {
        val url = config.property("postgres.url").getString()
        log.info("Connecting to postgres database at $url")
        hikari.jdbcUrl = url
        hikari.username = config.property("postgres.user").getString()
        hikari.password = config.property("postgres.password").getString()
    }
    hikari.maximumPoolSize = config.propertyOrNull("postgres.poolSize")?.getString()?.toInt() ?: 10

    val dataSource = HikariDataSource(hikari)
    monitor.subscribe(ApplicationStopped) { dataSource.close() }
    return dataSource
}
