package org.stellar.anchor.platform.configurator

import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Test
import org.stellar.anchor.platform.configurator.ConfigMap.ConfigSource.ENV

class DataConfigAdapterTest {
  private fun configOf(vararg entries: Pair<String, String>) =
    ConfigMap().apply { entries.forEach { (key, value) -> put(key, value, ENV) } }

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
