package org.stellar.anchor.platform.config

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

class SepFormLimitConfigTest {
  private fun resource(name: String): String =
    javaClass.classLoader.getResource("config/$name")!!.readText()

  private val defaults: JsonNode =
    ObjectMapper(YAMLFactory()).readTree(resource("anchor-config-default-values.yaml"))

  @Test
  fun `sep_server max_form_body_size defaults to 16384`() {
    assertEquals(16384, defaults["sep_server"]["max_form_body_size"].asInt())
  }

  @Test
  fun `sep_server max_parameter_count defaults to 100`() {
    assertEquals(100, defaults["sep_server"]["max_parameter_count"].asInt())
  }

  // MPCFG-01
  @Test
  fun `sep_server max_part_header_lines defaults to 8`() {
    assertEquals(8, defaults["sep_server"]["max_part_header_lines"].asInt())
  }

  @Test
  fun `the shipped sep_server form limits bind into SepServerConfig`() {
    val flat = mutableMapOf<String, Any>()
    defaults["sep_server"].fields().forEach { (name, node) ->
      if (!node.isContainerNode && !node.isNull) flat["sep-server.$name"] = node.asText()
    }
    val env =
      StandardEnvironment().apply {
        propertySources.addFirst(MapPropertySource("shipped-defaults", flat))
      }

    val config =
      Binder.get(env).bind("sep-server", SepServerConfig::class.java).orElse(SepServerConfig())

    assertEquals(16384L, config.maxFormBodySize)
    assertEquals(100, config.maxParameterCount)
    assertEquals(1048576L, config.maxRequestBodySize)
    assertEquals(8, config.maxPartHeaderLines)
  }

  @Test
  fun `the schema lists both form limit keys`() {
    val keys = resource("anchor-config-schema-v1.yaml").lines().map { it.trim() }.toSet()
    listOf("sep_server.max_form_body_size:", "sep_server.max_parameter_count:").forEach {
      assertTrue(keys.contains(it), "schema is missing $it")
    }
  }

  // MPCFG-04
  @Test
  fun `the schema lists max_part_header_lines between max_parameter_count and max_request_body_size`() {
    val lines = resource("anchor-config-schema-v1.yaml").lines().map { it.trim() }
    val at = lines.indexOf("sep_server.max_part_header_lines:")
    assertTrue(at > 0, "schema is missing sep_server.max_part_header_lines:")
    assertEquals("sep_server.max_parameter_count:", lines[at - 1])
    assertEquals("sep_server.max_request_body_size:", lines[at + 1])
  }
}
