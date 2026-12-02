package org.stellar.anchor.platform.configurator

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.stellar.anchor.platform.configurator.ConfigMap.ConfigSource.ENV

class DataConfigAdapterTest {
  private fun configOf(vararg entries: Pair<String, String>) =
    ConfigMap().apply { entries.forEach { (key, value) -> put(key, value, ENV) } }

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
}
