package org.stellar.anchor.platform.configurator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** HackerOne #4269400: the shipped connection limit and its schema entry, per server. */
class ConnectionLimitConfigTest {
  private fun resource(name: String): String =
    javaClass.classLoader.getResource("config/$name")!!.readText()

  private val defaults: JsonNode =
    ObjectMapper(YAMLFactory()).readTree(resource("anchor-config-default-values.yaml"))

  @ParameterizedTest
  @ValueSource(strings = ["sep_server", "platform_server", "payment_observer", "event_processor"])
  fun `max_connections defaults to 1000`(section: String) {
    val node = defaults[section]["max_connections"]
    assertTrue(node != null && node.isInt, "$section.max_connections is not an integer: $node")
    assertEquals(1000, node.asInt())
  }

  @ParameterizedTest
  @ValueSource(strings = ["sep_server", "platform_server", "payment_observer", "event_processor"])
  fun `the schema lists max_connections`(section: String) {
    val keys = resource("anchor-config-schema-v1.yaml").lines().map { it.trim() }.toSet()
    assertTrue(keys.contains("$section.max_connections:"), "schema is missing $section")
  }
}
