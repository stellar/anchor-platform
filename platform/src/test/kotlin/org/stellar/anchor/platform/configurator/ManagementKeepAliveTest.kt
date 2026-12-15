package org.stellar.anchor.platform.configurator

import io.mockk.unmockkStatic
import java.net.ServerSocket
import java.util.Calendar
import org.apache.coyote.http11.AbstractHttp11Protocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.health.HealthEndpointAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration
import org.springframework.boot.actuate.autoconfigure.web.servlet.ServletManagementContextAutoConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.web.embedded.EmbeddedWebServerFactoryCustomizerAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.web.context.WebServerInitializedEvent
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.context.ApplicationListener
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.PropertiesPropertySource

/**
 * HackerOne #4296477: each server's actuator runs its own Tomcat on the management port. Boot
 * reapplies the parent's Tomcat customizer to it, so every server's requests-per-connection bound
 * holds there too.
 */
class ManagementKeepAliveTest {
  class Server(val section: String, val adapter: () -> SpringConfigAdapter) {
    override fun toString() = section
  }

  companion object {
    @JvmStatic
    fun servers() =
      listOf(
        Server("sep_server") { SepServerConfigAdapter() },
        Server("platform_server") { PlatformServerConfigAdapter() },
        Server("payment_observer") { ObserverConfigAdapter() },
        Server("event_processor") { EventProcessorConfigAdapter() },
      )
  }

  @Configuration(proxyBeanMethods = false)
  @ImportAutoConfiguration(
    ServletWebServerFactoryAutoConfiguration::class,
    EmbeddedWebServerFactoryCustomizerAutoConfiguration::class,
    DispatcherServletAutoConfiguration::class,
    WebMvcAutoConfiguration::class,
    EndpointAutoConfiguration::class,
    WebEndpointAutoConfiguration::class,
    HealthEndpointAutoConfiguration::class,
    ManagementContextAutoConfiguration::class,
    ServletManagementContextAutoConfiguration::class,
  )
  class App

  private fun freePort() = ServerSocket(0).use { it.localPort }

  @ParameterizedTest
  @MethodSource("servers")
  fun `the management port gets the server's requests-per-connection bound`(server: Server) {
    // See SepTomcatFormLimitsTest: another test leaves Calendar mocked, which breaks Tomcat.
    unmockkStatic(Calendar::class)
    val adapter = server.adapter()
    val config =
      ConfigHelper.loadDefaultConfig().apply {
        put("${server.section}.port", freePort().toString(), ConfigMap.ConfigSource.ENV)
        put(
          "${server.section}.management_server_port",
          freePort().toString(),
          ConfigMap.ConfigSource.ENV
        )
        put("${server.section}.max_keep_alive_requests", "7", ConfigMap.ConfigSource.ENV)
      }
    adapter.updateSpringEnv(config)

    val bounds = mutableMapOf<String, Int>()
    val app = SpringApplication(App::class.java)
    app.webApplicationType = WebApplicationType.SERVLET
    app.addInitializers({ ctx ->
      ctx.environment.propertySources.addFirst(PropertiesPropertySource("sep", adapter.props))
    })
    app.addListeners(
      ApplicationListener<WebServerInitializedEvent> { event ->
        val protocol =
          (event.webServer as TomcatWebServer).tomcat.connector.protocolHandler
            as AbstractHttp11Protocol<*>
        bounds[event.applicationContext.serverNamespace ?: "server"] = protocol.maxKeepAliveRequests
      }
    )
    app.run().use { assertEquals(mapOf("server" to 7, "management" to 7), bounds) }
  }
}
