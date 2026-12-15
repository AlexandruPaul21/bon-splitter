package app.receiptshare

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.sqlite.SQLiteDataSource
import java.nio.file.Path

class ShareLinkMigrationTest {
    private fun source(dir: Path): SQLiteDataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${dir.resolve("t.sqlite")}" }

    @Test
    fun `V9 rescales legacy gross allocations to the net price and leaves valid rows alone`(@TempDir dir: Path) {
        val dataSource = source(dir)
        SchemaInitialization(dataSource)
        val jdbc = JdbcTemplate(dataSource)
        jdbc.update("INSERT INTO groups(id, name, currency) VALUES ('g', 'G', 'RON')")
        jdbc.update("INSERT INTO members(id, group_id, name) VALUES ('a', 'g', 'Ann'), ('b', 'g', 'Ben')")
        jdbc.update("INSERT INTO receipts(id, group_id, status, subtotal, total, payer_id) VALUES ('r', 'g', 'CONFIRMED', 900, 900, 'a')")
        jdbc.update("INSERT INTO receipt_items(id, receipt_id, position, description, amount, mode, discount, discount_mode) VALUES ('i1', 'r', 0, 'Mici', 1499, 'AMOUNT', 630, 'PRICE')")
        jdbc.update("INSERT INTO allocations(item_id, member_id, value) VALUES ('i1', 'a', 749), ('i1', 'b', 750)")
        jdbc.update("INSERT INTO receipt_items(id, receipt_id, position, description, amount, mode, discount, discount_mode) VALUES ('i2', 'r', 1, 'Caife', 120, 'AMOUNT', 20, 'PRICE')")
        jdbc.update("INSERT INTO allocations(item_id, member_id, value) VALUES ('i2', 'a', 100)")
        jdbc.update("INSERT INTO receipt_items(id, receipt_id, position, description, amount, mode, discount, discount_mode) VALUES ('i3', 'r', 2, 'Paine', 60, 'AMOUNT', 10, 'FINAL')")
        jdbc.update("INSERT INTO allocations(item_id, member_id, value) VALUES ('i3', 'b', 60)")

        jdbc.update("DELETE FROM schema_version WHERE version = 9")
        SchemaInitialization(dataSource)

        assertEquals(869, jdbc.queryForObject("SELECT SUM(value) FROM allocations WHERE item_id = 'i1'", Int::class.java))
        assertEquals(listOf(434, 435), jdbc.query("SELECT value FROM allocations WHERE item_id = 'i1' ORDER BY member_id", { rs, _ -> rs.getInt(1) }))
        assertEquals(100, jdbc.queryForObject("SELECT SUM(value) FROM allocations WHERE item_id = 'i2'", Int::class.java))
        assertEquals(60, jdbc.queryForObject("SELECT SUM(value) FROM allocations WHERE item_id = 'i3'", Int::class.java))
    }

    @Test
    fun `startup mints share tokens for confirmed and paid receipts but never for drafts`(@TempDir dir: Path) {
        val dataSource = source(dir)
        SchemaInitialization(dataSource)
        val jdbc = JdbcTemplate(dataSource)
        jdbc.update("INSERT INTO groups(id, name, currency) VALUES ('g', 'G', 'RON')")
        jdbc.update("INSERT INTO receipts(id, group_id, status, subtotal, total) VALUES ('confirmed', 'g', 'CONFIRMED', 10, 10), ('paid', 'g', 'PAID', 20, 20), ('draft', 'g', 'DRAFT', 5, 5)")

        ReceiptRepository(jdbc).mintMissingShareTokens()
        ReceiptRepository(jdbc).mintMissingShareTokens()

        assertEquals(setOf("confirmed", "paid"), jdbc.query("SELECT receipt_id FROM share_links", { rs, _ -> rs.getString(1) }).toSet())
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM share_links", Int::class.java))
    }
}
