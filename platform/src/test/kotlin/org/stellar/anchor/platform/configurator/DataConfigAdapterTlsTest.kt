package org.stellar.anchor.platform.configurator

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.PropertiesPropertySource
import org.springframework.core.env.StandardEnvironment
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.platform.config.PropertySecretConfig
import org.stellar.anchor.platform.configurator.ConfigMap.ConfigSource.ENV

/**
 * HackerOne #4257967: a database that completes TLS with a certificate for another name and asks
 * for a clear-text password must get none from the start-up check or from the migrations once the
 * operator asks for `verify-full`. The stand-in is the report's `FakePg.java` on loopback.
 */
class DataConfigAdapterTlsTest {
  private val dbUser = "anchor_db_user"
  private val dbPassword = "s3cr3t-db-password"

  @TempDir lateinit var tempDir: File

  /** The certificate the operator trusts: the real database's. */
  private val realCertificate =
    HeldCertificate.Builder()
      .commonName("db.internal")
      .addSubjectAlternativeName("db.internal")
      .build()

  @BeforeEach
  fun setup() {
    val secretManager = mockk<SecretManager>()
    every { secretManager.get(any()) } returns null
    every { secretManager.get(PropertySecretConfig.SECRET_DATA_USERNAME) } returns dbUser
    every { secretManager.get(PropertySecretConfig.SECRET_DATA_PASSWORD) } returns dbPassword
    mockkStatic(SecretManager::class)
    every { SecretManager.getInstance() } returns secretManager
  }

  @AfterEach
  fun tearDown() {
    unmockkAll()
  }

  /**
   * A PostgreSQL stand-in. It accepts the SSL request, presents a self-signed certificate for
   * another name, asks for a clear-text password and records what it receives.
   */
  private class WrongCertificateDatabase : AutoCloseable {
    private val wrongCertificate =
      HeldCertificate.Builder()
        .commonName("another-name.example")
        .addSubjectAlternativeName("another-name.example")
        .build()
    private val tls =
      HandshakeCertificates.Builder().heldCertificate(wrongCertificate).build().sslContext()
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    val passwords = CopyOnWriteArrayList<String>()
    val failedHandshakes = AtomicInteger()
    val connections = AtomicInteger()
    val address = "127.0.0.1:${socket.localPort}"

    init {
      Thread {
          try {
            while (true) {
              val client = socket.accept()
              connections.incrementAndGet()
              Thread { serve(client) }.apply { isDaemon = true }.start()
            }
          } catch (_: Exception) {}
        }
        .apply { isDaemon = true }
        .start()
    }

    private fun serve(client: Socket) {
      try {
        client.soTimeout = 5_000
        var input = DataInputStream(client.getInputStream())
        var output = DataOutputStream(client.getOutputStream())
        var length = input.readInt()
        var code = input.readInt()
        var encrypted: Socket = client
        if (code == SSL_REQUEST) {
          output.writeByte('S'.code)
          output.flush()
          val ssl = tls.socketFactory.createSocket(client, null, client.port, true) as SSLSocket
          ssl.useClientMode = false
          try {
            ssl.startHandshake()
          } catch (_: Exception) {
            failedHandshakes.incrementAndGet()
            return
          }
          encrypted = ssl
          input = DataInputStream(ssl.getInputStream())
          output = DataOutputStream(ssl.getOutputStream())
          length = input.readInt()
          code = input.readInt()
        }
        input.readFully(ByteArray(length - 8)) // the rest of the startup message
        output.writeByte('R'.code) // AuthenticationCleartextPassword
        output.writeInt(8)
        output.writeInt(3)
        output.flush()
        input.readByte() // 'p'
        val passwordLength = input.readInt()
        val password = ByteArray(passwordLength - 4)
        input.readFully(password)
        passwords.add(String(password, 0, password.size - 1))
        val error =
          "SFATAL\u0000C28P01\u0000Mprobe stop\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        output.writeByte('E'.code)
        output.writeInt(4 + error.size)
        output.write(error)
        output.flush()
        encrypted.close()
      } catch (_: Exception) {
        // a refused or dropped connection is what the tests look for
      } finally {
        client.close()
      }
    }

    /** The client gives up before the stand-in notices, so wait for the count to settle. */
    fun failedHandshakesReach(expected: Int): Boolean {
      val deadline = System.currentTimeMillis() + 3_000
      while (failedHandshakes.get() < expected && System.currentTimeMillis() < deadline) {
        Thread.sleep(20)
      }
      return failedHandshakes.get() >= expected
    }

    override fun close() = socket.close()

    companion object {
      const val SSL_REQUEST = 80877103
    }
  }

  private fun configFor(
    db: WrongCertificateDatabase,
    type: String = "postgres",
    vararg extra: Pair<String, String>
  ) =
    ConfigMap().apply {
      mapOf(
          "data.type" to type,
          "data.server" to db.address,
          "data.database" to "anchor",
          "data.flyway_enabled" to "true",
          "data.flyway_baseline_on_migrate" to "false",
        )
        .plus(extra)
        .forEach { (key, value) -> put(key, value, ENV) }
    }

  private fun realCertificatePath(): String =
    File(tempDir, "db-real.crt")
      .also { it.writeText(realCertificate.certificatePem()) }
      .absolutePath

  private fun verifyFull(db: WrongCertificateDatabase, type: String = "postgres") =
    configFor(
      db,
      type,
      "data.ssl_mode" to "verify-full",
      "data.ssl_root_cert" to realCertificatePath()
    )

  private fun springProps(config: ConfigMap): Properties =
    DataConfigAdapter().also { it.updateSpringEnv(config) }.props

  @Test
  fun `DBTLS-05 verify-full with the real certificate fails the start-up check and sends no password`() {
    WrongCertificateDatabase().use { db ->
      val failure =
        assertThrows(InvalidConfigException::class.java) {
          DataConfigAdapter().validate(verifyFull(db))
        }

      assertTrue(failure.message!!.contains("Unable to connect"), failure.message)
      assertInstanceOf(SQLException::class.java, failure.cause)
      assertTrue(db.failedHandshakesReach(1), "the stand-in was never asked for a handshake")
      assertEquals(listOf<String>(), db.passwords.toList())
    }
  }

  @Test
  fun `DBTLS-05 the same stand-in does receive the password with the default prefer`() {
    WrongCertificateDatabase().use { db ->
      assertThrows(InvalidConfigException::class.java) {
        DataConfigAdapter().validate(configFor(db))
      }

      assertEquals(listOf(dbPassword), db.passwords.toList())
    }
  }

  @Test
  fun `DBTLS-06 the flyway and the pool urls refuse the stand-in and send no password`() {
    WrongCertificateDatabase().use { db ->
      val props = springProps(verifyFull(db))

      listOf("spring.flyway.url", "spring.datasource.url").forEach { key ->
        assertThrows(SQLException::class.java) {
          DriverManager.getConnection(
            props.getProperty(key),
            props.getProperty("spring.flyway.user"),
            props.getProperty("spring.flyway.password")
          )
        }
      }

      assertTrue(db.failedHandshakesReach(2), "both urls must have reached the stand-in")
      assertEquals(listOf<String>(), db.passwords.toList())
    }
  }

  @Test
  fun `DBTLS-24 aurora with verify-full sends no password either`() {
    WrongCertificateDatabase().use { db ->
      assertThrows(InvalidConfigException::class.java) {
        DataConfigAdapter().validate(verifyFull(db, "aurora"))
      }

      assertTrue(db.failedHandshakesReach(1))
      assertEquals(listOf<String>(), db.passwords.toList())
    }
  }

  private val configManager =
    object : ConfigManager() {
      override fun initialize(context: ConfigurableApplicationContext) {}
    }

  private fun contextWith(
    vararg operatorProperties: Pair<String, String>
  ): ConfigurableApplicationContext {
    val environment = StandardEnvironment()
    val props = Properties().apply { operatorProperties.forEach { (k, v) -> setProperty(k, v) } }
    environment.propertySources.addFirst(PropertiesPropertySource("operator", props))
    return mockk<ConfigurableApplicationContext>(relaxed = true).also {
      every { it.environment } returns environment
    }
  }

  @Test
  fun `DBTLS-16 a divergent operator url stops the start with no connection to the database`() {
    WrongCertificateDatabase().use { db ->
      val operatorUrl =
        "jdbc:postgresql://${db.address}/anchor?sslmode=verify-full&sslrootcert=${realCertificatePath()}"
      val context = contextWith("spring.datasource.url" to operatorUrl)

      val thrown =
        assertThrows(RuntimeException::class.java) {
          configManager.sendToSpring(context, verifyFull(db), listOf(DataConfigAdapter()))
        }

      assertTrue(thrown.cause is InvalidConfigException, "${thrown.cause}")
      Thread.sleep(300)
      assertEquals(0, db.connections.get())
      assertEquals(listOf<String>(), db.passwords.toList())
    }
  }

  @Test
  fun `DBTLS-16 without the operator url the same start does reach the database`() {
    WrongCertificateDatabase().use { db ->
      assertThrows(RuntimeException::class.java) {
        configManager.sendToSpring(contextWith(), verifyFull(db), listOf(DataConfigAdapter()))
      }

      assertTrue(db.failedHandshakesReach(1), "the control never reached the stand-in")
      assertTrue(db.connections.get() >= 1)
      assertEquals(listOf<String>(), db.passwords.toList())
    }
  }

  @Test
  fun `DBTLS-24 aurora is refused before any connection as well`() {
    WrongCertificateDatabase().use { db ->
      val context = contextWith("spring.flyway.url" to "jdbc:postgresql://${db.address}/anchor")

      val thrown =
        assertThrows(RuntimeException::class.java) {
          configManager.sendToSpring(context, verifyFull(db, "aurora"), listOf(DataConfigAdapter()))
        }

      assertTrue(thrown.cause is InvalidConfigException, "${thrown.cause}")
      Thread.sleep(300)
      assertEquals(0, db.connections.get())
    }
  }
}
