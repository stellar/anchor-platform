package org.stellar.anchor.platform.data

import com.google.gson.JsonParser
import db.migration.V39__replace_nul_in_sep31_json_columns
import java.sql.Connection
import java.sql.DriverManager
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.configuration.Configuration as FlywayConfiguration
import org.flywaydb.core.api.migration.Context
import org.hibernate.SessionFactory
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy
import org.hibernate.cfg.Configuration
import org.hibernate.cfg.MappingSettings
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.stellar.anchor.api.shared.StellarTransaction
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * HackerOne #4287827: before V37 the SEP-31 `fields` and `required_info_updates` maps were stored
 * as Gson text in `VARCHAR(255)`, so a NUL was kept as the six characters `\u0000`. V37 casts both
 * columns to `json`, which keeps the escape, but Hibernate binds them as `jsonb`, which refuses it:
 * the row reads and can never be updated. These tests run the project's Flyway migrations on a real
 * PostgreSQL, plant the rows at V36 as 5.0.0 stored them, migrate, and update the row through the
 * real entity. A control schema stops at V38 to show the update fails without V39. Needs Docker.
 *
 * HackerOne #4289472 (duplicate) reaches the same failed UPDATE through two other writes: the save
 * `recordUnderpayment` makes for a 1-stroop payment (a Stellar transaction appended to the row),
 * and `notify_transaction_error` / `notify_transaction_expired` (status `error` / `expired`).
 */
@Testcontainers
class Sep31NulRepairMigrationTest {

  companion object {
    @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:15.2-alpine")

    private const val REPAIRED = "repaired"
    private const val CONTROL = "control"

    // Raw strings: the NUL is the six characters of the escape, as Gson wrote it before V37.
    // `memo` is an escaped backslash followed by a real NUL: an odd run of backslashes.
    private val POISON_FIELDS = """{"bank_account":"123\u0000456","memo":"\\\u0000"}"""
    private val POISON_RIU =
      """{"transaction":{"bank\u0000account":{"description":"d\u0000e","choices":["a\u0000","b"],"optional":false}}}"""
    // Values holding the literal text \u0000 after one or two escaped backslashes: not a NUL.
    // Spaced
    // the way jsonb writes a row after V37, so a repair that rewrites it in Gson's compact form
    // shows.
    private val ESCAPED_FIELDS = """{"note": "1\\u00002", "other": "\\\\u0000"}"""
    private val ESCAPED_RIU =
      """{"transaction":{"note":{"description":"see \\u0000","optional":true}}}"""
    private val CLEAN_FIELDS = """{"bank_account":"123456","type":"SWIFT"}"""

    /** U+FFFD, the character V39 puts in place of a NUL. */
    private val FFFD = Char(0xFFFD)

    private val textBefore = mutableMapOf<Pair<String, String>, String?>()
    private val factories = mutableListOf<SessionFactory>()

    private fun flyway(schema: String, target: String? = null): Flyway =
      Flyway.configure()
        .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        .schemas(schema)
        .locations("classpath:db/migration")
        .apply { if (target != null) target(target) }
        .load()

    private fun jdbc(schema: String): JdbcTemplate =
      SepIndexSupport.jdbc(postgres.jdbcUrl, postgres.username, postgres.password, schema)

    private fun plant(schema: String) {
      val jdbc = jdbc(schema)
      val rows =
        listOf(
          Triple("poison", POISON_FIELDS, null),
          Triple("poison-riu", CLEAN_FIELDS, POISON_RIU),
          Triple("escaped", ESCAPED_FIELDS, ESCAPED_RIU),
          Triple("clean", CLEAN_FIELDS, null),
          Triple("empty", null, null),
        )
      rows.forEach { (id, fields, riu) ->
        jdbc.update(
          "INSERT INTO sep31_transaction (id, status, fields, required_info_updates) VALUES (?, 'pending_receiver', ?, ?)",
          id,
          fields,
          riu,
        )
      }
    }

    @BeforeAll
    @JvmStatic
    fun plantAndMigrate() {
      flyway(REPAIRED, "36").migrate()
      plant(REPAIRED)
      flyway(REPAIRED).migrate()
      listOf("poison", "poison-riu", "escaped", "clean", "empty").forEach { id ->
        listOf("fields", "required_info_updates").forEach { column ->
          textBefore[id to column] = columnText(REPAIRED, id, column)
        }
      }

      flyway(CONTROL, "36").migrate()
      plant(CONTROL)
      flyway(CONTROL, "38").migrate()
    }

    @AfterAll
    @JvmStatic
    fun closeFactories() {
      factories.forEach { it.close() }
    }

    private fun columnText(schema: String, id: String, column: String): String? =
      jdbc(schema)
        .queryForList(
          "SELECT $column::text FROM sep31_transaction WHERE id = ?",
          String::class.java,
          id
        )
        .single()

    private fun sessionFactory(schema: String): SessionFactory =
      Configuration()
        .addAnnotatedClass(JdbcSep31Transaction::class.java)
        .setProperty("hibernate.connection.url", SepIndexSupport.urlFor(postgres.jdbcUrl, schema))
        .setProperty("hibernate.connection.username", postgres.username)
        .setProperty("hibernate.connection.password", postgres.password)
        .setProperty("hibernate.hbm2ddl.auto", "none")
        // Spring Boot's default, which the platform runs with.
        .setPhysicalNamingStrategy(CamelCaseToUnderscoresNamingStrategy())
        .apply { properties[MappingSettings.JSON_FORMAT_MAPPER] = NonRetainingJsonFormatMapper() }
        .buildSessionFactory()
        .also { factories += it }

    /** Loads the row through the entity, changes it and commits; returns the failure. */
    private fun updateThroughEntity(
      schema: String,
      id: String,
      change: (JdbcSep31Transaction) -> Unit = { it.status = "pending_anchor" },
    ): Throwable? =
      sessionFactory(schema).openSession().use { session ->
        runCatching {
            val tx = session.beginTransaction()
            val txn = session.find(JdbcSep31Transaction::class.java, id)
            change(txn)
            session.merge(txn)
            tx.commit()
          }
          .exceptionOrNull()
      }

    private fun rootMessage(t: Throwable): String {
      var cause = t
      while (cause.cause != null) cause = cause.cause!!
      return cause.message ?: cause.toString()
    }

    private fun connection(schema: String): Connection =
      DriverManager.getConnection(
        SepIndexSupport.urlFor(postgres.jdbcUrl, schema),
        postgres.username,
        postgres.password,
      )

    private fun json(text: String?) = JsonParser.parseString(text)

    /** The write `recordUnderpayment` makes: the 1-stroop payment appended to the row. */
    private val recordUnderpayment: (JdbcSep31Transaction) -> Unit = {
      it.stellarTransactions =
        listOf(StellarTransaction.builder().id("underpayment-hash").memo("poison").build())
    }

    private fun status(schema: String, id: String): String? =
      jdbc(schema)
        .queryForObject("SELECT status FROM sep31_transaction WHERE id = ?", String::class.java, id)
  }

  // NUL-06

  @Test
  fun `a NUL in a fields value stored before V37 is replaced with U+FFFD`() {
    assertEquals(
      json("{\"bank_account\":\"123${FFFD}456\",\"memo\":\"\\\\$FFFD\"}"),
      json(textBefore["poison" to "fields"]),
    )
  }

  // NUL-07

  @Test
  fun `a NUL in a required_info_updates key, nested value and array element is replaced`() {
    assertEquals(
      json(
        "{\"transaction\":{\"bank${FFFD}account\":{\"description\":\"d${FFFD}e\"," +
          "\"choices\":[\"a$FFFD\",\"b\"],\"optional\":false}}}"
      ),
      json(textBefore["poison-riu" to "required_info_updates"]),
    )
    assertEquals(CLEAN_FIELDS, textBefore["poison-riu" to "fields"])
  }

  // NUL-08

  @Test
  fun `without V39 the planted row cannot be updated through the entity`() {
    val failure = updateThroughEntity(CONTROL, "poison")
    assertNotNull(failure, "the control row updated, so the plant does not reproduce the report")
    assertTrue(
      rootMessage(failure!!).contains("unsupported Unicode escape sequence"),
      rootMessage(failure),
    )
  }

  @Test
  fun `after V39 the repaired rows update through the entity`() {
    listOf("poison", "poison-riu").forEach { id ->
      assertNull(updateThroughEntity(REPAIRED, id), "update of $id failed")
      assertEquals(
        "pending_anchor",
        jdbc(REPAIRED)
          .queryForObject(
            "SELECT status FROM sep31_transaction WHERE id = ?",
            String::class.java,
            id
          ),
      )
    }
  }

  // NUL-09

  @Test
  fun `rows without an unescaped NUL keep their exact text`() {
    assertEquals(ESCAPED_FIELDS, textBefore["escaped" to "fields"])
    assertEquals(ESCAPED_RIU, textBefore["escaped" to "required_info_updates"])
    assertEquals(CLEAN_FIELDS, textBefore["clean" to "fields"])
    assertNull(textBefore["clean" to "required_info_updates"])
    assertNull(textBefore["empty" to "fields"])
  }

  @Test
  fun `running the repair again on a repaired table changes nothing`() {
    val ids = listOf("poison", "poison-riu", "escaped", "clean", "empty")
    val columns = listOf("fields", "required_info_updates")
    val snapshot = ids.flatMap { id -> columns.map { (id to it) to columnText(REPAIRED, id, it) } }

    connection(REPAIRED).use { conn ->
      val context =
        object : Context {
          override fun getConfiguration(): FlywayConfiguration = flyway(REPAIRED).configuration

          override fun getConnection(): Connection = conn
        }
      V39__replace_nul_in_sep31_json_columns().migrate(context)
    }

    snapshot.forEach { (key, text) ->
      assertEquals(text, columnText(REPAIRED, key.first, key.second), "$key changed")
    }
  }

  // NUL-15

  @Test
  fun `the underpayment save and the error and expired status writes fail without V39`() {
    mapOf(
        "underpayment" to recordUnderpayment,
        "error" to { t: JdbcSep31Transaction -> t.status = "error" },
        "expired" to { t: JdbcSep31Transaction -> t.status = "expired" },
      )
      .forEach { (name, change) ->
        val failure = updateThroughEntity(CONTROL, "poison", change)
        assertNotNull(failure, "the $name write on the control row committed")
        assertTrue(
          rootMessage(failure!!).contains("unsupported Unicode escape sequence"),
          rootMessage(failure),
        )
      }
  }

  @Test
  fun `after V39 the underpayment save and the error and expired status writes commit`() {
    assertNull(updateThroughEntity(REPAIRED, "poison", recordUnderpayment))
    assertTrue(
      columnText(REPAIRED, "poison", "stellar_transactions")!!.contains("underpayment-hash"),
    )
    listOf("error", "expired").forEach { target ->
      assertNull(updateThroughEntity(REPAIRED, "poison") { it.status = target }, target)
      assertEquals(target, status(REPAIRED, "poison"))
    }
  }
}
