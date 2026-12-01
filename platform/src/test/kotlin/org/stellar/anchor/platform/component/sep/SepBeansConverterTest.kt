package org.stellar.anchor.platform.component.sep

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.lang.reflect.Type
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.gson.GsonAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConverters
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.mock.http.MockHttpInputMessage
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.platform.component.platform.PlatformServerBeans
import org.stellar.anchor.platform.config.SepServerConfig
import org.stellar.anchor.platform.utils.BoundedGsonHttpMessageConverter
import org.stellar.anchor.platform.utils.JsonStructureLimitException
import org.stellar.anchor.util.GsonUtils

class SepBeansConverterTest {
  private val gson: Gson = GsonUtils.getInstance()
  private val beans = SepBeans()

  private fun config(nodes: Int = 5000, depth: Int = 32): SepServerConfig =
    SepServerConfig().apply {
      maxJsonNodes = nodes
      maxJsonDepth = depth
    }

  private fun converter(config: SepServerConfig) =
    beans.sepBoundedGsonHttpMessageConverter(gson, config)

  private val mapType: Type = object : TypeToken<Map<String, Any>>() {}.type

  private fun causeOf(c: GsonHttpMessageConverter, body: String): Throwable {
    val message = MockHttpInputMessage(body.toByteArray())
    message.headers.contentType = MediaType.APPLICATION_JSON
    return assertThrows(HttpMessageNotReadableException::class.java) {
        c.read(mapType, null, message)
      }
      .cause!!
  }

  private fun read(c: GsonHttpMessageConverter, body: String): Any? {
    val message = MockHttpInputMessage(body.toByteArray())
    message.headers.contentType = MediaType.APPLICATION_JSON
    return c.read(mapType, null, message)
  }

  @Test
  fun `the shipped defaults are accepted`() {
    assertInstanceOf(BoundedGsonHttpMessageConverter::class.java, converter(config()))
  }

  @Test
  fun `the smallest valid value of each limit is accepted`() {
    assertInstanceOf(BoundedGsonHttpMessageConverter::class.java, converter(config(nodes = 1)))
    assertInstanceOf(BoundedGsonHttpMessageConverter::class.java, converter(config(depth = 1)))
  }

  @Test
  fun `zero and negative sep_server max_json_nodes fail startup naming the key`() {
    listOf(0, -1).forEach {
      val ex = assertThrows(InvalidConfigException::class.java) { converter(config(nodes = it)) }
      assertTrue(ex.message!!.contains("sep_server.max_json_nodes"), ex.message)
    }
  }

  @Test
  fun `zero and negative sep_server max_json_depth fail startup naming the key`() {
    listOf(0, -1).forEach {
      val ex = assertThrows(InvalidConfigException::class.java) { converter(config(depth = it)) }
      assertTrue(ex.message!!.contains("sep_server.max_json_depth"), ex.message)
    }
  }

  @Test
  fun `the configured limits reach the converter`() {
    // {"a":[1,2]} is 4 values (object, array, 1, 2): exactly 4 reads, 3 is too few
    val list = read(converter(config(nodes = 4)), """{"a":[1,2]}""") as Map<*, *>
    assertEquals(2, (list["a"] as List<*>).size)
    val nodes =
      causeOf(converter(config(nodes = 3)), """{"a":[1,2]}""") as JsonStructureLimitException
    assertEquals(JsonStructureLimitException.NODES, nodes.limitName)
    assertEquals(3, nodes.limit)

    // depth 2 reads {"a":{"b":1}}, depth 1 does not
    val nested = read(converter(config(depth = 2)), """{"a":{"b":1}}""") as Map<*, *>
    assertEquals(setOf("b"), (nested["a"] as Map<*, *>).keys)
    val depth =
      causeOf(converter(config(depth = 1)), """{"a":{"b":1}}""") as JsonStructureLimitException
    assertEquals(JsonStructureLimitException.DEPTH, depth.limitName)
    assertEquals(1, depth.limit)
  }

  @Test
  fun `the converter is registered as a bean method with its own name`() {
    val method =
      SepBeans::class
        .java
        .getMethod(
          "sepBoundedGsonHttpMessageConverter",
          Gson::class.java,
          SepServerConfig::class.java,
        )
    val bean = method.getAnnotation(Bean::class.java)
    assertNotNull(bean)
    // the registered bean name is the method name unless the annotation overrides it
    assertEquals(emptyList<String>(), bean.name.toList(), "@Bean(name) overrides the bean name")
    assertEquals(emptyList<String>(), bean.value.toList(), "@Bean(value) overrides the bean name")
    assertEquals(GsonHttpMessageConverter::class.java, method.returnType)

    val platformMethods = PlatformServerBeans::class.java.methods.map { it.name }
    assertTrue(platformMethods.contains("boundedGsonHttpMessageConverter"))
    assertNotEquals("boundedGsonHttpMessageConverter", method.name)
  }

  @Test
  fun `spring boot uses the bounded converter instead of its default gson converter`() {
    ApplicationContextRunner()
      .withConfiguration(
        AutoConfigurations.of(
          GsonAutoConfiguration::class.java,
          HttpMessageConvertersAutoConfiguration::class.java,
        )
      )
      .withPropertyValues("spring.mvc.converters.preferred-json-mapper=gson")
      .withBean(Gson::class.java, { gson })
      .withBean(GsonHttpMessageConverter::class.java, { converter(config()) })
      .run { context ->
        val converters = context.getBean(HttpMessageConverters::class.java).converters
        val gsonConverters = converters.filterIsInstance<GsonHttpMessageConverter>()
        assertTrue(gsonConverters.isNotEmpty())
        assertTrue(
          gsonConverters.all { it is BoundedGsonHttpMessageConverter },
          "a plain GsonHttpMessageConverter is still registered: $gsonConverters",
        )
        val firstJson = converters.first { it.canRead(Map::class.java, MediaType.APPLICATION_JSON) }
        assertInstanceOf(BoundedGsonHttpMessageConverter::class.java, firstJson)
      }
  }
}
