package app.receiptshare

import org.slf4j.LoggerFactory
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import javax.sql.DataSource

class SchemaInitialization(dataSource: DataSource) {
    init {
        val log = LoggerFactory.getLogger(SchemaInitialization::class.java)
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY)")
                val version = statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version").use { rs -> rs.next(); rs.getInt(1) }
                val migrations = mapOf(
                    1 to "db/migration/V1__initial.sql",
                    2 to "db/migration/V2__paid_status.sql",
                    3 to "db/migration/V3__item_discount_split.sql",
                    4 to "db/migration/V4__item_discounts.sql",
                    5 to "db/migration/V5__discount_included.sql",
                    6 to "db/migration/V6__whole_receipt_discounts.sql",
                    7 to "db/migration/V7__gross_item_discounts.sql",
                    8 to "db/migration/V8__share_links.sql",
                    9 to "db/migration/V9__legacy_gross_allocations.sql"
                )
                require(version in 0..migrations.keys.max()) { "Database was created by a newer version of the app" }
                val pending = migrations.keys.filter { it > version }.sorted()
                log.info("SQLite schema at version {}; {} pending migration(s){}", version, pending.size,
                    if (pending.isEmpty()) "" else ": ${pending.joinToString()}")
                if (pending.isNotEmpty()) {
                    statement.execute("PRAGMA foreign_keys = OFF")
                    try {
                        for (target in pending) {
                            log.info("Applying migration V{} ({})", target, migrations.getValue(target))
                            connection.autoCommit = false
                            try {
                                ResourceDatabasePopulator(ClassPathResource(migrations.getValue(target))).populate(connection)
                                statement.executeUpdate("INSERT INTO schema_version(version) VALUES ($target)")
                                connection.commit()
                            } catch (error: Exception) {
                                connection.rollback()
                                throw error
                            } finally { connection.autoCommit = true }
                        }
                    } finally {
                        statement.execute("PRAGMA foreign_keys = ON")
                        val broken = statement.executeQuery("PRAGMA foreign_key_check").use { rs ->
                            buildList { while (rs.next()) add(rs.getString(1)) }
                        }
                        require(broken.isEmpty()) { "Foreign key violations after schema migration: $broken" }
                    }
                }
            }
        }
    }
}
