package org.stellar.anchor.platform.configurator

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.util.Properties
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.postgresql.Driver
import org.springframework.core.io.ClassPathResource
import org.stellar.anchor.platform.configurator.ConfigMap.ConfigSource.ENV

class DataConfigAdapterTest {
  private fun configOf(vararg entries: Pair<String, String>) =
    ConfigMap().apply { entries.forEach { (key, value) -> put(key, value, ENV) } }

  @BeforeEach
  fun setup() {
    val secretManager = mockk<SecretManager>()
    every { secretManager.get(any()) } returns "a-secret-for-the-test"
    mockkStatic(SecretManager::class)
    every { SecretManager.getInstance() } returns secretManager
  }

  @AfterEach
  fun tearDown() {
    unmockkAll()
  }

  private fun dbConfig(type: String = "postgres", vararg extra: Pair<String, String>) =
    configOf(
      "data.type" to type,
      "data.server" to "db.internal:5432",
      "data.database" to "anchor",
      "data.flyway_enabled" to "true",
      "data.flyway_baseline_on_migrate" to "false",
      *extra
    )

  /** What the adapter hands to Spring for this configuration. */
  private fun springProps(config: ConfigMap): Properties {
    val adapter = DataConfigAdapter()
    adapter.updateSpringEnv(config)
    return adapter.props
  }

  private fun datasourceUrl(config: ConfigMap) =
    springProps(config).getProperty("spring.datasource.url")

  /** What the PostgreSQL driver reads from the URL the adapter built. */
  private fun parsed(url: String): Properties =
    Driver.parseURL(url, null) ?: error("the driver does not accept $url")

  @Test
  fun `DBTLS-09 defaults ship prefer and an empty root cert`() {
    val defaults = ConfigHelper.loadDefaultConfig()

    assertEquals("prefer", defaults.getString("data.ssl_mode"))
    assertTrue(defaults.getString("data.ssl_root_cert").isNullOrEmpty())
    assertDoesNotThrow { ConfigReader(defaults.version).validate(defaults) }
  }

  @Test
  fun `DBTLS-09 default values file documents both keys and the driver default`() {
    val text =
      ClassPathResource("config/anchor-config-default-values.yaml")
        .inputStream
        .bufferedReader()
        .use { it.readText() }
    val comments = text.lines().filter { it.trimStart().startsWith("#") }.joinToString("\n")

    listOf(
        "ssl_mode",
        "ssl_root_cert",
        "disable",
        "allow",
        "prefer",
        "require",
        "verify-ca",
        "verify-full"
      )
      .forEach { assertTrue(comments.contains(it), "the comments of the defaults omit `$it`") }
    assertTrue(
      comments.contains("does not verify"),
      "the comments must say that prefer does not verify the certificate"
    )
  }

  @Test
  fun `DBTLS-09 schema accepts data ssl_mode and data ssl_root_cert`() {
    val reader = ConfigReader(1)

    assertDoesNotThrow {
      reader.validate(
        configOf("data.ssl_mode" to "verify-full", "data.ssl_root_cert" to "/certs/db.crt")
      )
    }
  }

  @Test
  fun `DBTLS-01 the url carries the configured sslmode in lower case`() {
    listOf("disable", "allow", "prefer", "require", "verify-ca", "verify-full").forEach { mode ->
      val url = datasourceUrl(dbConfig("postgres", "data.ssl_mode" to mode))
      assertEquals(mode, parsed(url).getProperty("sslmode"), mode)
    }
  }

  @Test
  fun `DBTLS-01 the url carries sslmode prefer when data ssl_mode is not set`() {
    val url = datasourceUrl(dbConfig())

    assertEquals("prefer", parsed(url).getProperty("sslmode"))
  }

  @Test
  fun `DBTLS-02 the url carries sslrootcert when data ssl_root_cert is set and not otherwise`() {
    val with =
      datasourceUrl(
        dbConfig(
          "postgres",
          "data.ssl_mode" to "verify-full",
          "data.ssl_root_cert" to "/certs/db.crt"
        )
      )
    val without = datasourceUrl(dbConfig("postgres", "data.ssl_mode" to "verify-full"))

    assertEquals("/certs/db.crt", parsed(with).getProperty("sslrootcert"))
    assertNull(parsed(without).getProperty("sslrootcert"))
    assertFalse(without.contains("sslrootcert"))
  }

  @Test
  fun `DBTLS-03 the pool and flyway get the identical url`() {
    val props =
      springProps(
        dbConfig(
          "postgres",
          "data.ssl_mode" to "verify-full",
          "data.ssl_root_cert" to "/certs/db.crt"
        )
      )

    val poolUrl = props.getProperty("spring.datasource.url")
    assertTrue(poolUrl.contains("sslmode=verify-full"))
    assertEquals(poolUrl, props.getProperty("spring.flyway.url"))
  }

  @Test
  fun `DBTLS-10 no data schema can change the sslmode and the driver reads the schema back`() {
    listOf(
        "public&sslmode=disable",
        "public&sslmode=verify-full&sslrootcert=/certs/db.crt",
        "a=b",
        "x?y",
        "x#y",
        "x%y",
        "x%26sslmode%3Ddisable"
      )
      .forEach { schema ->
        val url =
          datasourceUrl(
            dbConfig("postgres", "data.ssl_mode" to "verify-full", "data.schema" to schema)
          )
        val read = parsed(url)

        assertEquals("verify-full", read.getProperty("sslmode"), schema)
        assertEquals(schema, read.getProperty("currentSchema"), schema)
        assertNull(read.getProperty("sslrootcert"), schema)
      }
  }

  @Test
  fun `DBTLS-11 no data database can change the sslmode and the driver reads the name back`() {
    listOf("db?sslmode=disable", "a&b", "a#b", "a%b", "db sslmode=disable").forEach { database ->
      val config =
        dbConfig("postgres", "data.ssl_mode" to "verify-full").also {
          it.put("data.database", database, ENV)
        }
      val read = parsed(datasourceUrl(config))

      assertEquals("verify-full", read.getProperty("sslmode"), database)
      assertEquals(database, read.getProperty("PGDBNAME"), database)
    }
  }

  @Test
  fun `DBTLS-12 no data ssl_root_cert can change the sslmode and the driver reads the path back`() {
    listOf("/c a&b=c?d#e%f.crt", "/certs/db.crt&sslmode=disable", "C:\\certs\\db.crt").forEach {
      path ->
      val url =
        datasourceUrl(
          dbConfig("postgres", "data.ssl_mode" to "verify-full", "data.ssl_root_cert" to path)
        )
      val read = parsed(url)

      assertEquals("verify-full", read.getProperty("sslmode"), path)
      assertEquals(path, read.getProperty("sslrootcert"), path)
    }
  }

  @Test
  fun `DBTLS-13 names made of letters digits underscore dash and dot stay unchanged in the url`() {
    val url =
      datasourceUrl(
        dbConfig(
          "postgres",
          "data.schema" to "Anchor_schema-1.v2",
          "data.ssl_root_cert" to "Root_ca-1.crt"
        )
      )

    assertTrue(url.contains("/anchor?"), url)
    assertTrue(url.contains("currentSchema=Anchor_schema-1.v2"), url)
    assertTrue(url.contains("sslrootcert=Root_ca-1.crt"), url)
  }

  @Test
  fun `DBTLS-21 an upper case mode is accepted and written in lower case`() {
    val url = datasourceUrl(dbConfig("postgres", "data.ssl_mode" to "VERIFY-FULL"))

    assertEquals("verify-full", parsed(url).getProperty("sslmode"))
    assertFalse(url.contains("VERIFY"))
  }

  @Test
  fun `DBTLS-22 a blank data ssl_mode gives prefer`() {
    listOf("", "   ").forEach { blank ->
      val url = datasourceUrl(dbConfig("postgres", "data.ssl_mode" to blank))

      assertEquals("prefer", parsed(url).getProperty("sslmode"), "[$blank]")
    }
  }

  @Test
  fun `DBTLS-23 an unset data server and data database add no failure`() {
    val config = configOf("data.type" to "postgres")

    val url = datasourceUrl(config)

    assertTrue(url.startsWith("jdbc:postgresql://null/null?currentSchema=public"), url)
  }

  @Test
  fun `DBTLS-24 aurora builds the same url as postgres`() {
    val extra =
      arrayOf(
        "data.ssl_mode" to "verify-ca",
        "data.ssl_root_cert" to "/certs/db.crt",
        "data.schema" to "anchor"
      )

    val postgres = springProps(dbConfig("postgres", *extra))
    val aurora = springProps(dbConfig("aurora", *extra))

    assertEquals(
      postgres.getProperty("spring.datasource.url"),
      aurora.getProperty("spring.datasource.url")
    )
    assertEquals(postgres.getProperty("spring.flyway.url"), aurora.getProperty("spring.flyway.url"))
    assertEquals(
      "verify-ca",
      parsed(aurora.getProperty("spring.datasource.url")).getProperty("sslmode")
    )
  }
}
