package org.stellar.anchor.platform.configurator

import java.util.Properties
import org.apache.catalina.connector.Connector
import org.apache.coyote.AbstractProtocol
import org.apache.tomcat.util.net.AbstractEndpoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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

/**
 * HackerOne #4296477: every server answers a bounded number of requests per connection, so a client
 * that pipelines requests and reads no answer cannot hold the workers.
 */
class KeepAliveRequestsAdapterTest {
  class Server(val key: String, val adapter: () -> SpringConfigAdapter) {
    override fun toString() = key
  }

  companion object {
    @JvmStatic
    fun servers() =
      listOf(
        Server("sep_server.max_keep_alive_requests") { SepServerConfigAdapter() },
        Server("platform_server.max_keep_alive_requests") { PlatformServerConfigAdapter() },
        Server("payment_observer.max_keep_alive_requests") { ObserverConfigAdapter() },
        Server("event_processor.max_keep_alive_requests") { EventProcessorConfigAdapter() },
      )

    /**
     * The connector's configured maxKeepAliveRequests after Boot's own Tomcat customizer has read
     * [props]. Tomcat's getter answers 1 while the socket is not bound, so the endpoint's field is
     * read instead.
     */
    fun maxKeepAliveRequestsOf(props: Properties): Int {
      val env = StandardEnvironment()
      env.propertySources.addFirst(PropertiesPropertySource("adapter", props))
      val serverProperties =
        Binder.get(env).bind("server", ServerProperties::class.java).orElse(ServerProperties())
      val factory = TomcatServletWebServerFactory()
      TomcatWebServerFactoryCustomizer(env, serverProperties).customize(factory)
      val connector = Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL)
      factory.tomcatConnectorCustomizers.forEach { it.customize(connector) }
      val protocol = connector.protocolHandler as AbstractProtocol<*>
      val endpoint =
        AbstractProtocol::class.java.getDeclaredMethod("getEndpoint").let {
          it.isAccessible = true
          it.invoke(protocol) as AbstractEndpoint<*, *>
        }
      return AbstractEndpoint::class.java.getDeclaredField("maxKeepAliveRequests").let {
        it.isAccessible = true
        it.getInt(endpoint)
      }
    }
  }

  private fun defaultsWith(key: String, value: String): ConfigMap =
    ConfigHelper.loadDefaultConfig().apply { put(key, value, ENV) }

  @ParameterizedTest
  @MethodSource("servers")
  fun `the shipped default of 1 reaches the connector`(server: Server) {
    val adapter = server.adapter()
    val defaults = ConfigHelper.loadDefaultConfig()

    adapter.validate(defaults)
    adapter.updateSpringEnv(defaults)

    assertEquals("1", adapter.props.getProperty("server.tomcat.max-keep-alive-requests"))
    assertEquals(1, maxKeepAliveRequestsOf(adapter.props))
  }

  @Test
  fun `without the property the connector keeps Tomcat's 100`() {
    assertEquals(100, maxKeepAliveRequestsOf(Properties()))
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

    assertEquals("1", adapter.props.getProperty("server.tomcat.max-keep-alive-requests"))
    assertEquals(1, maxKeepAliveRequestsOf(adapter.props))
  }

  @ParameterizedTest
  @MethodSource("servers")
  fun `Tomcat's own 100 is accepted and written unchanged`(server: Server) {
    val adapter = server.adapter()
    val config = defaultsWith(server.key, "100")

    adapter.validate(config)
    adapter.updateSpringEnv(config)

    assertEquals("100", adapter.props.getProperty("server.tomcat.max-keep-alive-requests"))
    assertEquals(100, maxKeepAliveRequestsOf(adapter.props))
  }

  @ParameterizedTest
  @MethodSource("servers")
  fun `a missing key is refused naming the key`(server: Server) {
    val withoutKey = ConfigHelper.loadDefaultConfig().apply { remove(server.key) }

    val e = assertThrows<InvalidConfigException> { server.adapter().updateSpringEnv(withoutKey) }
    assertTrue(e.message!!.contains(server.key), e.message)
  }
}
