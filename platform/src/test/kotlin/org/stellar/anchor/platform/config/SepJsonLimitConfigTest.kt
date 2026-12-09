package org.stellar.anchor.platform.config

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

class SepJsonLimitConfigTest {
  private fun resource(name: String): String =
    javaClass.classLoader.getResource("config/$name")!!.readText()

  private val defaults: JsonNode =
    ObjectMapper(YAMLFactory()).readTree(resource("anchor-config-default-values.yaml"))

  @Test
  fun `sep_server max_json_nodes defaults to 5000`() {
    assertEquals(5000, defaults["sep_server"]["max_json_nodes"].asInt())
  }

  @Test
  fun `sep_server max_json_depth defaults to 32`() {
    assertEquals(32, defaults["sep_server"]["max_json_depth"].asInt())
  }

  @Test
  fun `the shipped sep_server limits bind into SepServerConfig`() {
    val flat = mutableMapOf<String, Any>()
    defaults["sep_server"].fields().forEach { (name, child) ->
      if (!child.isContainerNode) flat["sep_server.$name"] = child.asText()
    }
    val environment =
      StandardEnvironment().apply {
        propertySources.addFirst(MapPropertySource("shipped-defaults", flat))
      }
    val config = SepServerConfig()
    Binder.get(environment).bind("sep-server", Bindable.ofInstance(config))

    assertEquals(5000, config.maxJsonNodes)
    assertEquals(32, config.maxJsonDepth)
    assertEquals(1048576L, config.maxRequestBodySize)
  }

  @Test
  fun `the schema lists the two SEP JSON limit keys`() {
    val keys = resource("anchor-config-schema-v1.yaml").lines().map { it.trim() }.toSet()
    listOf("sep_server.max_json_depth:", "sep_server.max_json_nodes:").forEach {
      assertTrue(keys.contains(it), "schema is missing $it")
    }
  }
}
