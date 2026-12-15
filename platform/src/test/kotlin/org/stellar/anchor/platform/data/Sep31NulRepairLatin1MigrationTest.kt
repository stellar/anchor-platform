package org.stellar.anchor.platform.data

import com.google.gson.JsonParser
import db.migration.V39__replace_nul_in_sep31_json_columns
import java.sql.DriverManager
import org.flywaydb.core.Flyway
import org.hibernate.SessionFactory
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy
import org.hibernate.cfg.Configuration
import org.hibernate.cfg.MappingSettings
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.JdbcTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * HackerOne #4287827, reporter's follow-up: a database in LATIN1 can hold the `\u0000` escape in a
 * `json` column but cannot store U+FFFD, so V39 uses `?` there. Without that the repair UPDATE
 * fails and Flyway stops the server from starting. Needs Docker.
 */
@Testcontainers
class Sep31NulRepairLatin1MigrationTest {

  companion object {
    @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:15.2-alpine")

    private const val DATABASE = "latin1"
    private const val SCHEMA = "repaired"

    private val POISON_FIELDS = """{"bank_account":"123\u0000456","memo":"\\\u0000"}"""
    private val CLEAN_FIELDS = """{"bank_account":"123456","type":"SWIFT"}"""

    private var factory: SessionFactory? = null

    private val latin1Url: String
      get() = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/$DATABASE"

    private fun jdbc(): JdbcTemplate =
      SepIndexSupport.jdbc(latin1Url, postgres.username, postgres.password, SCHEMA)

    private fun flyway(target: String? = null): Flyway =
      Flyway.configure()
        .dataSource(latin1Url, postgres.username, postgres.password)
        .schemas(SCHEMA)
        .locations("classpath:db/migration")
        .apply { if (target != null) target(target) }
        .load()

    @BeforeAll
    @JvmStatic
    fun createLatin1DatabasePlantAndMigrate() {
      DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use {
        it.createStatement().use { st ->
          st.execute(
            "CREATE DATABASE $DATABASE ENCODING 'LATIN1' LC_COLLATE 'C' LC_CTYPE 'C' TEMPLATE template0"
          )
        }
      }
      flyway("36").migrate()
      listOf("poison" to POISON_FIELDS, "clean" to CLEAN_FIELDS).forEach { (id, fields) ->
        jdbc()
          .update(
            "INSERT INTO sep31_transaction (id, status, fields) VALUES (?, 'pending_receiver', ?)",
            id,
            fields,
          )
      }
      flyway().migrate()
    }

    @AfterAll
    @JvmStatic
    fun closeFactory() {
      factory?.close()
    }

    private fun fieldsText(id: String): String? =
      jdbc()
        .queryForObject(
          "SELECT fields::text FROM sep31_transaction WHERE id = ?",
          String::class.java,
          id,
        )

    private fun sessionFactory(): SessionFactory =
      factory
        ?: Configuration()
          .addAnnotatedClass(JdbcSep31Transaction::class.java)
          .setProperty("hibernate.connection.url", SepIndexSupport.urlFor(latin1Url, SCHEMA))
          .setProperty("hibernate.connection.username", postgres.username)
          .setProperty("hibernate.connection.password", postgres.password)
          .setProperty("hibernate.hbm2ddl.auto", "none")
          .setPhysicalNamingStrategy(CamelCaseToUnderscoresNamingStrategy())
          .apply { properties[MappingSettings.JSON_FORMAT_MAPPER] = NonRetainingJsonFormatMapper() }
          .buildSessionFactory()
          .also { factory = it }
  }

  @Test
  fun `the test database is LATIN1 and refuses U+FFFD`() {
    assertEquals(
      "LATIN1",
      jdbc().queryForObject("SELECT current_setting('server_encoding')", String::class.java),
    )
    val failure =
      assertThrows<Exception> {
        jdbc()
          .update(
            "UPDATE sep31_transaction SET fields = ?::json WHERE id = 'clean'",
            "{\"a\":\"${V39__replace_nul_in_sep31_json_columns.REPLACEMENT}\"}"
          )
      }
    assertTrue(failure.message!!.contains("has no equivalent in encoding"), failure.message)
  }

  @Test
  fun `on a LATIN1 database V39 replaces the NUL with a question mark`() {
    assertEquals(
      JsonParser.parseString("""{"bank_account":"123?456","memo":"\\?"}"""),
      JsonParser.parseString(fieldsText("poison")),
    )
    assertEquals(CLEAN_FIELDS, fieldsText("clean"))
  }

  @Test
  fun `on a LATIN1 database the repaired row updates through the entity`() {
    val failure =
      sessionFactory().openSession().use { session ->
        runCatching {
            val tx = session.beginTransaction()
            val txn = session.find(JdbcSep31Transaction::class.java, "poison")
            txn.status = "pending_anchor"
            session.merge(txn)
            tx.commit()
          }
          .exceptionOrNull()
      }
    assertNull(failure)
    assertEquals(
      "pending_anchor",
      jdbc()
        .queryForObject(
          "SELECT status FROM sep31_transaction WHERE id = 'poison'",
          String::class.java
        ),
    )
  }

  @Test
  fun `the replacement is U+FFFD only for UTF8`() {
    assertEquals(
      V39__replace_nul_in_sep31_json_columns.REPLACEMENT,
      V39__replace_nul_in_sep31_json_columns.replacementFor("UTF8"),
    )
    listOf("LATIN1", "SQL_ASCII", "WIN1252", "EUC_JP").forEach {
      assertEquals('?', V39__replace_nul_in_sep31_json_columns.replacementFor(it), it)
    }
  }
}
