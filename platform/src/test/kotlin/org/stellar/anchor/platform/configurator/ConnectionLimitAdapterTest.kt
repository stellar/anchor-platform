package org.stellar.anchor.platform.configurator

import java.util.Properties
import org.apache.catalina.connector.Connector
import org.apache.coyote.AbstractProtocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.autoconfigure.web.ServerProperties
import org.springframework.boot.autoconfigure.web.embedded.TomcatWebServerFactoryCustomizer
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.core.env.PropertiesPropertySource
import org.springframework.core.env.StandardEnvironment
import org.stellar.anchor.api.exception.InvalidConfigException
import org.stellar.anchor.platform.configurator.ConfigMap.ConfigSource.ENV

/** HackerOne #4269400: every server bounds the connections its Tomcat connector keeps open. */
class ConnectionLimitAdapterTest {
  class Server(val key: String, val adapter: () -> SpringConfigAdapter) {
    override fun toString() = key
  }

  companion object {
    @JvmStatic
    fun servers() =
      listOf(
        Server("sep_server.max_connections") { SepServerConfigAdapter() },
        Server("platform_server.max_connections") { PlatformServerConfigAdapter() },
        Server("payment_observer.max_connections") { ObserverConfigAdapter() },
        Server("event_processor.max_connections") { EventProcessorConfigAdapter() },
      )

    /** The connector's maxConnections after Boot's own Tomcat customizer has read [props]. */
    fun maxConnectionsOf(props: Properties): Int {
      val env = StandardEnvironment()
      env.propertySources.addFirst(PropertiesPropertySource("adapter", props))
      val serverProperties =
        Binder.get(env).bind("server", ServerProperties::class.java).orElse(ServerProperties())
      val factory = TomcatServletWebServerFactory()
      TomcatWebServerFactoryCustomizer(env, serverProperties).customize(factory)
      val connector = Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL)
      factory.tomcatConnectorCustomizers.forEach { it.customize(connector) }
      return (connector.protocolHandler as AbstractProtocol<*>).maxConnections
    }
  }

  private fun defaultsWith(key: String, value: String): ConfigMap =
    ConfigHelper.loadDefaultConfig().apply { put(key, value, ENV) }

  @ParameterizedTest
  @MethodSource("servers")
  fun `the shipped default of 1000 reaches the connector`(server: Server) {
    val adapter = server.adapter()
    val defaults = ConfigHelper.loadDefaultConfig()

    adapter.validate(defaults)
    adapter.updateSpringEnv(defaults)

    assertEquals("1000", adapter.props.getProperty("server.tomcat.max-connections"))
    assertEquals(1000, maxConnectionsOf(adapter.props))
  }

  @ParameterizedTest
  @MethodSource("servers")
  fun `without the property the connector keeps Tomcat's 8192`(server: Server) {
    assertEquals(8192, maxConnectionsOf(Properties()))
  }

  @ParameterizedTest
  @MethodSource("servers")
  fun `zero, negative and non-integer values are refused naming the key`(server: Server) {
    listOf("0", "-1", "abc", "").forEach { value ->
      val e =
        assertThrows<InvalidConfigException>("value [$value]") {
          server.adapter().validate(defaultsWith(server.key, value))
        }
      assertEquals("${server.key} must be a positive number", e.message)
    }
  }

  @ParameterizedTest
  @MethodSource("servers")
  fun `one is accepted and written unchanged`(server: Server) {
    val adapter = server.adapter()
    val config = defaultsWith(server.key, "1")

    adapter.validate(config)
    adapter.updateSpringEnv(config)

    assertEquals("1", adapter.props.getProperty("server.tomcat.max-connections"))
    assertEquals(1, maxConnectionsOf(adapter.props))
  }

  @ParameterizedTest
  @MethodSource("servers")
  fun `a value above Tomcat's default is written unchanged`(server: Server) {
    val adapter = server.adapter()
    val config = defaultsWith(server.key, "9000")

    adapter.validate(config)
    adapter.updateSpringEnv(config)

    assertEquals("9000", adapter.props.getProperty("server.tomcat.max-connections"))
    assertEquals(9000, maxConnectionsOf(adapter.props))
  }

  @ParameterizedTest
  @MethodSource("servers")
  fun `a missing key is refused naming the key`(server: Server) {
    val withoutKey = ConfigHelper.loadDefaultConfig().apply { remove(server.key) }

    val e = assertThrows<InvalidConfigException> { server.adapter().updateSpringEnv(withoutKey) }
    assertTrue(e.message!!.contains(server.key), e.message)
  }
}
