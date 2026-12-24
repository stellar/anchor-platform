package org.stellar.anchor.platform.configurator

import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.sentry.Sentry
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.api.shared.Metadata

class SentryConfigAdapterTest {
  @Test
  fun `test valid config`() {
    val sentryConfigAdapter = spyk(SentryConfigAdapter())
    val config = populateValidConfig()

    every { sentryConfigAdapter.initSentry(any(), any(), any()) } answers {}
    every { sentryConfigAdapter.authToken } returns "authToken"

    sentryConfigAdapter.updateSpringEnv(config)
  }

  @Test
  fun `test missing SENTRY_AUTH_TOKEN`() {
    val sentryConfigAdapter = spyk(SentryConfigAdapter())
    val config = populateValidConfig()
    every { sentryConfigAdapter.authToken } returns ""

    val ex = assertThrows<InvalidConfigException> { sentryConfigAdapter.validate(config) }
    assertEquals("Please set SENTRY_AUTH_TOKEN when [sentry.dsn] is defined.", ex.message)
  }

  @Test
  fun `test missing sentry release is valid`() {
    val sentryConfigAdapter = spyk(SentryConfigAdapter())
    val config = populateValidConfig()
    every { sentryConfigAdapter.authToken } returns "authToken"
    every { config.getString("sentry.release") } returns ""

    assertDoesNotThrow { sentryConfigAdapter.validate(config) }
  }

  @Test
  fun `test missing sentry environment`() {
    val sentryConfigAdapter = spyk(SentryConfigAdapter())
    val config = populateValidConfig()
    every { sentryConfigAdapter.authToken } returns "authToken"
    every { config.getString("sentry.environment") } returns ""

    val ex = assertThrows<InvalidConfigException> { sentryConfigAdapter.validate(config) }
    assertEquals("Please set [sentry.environment] when [sentry.dsn] is defined.", ex.message)
  }

  @Test
  fun `test events carry the platform version when the release is not set`() {
    val release = releaseOfStartupEvent("")

    assertEquals("anchor-platform@${Metadata.getVersion()}", release)
    assertTrue(Regex("anchor-platform@\\d+\\.\\d+\\.\\d+").matches(release), release)
  }

  @Test
  fun `test events carry the configured release when it is set`() {
    assertEquals("release-1.0", releaseOfStartupEvent("release-1.0"))
  }

  /** Starts Sentry against a local server and returns the release of the event it receives. */
  private fun releaseOfStartupEvent(configuredRelease: String): String {
    MockWebServer().use { server ->
      server.start()
      val sentryConfigAdapter = spyk(SentryConfigAdapter())
      val config = populateValidConfig()
      every { sentryConfigAdapter.authToken } returns "authToken"
      every { config.getString("sentry.dsn") } returns "http://key@localhost:${server.port}/1"
      every { config.getString("sentry.release") } returns configuredRelease

      try {
        sentryConfigAdapter.updateSpringEnv(config)
        val request = server.takeRequest(10, TimeUnit.SECONDS)
        assertNotNull(request, "Sentry sent no event")
        val envelope =
          GZIPInputStream(request!!.body.inputStream()).bufferedReader().use { it.readText() }
        // An envelope is one JSON document per line; the event is the one with a message.
        val event =
          envelope
            .lines()
            .filter { it.isNotBlank() }
            .map { JsonParser.parseString(it).asJsonObject }
            .first { it.has("message") }
        return event.get("release").asString
      } finally {
        Sentry.close()
      }
    }
  }

  private fun populateValidConfig(): ConfigMap {
    val config: ConfigMap = mockk()
    every { config.getString("sentry.dsn") } returns
      "https://a697cb---203.ingest.us.sentry.io/4508---896"
    every { config.getString("sentry.environment") } returns "dev"
    every { config.getString("sentry.release") } returns "release-1.0"
    every { config.getBoolean("sentry.debug") } returns true
    return config
  }
}
