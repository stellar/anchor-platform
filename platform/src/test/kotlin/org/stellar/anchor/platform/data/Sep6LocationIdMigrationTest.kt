package org.stellar.anchor.platform.data

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/** LOC-06 (ANCHOR-600): V40 adds `sep6_transaction.location_id`. Needs Docker. */
@Testcontainers
class Sep6LocationIdMigrationTest {
  companion object {
    @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:15.2-alpine")
    private const val SCHEMA = "main"
  }

  private fun migrateTo(version: String) =
    Flyway.configure()
      .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
      .schemas(SCHEMA)
      .locations("classpath:db/migration")
      .target(version)
      .load()
      .migrate()

  @Test
  fun `V40 adds a nullable location_id column and keeps the existing rows`() {
    migrateTo("39")
    val jdbc = SepIndexSupport.jdbc(postgres.jdbcUrl, postgres.username, postgres.password, SCHEMA)
    jdbc.update("INSERT INTO sep6_transaction (id, refund_memo) VALUES ('old', 'memo')")

    migrateTo("40")

    assertEquals(
      mapOf("id" to "old", "refund_memo" to "memo", "location_id" to null),
      jdbc.queryForMap("SELECT id, refund_memo, location_id FROM sep6_transaction").toMap(),
    )
    assertEquals(
      mapOf(
        "data_type" to "character varying",
        "character_maximum_length" to 255,
        "is_nullable" to "YES",
      ),
      jdbc
        .queryForMap(
          "SELECT data_type, character_maximum_length, is_nullable" +
            " FROM information_schema.columns WHERE table_schema = '$SCHEMA'" +
            " AND table_name = 'sep6_transaction' AND column_name = 'location_id'"
        )
        .toMap(),
    )
  }
}
