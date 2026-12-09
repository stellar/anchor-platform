package org.stellar.anchor.platform.configurator

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.postgresql.Driver
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.PropertiesPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ClassPathResource
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.platform.configurator.ConfigMap.ConfigSource.ENV
import org.stellar.anchor.platform.utils.RecordingLogger

class DataConfigAdapterTest {
  private val SSL_MODES =
    listOf("disable", "allow", "prefer", "require", "verify-ca", "verify-full")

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
    // only the comments of the two new keys count: the rest of the file already says "require"
    val block =
      text.substring(
        text.indexOf("# The TLS mode of the connection to the database"),
        text.indexOf("  ssl_root_cert:") + "  ssl_root_cert:".length
      )
    val comments = block.lines().filter { it.trimStart().startsWith("#") }.joinToString("\n")

    listOf(
        "ssl_mode",
        "ssl_root_cert",
        "disable",
        "allow",
        "prefer",
        "require",
        "verify-ca",
        "verify-full",
        "driver"
      )
      .forEach { assertTrue(comments.contains(it), "the comments of the new keys omit `$it`") }
    assertTrue(
      comments.contains("does not verify the certificate of the database server"),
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
  fun `DBTLS-02 an empty or blank data ssl_root_cert adds no sslrootcert`() {
    listOf("", "   ").forEach { blank ->
      val url =
        datasourceUrl(
          dbConfig("postgres", "data.ssl_mode" to "verify-full", "data.ssl_root_cert" to blank)
        )

      assertFalse(url.contains("sslrootcert"), "[$blank] $url")
      assertNull(parsed(url).getProperty("sslrootcert"), "[$blank]")
    }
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
  fun `DBTLS-21 every mode is accepted in upper case under a Turkish default locale`() {
    val saved = java.util.Locale.getDefault()
    java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
    try {
      SSL_MODES.forEach { mode ->
        val config = dbConfig("postgres", "data.ssl_mode" to mode.uppercase(java.util.Locale.ROOT))

        assertEquals(mode, parsed(datasourceUrl(config)).getProperty("sslmode"), mode)
        assertDoesNotThrow { DataConfigAdapter().validateSslMode(config) }
      }
    } finally {
      java.util.Locale.setDefault(saved)
    }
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

  /** A loopback listener that only counts the connections made to it. */
  private class ConnectionCounter : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val count = AtomicInteger()
    val address = "127.0.0.1:${socket.localPort}"
    val connections: Int
      get() = count.get()

    init {
      Thread {
          try {
            while (true) {
              socket.accept().close()
              count.incrementAndGet()
            }
          } catch (_: Exception) {}
        }
        .apply { isDaemon = true }
        .start()
    }

    override fun close() = socket.close()
  }

  /** Runs `validate`; a connection failure to the counter is expected and ignored. */
  private fun validateIgnoringConnection(adapter: DataConfigAdapter, config: ConfigMap) {
    try {
      adapter.validate(config)
    } catch (e: InvalidConfigException) {
      if (e.message?.contains("Unable to connect") != true) throw e
    }
  }

  private fun sslModeLines(log: RecordingLogger) = log.lines.filter { it.contains("data.ssl_mode") }

  @Test
  fun `DBTLS-04 an unknown ssl mode is rejected before any connection is opened`() {
    ConnectionCounter().use { db ->
      listOf("foo", "sslmode=require", "verify_full", "verify-full ;", "tls").forEach { mode ->
        val config =
          dbConfig("postgres", "data.ssl_mode" to mode).also {
            it.put("data.server", db.address, ENV)
          }

        val failure =
          assertThrows(InvalidConfigException::class.java) { DataConfigAdapter().validate(config) }

        val message = failure.message!!
        assertTrue(message.contains("data.ssl_mode"), message)
        listOf("disable", "allow", "prefer", "require", "verify-ca", "verify-full").forEach {
          assertTrue(message.contains(it), "[$mode] the message omits $it: $message")
        }
        assertFalse(message.contains("Unable to connect"), message)
      }
      Thread.sleep(200)
      assertEquals(0, db.connections)
    }
  }

  @Test
  fun `DBTLS-07 one warning names data ssl_mode when the mode does not verify the certificate`() {
    ConnectionCounter().use { db ->
      listOf("disable", "allow", "prefer", "require").forEach { mode ->
        val log = RecordingLogger().install()
        val config =
          dbConfig("postgres", "data.ssl_mode" to mode).also {
            it.put("data.server", db.address, ENV)
            it.put("data.database", "dbname_zz", ENV)
          }

        validateIgnoringConnection(DataConfigAdapter(), config)

        val lines = sslModeLines(log)
        assertEquals(1, lines.size, "$mode: $lines")
        assertTrue(lines[0].contains(mode), lines[0])
        assertTrue(lines[0].contains("does not verify"), lines[0])
        listOf("127.0.0.1", "dbname_zz", "a-secret-for-the-test", "jdbc:").forEach {
          assertFalse(lines[0].contains(it), "[$mode] the warning contains $it: ${lines[0]}")
        }
      }
    }
  }

  @Test
  fun `DBTLS-07 the warning is logged for the default mode when nothing is set`() {
    ConnectionCounter().use { db ->
      val log = RecordingLogger().install()
      val config = dbConfig().also { it.put("data.server", db.address, ENV) }

      validateIgnoringConnection(DataConfigAdapter(), config)

      val lines = sslModeLines(log)
      assertEquals(1, lines.size, "$lines")
      assertTrue(lines[0].contains("prefer"), lines[0])
    }
  }

  @Test
  fun `DBTLS-07 h2 and sqlite ignore data ssl_mode and log no warning`() {
    listOf("h2", "sqlite").forEach { type ->
      val log = RecordingLogger().install()

      assertDoesNotThrow {
        DataConfigAdapter().validate(dbConfig(type, "data.ssl_mode" to "prefer"))
      }
      assertDoesNotThrow { DataConfigAdapter().validate(dbConfig(type, "data.ssl_mode" to "foo")) }

      assertEquals(listOf<String>(), sslModeLines(log), type)
    }
  }

  @Test
  fun `DBTLS-08 no warning for verify-full`() {
    ConnectionCounter().use { db ->
      listOf("verify-full", "VERIFY-FULL").forEach { mode ->
        val log = RecordingLogger().install()
        val config =
          dbConfig("postgres", "data.ssl_mode" to mode).also {
            it.put("data.server", db.address, ENV)
          }

        validateIgnoringConnection(DataConfigAdapter(), config)

        assertEquals(listOf<String>(), sslModeLines(log), mode)
      }
    }
  }

  @Test
  fun `DBTLS-28 verify-ca logs one warning that the host name is not verified`() {
    ConnectionCounter().use { db ->
      listOf("verify-ca", "VERIFY-CA").forEach { mode ->
        val log = RecordingLogger().install()
        val config =
          dbConfig("postgres", "data.ssl_mode" to mode).also {
            it.put("data.server", db.address, ENV)
            it.put("data.database", "dbname_zz", ENV)
          }

        validateIgnoringConnection(DataConfigAdapter(), config)

        val lines = sslModeLines(log)
        assertEquals(1, lines.size, "$mode: $lines")
        assertTrue(lines[0].contains("verify-ca"), lines[0])
        assertTrue(lines[0].contains("host name"), lines[0])
        assertTrue(lines[0].contains("verify-full"), lines[0])
        assertEquals(lines, log.linesAt("warn").filter { it.contains("data.ssl_mode") })
        listOf("127.0.0.1", "dbname_zz", "a-secret-for-the-test", "jdbc:").forEach {
          assertFalse(lines[0].contains(it), "[$mode] the warning contains $it: ${lines[0]}")
        }
      }
    }
  }

  @Test
  fun `DBTLS-24 aurora gets the same warning and the same rejection as postgres`() {
    ConnectionCounter().use { db ->
      val log = RecordingLogger().install()
      val config =
        dbConfig("aurora", "data.ssl_mode" to "require").also {
          it.put("data.server", db.address, ENV)
        }

      validateIgnoringConnection(DataConfigAdapter(), config)

      assertEquals(1, sslModeLines(log).size, "${log.lines}")

      val bad =
        dbConfig("aurora", "data.ssl_mode" to "foo").also { it.put("data.server", db.address, ENV) }
      val failure =
        assertThrows(InvalidConfigException::class.java) { DataConfigAdapter().validate(bad) }
      assertTrue(failure.message!!.contains("data.ssl_mode"))
    }
  }

  /** An environment in which the operator set these properties, as `-D` or an env var would. */
  private fun operatorEnvironment(vararg entries: Pair<String, String>) =
    StandardEnvironment().also { env ->
      val props = Properties().apply { entries.forEach { (key, value) -> setProperty(key, value) } }
      env.propertySources.addFirst(PropertiesPropertySource("operator", props))
    }

  private val operatorUrl =
    "jdbc:postgresql://operator-host.example/anchor?sslmode=verify-full&sslrootcert=/certs/db.crt&password=topsecret"

  private fun assertRefused(key: String, type: String) {
    val env = operatorEnvironment(key to operatorUrl)

    val failure =
      assertThrows(InvalidConfigException::class.java) {
        DataConfigAdapter().preValidate(env, dbConfig(type))
      }

    val message = failure.message!!
    assertTrue(message.contains(key), message)
    assertTrue(message.contains("data.ssl_mode"), message)
    listOf("topsecret", "operator-host.example", "/certs/db.crt", "jdbc:").forEach {
      assertFalse(message.contains(it), "[$type] the message contains $it: $message")
    }
  }

  @Test
  fun `DBTLS-14 a divergent spring datasource url stops the start for postgres and aurora`() {
    listOf("postgres", "aurora").forEach { assertRefused("spring.datasource.url", it) }
  }

  @Test
  fun `DBTLS-14 the refusal does not log the url the operator set`() {
    val log = RecordingLogger().install()

    assertThrows(InvalidConfigException::class.java) {
      DataConfigAdapter()
        .preValidate(operatorEnvironment("spring.datasource.url" to operatorUrl), dbConfig())
    }

    log.lines.forEach { assertFalse(it.contains("topsecret") || it.contains("operator-host"), it) }
  }

  @Test
  fun `DBTLS-15 a divergent spring flyway url stops the start for postgres and aurora`() {
    listOf("postgres", "aurora").forEach { assertRefused("spring.flyway.url", it) }
  }

  @Test
  fun `DBTLS-17 an equal or an unset url starts as before`() {
    val config = dbConfig("postgres", "data.ssl_mode" to "verify-full")
    val built = datasourceUrl(config)

    assertDoesNotThrow { DataConfigAdapter().preValidate(StandardEnvironment(), config) }
    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(
          operatorEnvironment("spring.datasource.url" to built, "spring.flyway.url" to built),
          config
        )
    }
  }

  private fun assertPrefixAndSuffixRefused(key: String) {
    val config = dbConfig("postgres", "data.ssl_mode" to "verify-full")
    val built = datasourceUrl(config)

    listOf(built.substring(0, built.indexOf("?")), "$built&sslmode=disable", "$built ").forEach {
      val env = operatorEnvironment(key to it)

      assertThrows(
        InvalidConfigException::class.java,
        { DataConfigAdapter().preValidate(env, config) },
        "$key $it"
      )
    }
  }

  @Test
  fun `DBTLS-14 a datasource url that only starts with or only extends the built one is refused`() {
    assertPrefixAndSuffixRefused("spring.datasource.url")
  }

  @Test
  fun `DBTLS-15 a flyway url that only starts with or only extends the built one is refused`() {
    assertPrefixAndSuffixRefused("spring.flyway.url")
  }

  @Test
  fun `DBTLS-17 an empty url set by the operator is not a url and starts as before`() {
    val env = operatorEnvironment("spring.datasource.url" to "", "spring.flyway.url" to "")

    assertDoesNotThrow { DataConfigAdapter().preValidate(env, dbConfig()) }
  }

  @Test
  fun `DBTLS-18 h2 and sqlite do not refuse a datasource url the operator set`() {
    listOf("h2", "sqlite").forEach { type ->
      val env =
        operatorEnvironment(
          "spring.datasource.url" to "jdbc:h2:mem:test",
          "spring.flyway.url" to "jdbc:h2:mem:test"
        )

      assertDoesNotThrow { DataConfigAdapter().preValidate(env, dbConfig(type)) }
    }
  }

  @Test
  fun `DBTLS-19 a second run does not take the adapter's own earlier property source for the operator's`() {
    val env = StandardEnvironment()
    val context = mockk<ConfigurableApplicationContext>(relaxed = true)
    every { context.environment } returns env
    val adapter = DataConfigAdapter()
    adapter.updateSpringEnv(context, dbConfig("postgres", "data.ssl_mode" to "prefer"))
    val first = env.getProperty("spring.datasource.url")
    assertTrue(first!!.contains("sslmode=prefer"), first)

    // the same environment, another URL: only the adapter's own source holds a different value
    val config = dbConfig("postgres", "data.ssl_mode" to "verify-full")

    assertDoesNotThrow { DataConfigAdapter().preValidate(env, config) }
  }

  @Test
  fun `DBTLS-19 the operator's value is still found behind the adapter's own source`() {
    val env = operatorEnvironment("spring.datasource.url" to operatorUrl)
    val context = mockk<ConfigurableApplicationContext>(relaxed = true)
    every { context.environment } returns env
    DataConfigAdapter().updateSpringEnv(context, dbConfig())

    assertThrows(InvalidConfigException::class.java) {
      DataConfigAdapter().preValidate(env, dbConfig())
    }
  }

  private val poolPrefix = "spring.datasource.hikari.data-source-properties"

  /** An environment where the operator set an environment variable, as a container would. */
  private fun envVarEnvironment(name: String, value: String) =
    StandardEnvironment().also {
      it.propertySources.addFirst(
        SystemEnvironmentPropertySource("systemEnvironment", mapOf<String, Any>(name to value))
      )
    }

  private fun assertPoolKeyRefused(env: StandardEnvironment, type: String, expectedKey: String) {
    val failure =
      assertThrows(InvalidConfigException::class.java) {
        DataConfigAdapter().preValidate(env, dbConfig(type))
      }

    val message = failure.message!!
    assertTrue(message.contains(expectedKey), "[$type] $message")
    assertTrue(message.contains("data.ssl_mode"), message)
    listOf("topsecret", "/certs/db.crt", "verify-full").forEach {
      assertFalse(message.contains(it), "[$type] the message contains $it: $message")
    }
  }

  @Test
  fun `DBTLS-25 an ssl or currentSchema pool property stops the start for postgres and aurora`() {
    listOf("postgres", "aurora").forEach { type ->
      listOf("sslmode", "sslrootcert", "ssl", "sslfactory", "sslhostnameverifier", "sslpassword")
        .forEach { name ->
          assertPoolKeyRefused(
            operatorEnvironment("$poolPrefix.$name" to "topsecret"),
            type,
            "$poolPrefix.$name"
          )
        }
      assertPoolKeyRefused(
        operatorEnvironment("$poolPrefix.currentSchema" to "other"),
        type,
        "$poolPrefix.currentSchema"
      )
    }
  }

  @Test
  fun `DBTLS-25 the ssl prefix and currentSchema are matched in any letter case`() {
    listOf("SslMode", "SSLMODE", "SSLROOTCERT", "Ssl", "CURRENTSCHEMA", "CurrentSchema").forEach {
      assertPoolKeyRefused(operatorEnvironment("$poolPrefix.$it" to "topsecret"), "postgres", it)
    }
  }

  @Test
  fun `DBTLS-25 a key that only contains ssl is not refused`() {
    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(
          operatorEnvironment("$poolPrefix.mysslthing" to "x", "$poolPrefix.notssl" to "x"),
          dbConfig()
        )
    }
  }

  @Test
  fun `DBTLS-25 the pool property is refused when it comes as an environment variable`() {
    listOf(
        "SPRING_DATASOURCE_HIKARI_DATASOURCEPROPERTIES_SSLMODE" to "sslmode",
        "SPRING_DATASOURCE_HIKARI_DATASOURCEPROPERTIES_SSLROOTCERT" to "sslrootcert",
      )
      .forEach { (name, key) ->
        assertPoolKeyRefused(envVarEnvironment(name, "verify-full"), "postgres", "$poolPrefix.$key")
      }
  }

  @Test
  fun `DBTLS-25 the pool property refusal opens no connection and does not log the value`() {
    ConnectionCounter().use { db ->
      val log = RecordingLogger().install()
      val config = dbConfig().also { it.put("data.server", db.address, ENV) }

      assertThrows(InvalidConfigException::class.java) {
        DataConfigAdapter()
          .preValidate(operatorEnvironment("$poolPrefix.sslmode" to "topsecret"), config)
      }

      Thread.sleep(200)
      assertEquals(0, db.connections)
      log.lines.forEach { assertFalse(it.contains("topsecret"), it) }
    }
  }

  @Test
  fun `DBTLS-26 a differing hikari jdbc-url stops the start naming the key not the value`() {
    listOf("postgres", "aurora").forEach { type ->
      assertPoolKeyRefused(
        operatorEnvironment("spring.datasource.hikari.jdbc-url" to operatorUrl),
        type,
        "spring.datasource.hikari.jdbc-url"
      )
    }
    assertPoolKeyRefused(
      envVarEnvironment("SPRING_DATASOURCE_HIKARI_JDBCURL", operatorUrl),
      "postgres",
      "spring.datasource.hikari.jdbc-url"
    )
  }

  @Test
  fun `DBTLS-26 a hikari jdbc-url that only starts with or only extends the built one is refused`() {
    val built = datasourceUrl(dbConfig("postgres"))

    listOf(built.substring(0, built.indexOf("?")), "$built&sslmode=disable", "$built ").forEach {
      assertPoolKeyRefused(
        operatorEnvironment("spring.datasource.hikari.jdbc-url" to it),
        "postgres",
        "spring.datasource.hikari.jdbc-url"
      )
    }
  }

  @Test
  fun `DBTLS-26 a hikari jdbc-url equal to the built one starts`() {
    val config = dbConfig("postgres", "data.ssl_mode" to "verify-full")
    val built = datasourceUrl(config)

    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(operatorEnvironment("spring.datasource.hikari.jdbc-url" to built), config)
    }
  }

  @Test
  fun `DBTLS-29 a pool property Spring cannot bind stops the start naming the property not the value`() {
    val loop = "\${topsecret-loop}"
    listOf(
        "$poolPrefix.sslmode" to poolPrefix,
        "spring.datasource.hikari.jdbc-url" to "spring.datasource.hikari.jdbc-url",
        poolPrefix to poolPrefix
      )
      .forEach { (key, expected) ->
        val value = if (key == poolPrefix) "topsecret-scalar" else loop
        listOf("postgres", "aurora").forEach { type ->
          val log = RecordingLogger().install()
          val env = operatorEnvironment(key to value, "topsecret-loop" to loop)

          val failure =
            assertThrows(InvalidConfigException::class.java) {
              DataConfigAdapter().preValidate(env, dbConfig(type))
            }

          val message = failure.message!!
          assertTrue(message.contains(expected), "[$type $key] $message")
          assertTrue(message.contains("data.ssl_mode"), message)
          assertFalse(message.contains("topsecret"), "[$type $key] $message")
          log.lines.forEach { assertFalse(it.contains("topsecret"), "[$type $key] $it") }
        }
      }
  }

  @Test
  fun `DBTLS-29 an unresolved placeholder or h2 and sqlite with an unbindable property start`() {
    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(
          operatorEnvironment("$poolPrefix.ApplicationName" to "\${missing}"),
          dbConfig()
        )
    }
    listOf("h2", "sqlite").forEach { type ->
      assertDoesNotThrow {
        DataConfigAdapter()
          .preValidate(operatorEnvironment(poolPrefix to "scalar", "x" to "\${x}"), dbConfig(type))
      }
    }
  }

  @Test
  fun `DBTLS-27 other pool properties an empty ssl value and h2 or sqlite start as before`() {
    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(
          operatorEnvironment(
            "$poolPrefix.ApplicationName" to "anchor",
            "$poolPrefix.connectTimeout" to "10",
            "$poolPrefix.sslmode" to "",
            "spring.datasource.hikari.maximum-pool-size" to "5"
          ),
          dbConfig()
        )
    }
    listOf("h2", "sqlite").forEach { type ->
      assertDoesNotThrow {
        DataConfigAdapter()
          .preValidate(
            operatorEnvironment(
              "$poolPrefix.sslmode" to "verify-full",
              "spring.datasource.hikari.jdbc-url" to "jdbc:h2:mem:test"
            ),
            dbConfig(type)
          )
      }
    }
  }

  @Test
  fun `DBTLS-30 every spelling Spring binds to the datasource url is refused naming the canonical key`() {
    listOf(
        "spring.datasource.URL",
        "spring.datasource.Url",
        "spring.data-source.url",
        "spring.dataSource.url",
        "SPRING.DATASOURCE.URL"
      )
      .forEach { key ->
        listOf("postgres", "aurora").forEach { type ->
          assertPoolKeyRefused(
            operatorEnvironment(key to operatorUrl),
            type,
            "spring.datasource.url"
          )
        }
      }
  }

  @Test
  fun `DBTLS-30 every spelling Spring binds to the flyway url is refused naming the canonical key`() {
    listOf("spring.flyway.URL", "spring.flyway.Url", "SPRING.FLYWAY.URL").forEach { key ->
      listOf("postgres", "aurora").forEach { type ->
        assertPoolKeyRefused(operatorEnvironment(key to operatorUrl), type, "spring.flyway.url")
      }
    }
  }

  @Test
  fun `DBTLS-30 the url comes as an environment variable too`() {
    assertPoolKeyRefused(
      envVarEnvironment("SPRING_DATASOURCE_URL", operatorUrl),
      "postgres",
      "spring.datasource.url"
    )
    assertPoolKeyRefused(
      envVarEnvironment("SPRING_FLYWAY_URL", operatorUrl),
      "postgres",
      "spring.flyway.url"
    )
  }

  @Test
  fun `DBTLS-30 a spelled url that equals the built one or is empty starts`() {
    val config = dbConfig("postgres", "data.ssl_mode" to "verify-full")
    val built = datasourceUrl(config)

    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(
          operatorEnvironment("spring.datasource.URL" to built, "spring.flyway.Url" to built),
          config
        )
    }
    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(
          operatorEnvironment("spring.datasource.URL" to "", "spring.flyway.Url" to ""),
          config
        )
    }
  }

  @Test
  fun `DBTLS-30 the adapter's own source is ignored for a spelled url and the operator's is still found`() {
    val env = operatorEnvironment("spring.datasource.URL" to operatorUrl)
    val context = mockk<ConfigurableApplicationContext>(relaxed = true)
    every { context.environment } returns env
    DataConfigAdapter().updateSpringEnv(context, dbConfig("postgres", "data.ssl_mode" to "prefer"))

    assertThrows(InvalidConfigException::class.java) {
      DataConfigAdapter().preValidate(env, dbConfig("postgres", "data.ssl_mode" to "verify-full"))
    }

    val own = StandardEnvironment()
    val ownContext = mockk<ConfigurableApplicationContext>(relaxed = true)
    every { ownContext.environment } returns own
    DataConfigAdapter()
      .updateSpringEnv(ownContext, dbConfig("postgres", "data.ssl_mode" to "prefer"))
    assertDoesNotThrow {
      DataConfigAdapter().preValidate(own, dbConfig("postgres", "data.ssl_mode" to "verify-full"))
    }
  }

  @Test
  fun `DBTLS-30 with Spring's attached configurationProperties view the adapter's own source is still ignored`() {
    val env = operatorEnvironment("spring.datasource.URL" to operatorUrl)
    ConfigurationPropertySources.attach(env)
    val context = mockk<ConfigurableApplicationContext>(relaxed = true)
    every { context.environment } returns env
    DataConfigAdapter().updateSpringEnv(context, dbConfig("postgres", "data.ssl_mode" to "prefer"))

    // the operator's value is found, and so is a second run on a clean operator environment
    assertThrows(InvalidConfigException::class.java) {
      DataConfigAdapter().preValidate(env, dbConfig("postgres", "data.ssl_mode" to "verify-full"))
    }
    val clean = StandardEnvironment()
    ConfigurationPropertySources.attach(clean)
    val cleanContext = mockk<ConfigurableApplicationContext>(relaxed = true)
    every { cleanContext.environment } returns clean
    DataConfigAdapter()
      .updateSpringEnv(cleanContext, dbConfig("postgres", "data.ssl_mode" to "prefer"))

    assertDoesNotThrow {
      DataConfigAdapter().preValidate(clean, dbConfig("postgres", "data.ssl_mode" to "verify-full"))
    }
  }

  private fun twoSourceEnvironment(higher: String, lower: String, key: String) =
    StandardEnvironment().also { env ->
      env.propertySources.addFirst(
        PropertiesPropertySource("lower", Properties().apply { setProperty(key, lower) })
      )
      env.propertySources.addFirst(
        PropertiesPropertySource("higher", Properties().apply { setProperty(key, higher) })
      )
    }

  @Test
  fun `DBTLS-30 the operator's source with the higher precedence decides what is read`() {
    val config = dbConfig("postgres", "data.ssl_mode" to "verify-full")
    val built = datasourceUrl(config)
    val divergent = "jdbc:postgresql://operator-host.example/anchor?sslmode=disable"
    listOf("spring.datasource.url", "spring.flyway.url", "spring.datasource.hikari.jdbc-url")
      .forEach { key ->
        // the divergent value wins over a lower source holding the built URL: refused
        assertThrows(
          InvalidConfigException::class.java,
          { DataConfigAdapter().preValidate(twoSourceEnvironment(divergent, built, key), config) },
          key
        )
        // the built URL wins over a lower source holding a divergent value: starts, as Spring would
        assertDoesNotThrow {
          DataConfigAdapter().preValidate(twoSourceEnvironment(built, divergent, key), config)
        }
      }
  }

  @Test
  fun `DBTLS-31 a pool data source class name or jndi name stops the start for postgres and aurora`() {
    listOf(
        "spring.datasource.hikari.data-source-class-name" to "topsecret.PGSimpleDataSource",
        "spring.datasource.hikari.dataSourceClassName" to "topsecret.PGSimpleDataSource",
        "spring.datasource.hikari.data-source-jndi" to "java:comp/env/topsecret",
        "spring.datasource.hikari.DATA-SOURCE-JNDI" to "java:comp/env/topsecret"
      )
      .forEach { (key, value) ->
        listOf("postgres", "aurora").forEach { type ->
          val canonical =
            if (key.lowercase().contains("jndi")) "spring.datasource.hikari.data-source-jndi"
            else "spring.datasource.hikari.data-source-class-name"
          assertPoolKeyRefused(operatorEnvironment(key to value), type, canonical)
        }
      }
    assertPoolKeyRefused(
      envVarEnvironment("SPRING_DATASOURCE_HIKARI_DATASOURCECLASSNAME", "topsecret.Class"),
      "postgres",
      "spring.datasource.hikari.data-source-class-name"
    )
    assertPoolKeyRefused(
      envVarEnvironment("SPRING_DATASOURCE_HIKARI_DATASOURCEJNDI", "java:comp/env/topsecret"),
      "aurora",
      "spring.datasource.hikari.data-source-jndi"
    )
  }

  @Test
  fun `DBTLS-31 an empty class name or jndi name and h2 or sqlite start as before`() {
    assertDoesNotThrow {
      DataConfigAdapter()
        .preValidate(
          operatorEnvironment(
            "spring.datasource.hikari.data-source-class-name" to "",
            "spring.datasource.hikari.data-source-jndi" to ""
          ),
          dbConfig()
        )
    }
    listOf("h2", "sqlite").forEach { type ->
      assertDoesNotThrow {
        DataConfigAdapter()
          .preValidate(
            operatorEnvironment(
              "spring.datasource.hikari.data-source-class-name" to "x.Y",
              "spring.datasource.hikari.data-source-jndi" to "java:comp/env/x"
            ),
            dbConfig(type)
          )
      }
    }
  }

  @Test
  fun `DBTLS-32 the verify-ca warning names the CA that signs other parties' servers`() {
    ConnectionCounter().use { db ->
      val log = RecordingLogger().install()
      val config =
        dbConfig("postgres", "data.ssl_mode" to "verify-ca").also {
          it.put("data.server", db.address, ENV)
        }

      validateIgnoringConnection(DataConfigAdapter(), config)

      val lines = sslModeLines(log)
      assertEquals(1, lines.size, "$lines")
      assertTrue(lines[0].contains("other parties"), lines[0])
    }
  }

  // ANCHOR-1587 (HackerOne #4241206): with an entity manager bound to the whole request, the commit
  // of one JSON-RPC batch item writes the pending changes of a rejected one.
  @Test
  fun `the Spring environment turns open-in-view off`() {
    val adapter = DataConfigAdapter()

    adapter.updateSpringEnv(ConfigHelper.loadDefaultConfig())

    assertEquals(false, adapter.props["spring.jpa.open-in-view"])
  }
}
