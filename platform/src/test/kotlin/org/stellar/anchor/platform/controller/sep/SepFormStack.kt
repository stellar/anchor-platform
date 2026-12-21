package org.stellar.anchor.platform.controller.sep

import io.mockk.every
import io.mockk.mockk
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletRequest
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Supplier
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.web.embedded.EmbeddedWebServerFactoryCustomizerAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.MultipartAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.test.util.TestPropertyValues
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext
import org.springframework.core.Ordered
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.stellar.anchor.api.sep.sep10.ValidationResponse
import org.stellar.anchor.api.sep.sep12.Sep12PutCustomerResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.component.sep.SepBeans
import org.stellar.anchor.platform.component.share.RequestLoggerBeans
import org.stellar.anchor.platform.config.AppLoggingConfig
import org.stellar.anchor.platform.config.SepServerConfig
import org.stellar.anchor.platform.utils.ClientIpResolver
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.platform.utils.TrustedProxies
import org.stellar.anchor.sep10.Sep10Service
import org.stellar.anchor.sep12.Sep12Service
import org.stellar.anchor.sep24.Sep24Service
import org.stellar.anchor.sep45.Sep45Service
import org.stellar.anchor.sep6.Sep6Service
import org.stellar.anchor.util.GsonUtils

/** A route that reports how many parameters Tomcat built for a request. */
@RestController
class ParameterProbeController {
  val seen = CopyOnWriteArrayList<Int>()

  @PostMapping("/probe/params")
  fun probe(request: HttpServletRequest): String {
    seen.add(request.parameterMap.size)
    return request.parameterMap.size.toString()
  }
}

/**
 * The SEP server's request stack on a real Tomcat (random port): the real SEP-10, SEP-45, SEP-12,
 * SEP-6 and SEP-24 controllers over the given services, the shared exception handler, and the
 * filter, the multipart config, the multipart resolver, the part header limit valve and the
 * connector customizer that [SepBeans] builds from [config]. MockMvc skips the connector, which is
 * where the form limits live, so these tests start the server.
 *
 * Also runnable as `main` in a forked JVM (`-Xmx256m`) for the flood test.
 */
class SepFormStack(
  sep10Service: Sep10Service,
  sep45Service: Sep45Service,
  sep12Service: Sep12Service,
  sep6Service: Sep6Service,
  config: SepServerConfig,
  port: Int = 0,
  sep24Service: Sep24Service = mockk(relaxed = true),
  requestLogger: Boolean = false,
) : AutoCloseable {
  val probe = ParameterProbeController()
  private val ctx = AnnotationConfigServletWebServerApplicationContext()
  val port: Int

  private inline fun <reified T : Any> bean(name: String, crossinline make: () -> T) {
    ctx.registerBean(name, T::class.java, Supplier { make() })
  }

  init {
    val beans = SepBeans()
    TestPropertyValues.of("server.port=$port", "spring.mvc.converters.preferred-json-mapper=gson")
      .applyTo(ctx)
    ctx.register(
      ServletWebServerFactoryAutoConfiguration::class.java,
      EmbeddedWebServerFactoryCustomizerAutoConfiguration::class.java,
      DispatcherServletAutoConfiguration::class.java,
      WebMvcAutoConfiguration::class.java,
      HttpMessageConvertersAutoConfiguration::class.java,
      MultipartAutoConfiguration::class.java,
    )
    bean("sep10Controller") { Sep10Controller(sep10Service) }
    bean("sep45Controller") { Sep45Controller(sep45Service) }
    bean("sep12Controller") { Sep12Controller(sep12Service) }
    bean("sep6Controller") {
      Sep6Controller(sep6Service, mockk<TransactionCreationRateLimiter>(relaxed = true))
    }
    bean("sep24Controller") {
      Sep24Controller(sep24Service, mockk<TransactionCreationRateLimiter>(relaxed = true))
    }
    bean("sepControllerExceptionHandler") { SepControllerExceptionHandler() }
    bean("parameterProbeController") { probe }
    bean("gsonConverter") { GsonHttpMessageConverter(GsonUtils.getInstance()) }
    bean("sepRequestBodySizeLimitFilter") { beans.sepRequestBodySizeLimitFilter(config) }
    bean("sepMultipartConfigElement") { beans.sepMultipartConfigElement(config) }
    bean("sepTomcatFormLimitsCustomizer") { beans.sepTomcatFormLimitsCustomizer(config) }
    bean("multipartPartHeaderLimitValveCustomizer") {
      beans.multipartPartHeaderLimitValveCustomizer(config)
    }
    bean("multipartResolver") { beans.multipartResolver() }
    if (requestLogger) {
      // The shared request logger, enabled, as the Helm chart sets it.
      bean("requestLoggerFilter") {
        RequestLoggerBeans()
          .requestLoggerFilter(
            AppLoggingConfig().apply { isRequestLoggerEnabled = true },
            ClientIpResolver(TrustedProxies.parse(listOf())),
          )
      }
    }
    bean("tokenFilter") {
      val token = mockk<WebAuthJwt>(relaxed = true)
      FilterRegistrationBean<Filter>(
          Filter { request, response, chain ->
            request.setAttribute(JWT_TOKEN, token)
            chain.doFilter(request, response)
          }
        )
        .apply { order = Ordered.LOWEST_PRECEDENCE }
    }
    ctx.refresh()
    this.port = (ctx.webServer as TomcatWebServer).port
  }

  override fun close() = ctx.close()

  companion object {
    @JvmStatic
    fun main(args: Array<String>) {
      val sep10 = mockk<Sep10Service>()
      every { sep10.validateChallenge(any()) } returns ValidationResponse.of("jwt")
      val config =
        SepServerConfig().apply {
          maxRequestBodySize = 1048576
          maxFormBodySize = 16384
          maxParameterCount = 100
          maxPartHeaderLines = 8
        }
      // Answers the valid multipart PUT sent after a flood; the refused ones never reach it.
      val sep12 = mockk<Sep12Service>()
      every { sep12.putCustomer(any(), any()) } returns
        Sep12PutCustomerResponse.builder().id("c1").build()
      val stack =
        SepFormStack(
          sep10,
          mockk(),
          sep12,
          mockk(),
          config,
          args.firstOrNull()?.toInt() ?: 0,
          requestLogger = System.getProperty("sepStack.requestLogger").toBoolean(),
        )
      println("READY ${stack.port}")
      Thread.currentThread().join()
    }
  }
}

data class RawResponse(val status: Int, val body: String)

/** A bare HTTP/1.1 client: the body goes out chunked or with a Content-Length, as written. */
object RawHttp {
  fun post(
    port: Int,
    path: String,
    body: ByteArray,
    chunked: Boolean,
    contentType: String = "application/x-www-form-urlencoded",
    timeoutMillis: Int = 30_000,
    method: String = "POST",
  ): RawResponse {
    Socket("127.0.0.1", port).use { socket ->
      socket.soTimeout = timeoutMillis
      val out = socket.getOutputStream()
      val head = StringBuilder("$method $path HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n")
      head.append("Content-Type: $contentType\r\n")
      head.append(
        if (chunked) "Transfer-Encoding: chunked\r\n" else "Content-Length: ${body.size}\r\n"
      )
      head.append("\r\n")
      try {
        out.write(head.toString().toByteArray())
        if (chunked) {
          var offset = 0
          while (offset < body.size) {
            val size = minOf(8192, body.size - offset)
            out.write("${Integer.toHexString(size)}\r\n".toByteArray())
            out.write(body, offset, size)
            out.write("\r\n".toByteArray())
            offset += size
          }
          out.write("0\r\n\r\n".toByteArray())
        } else {
          out.write(body)
        }
        out.flush()
      } catch (e: java.io.IOException) {
        // The server may answer and close before the whole body is written: read the answer anyway.
      }
      return readResponse(socket)
    }
  }

  fun get(port: Int, path: String, timeoutMillis: Int = 30_000): RawResponse {
    Socket("127.0.0.1", port).use { socket ->
      socket.soTimeout = timeoutMillis
      socket
        .getOutputStream()
        .write("GET $path HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".toByteArray())
      socket.getOutputStream().flush()
      return readResponse(socket)
    }
  }

  private fun readResponse(socket: Socket): RawResponse {
    val raw = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    try {
      while (true) {
        val n = socket.getInputStream().read(buffer)
        if (n < 0) break
        raw.write(buffer, 0, n)
      }
    } catch (e: java.io.IOException) {
      if (raw.size() == 0) throw e
    }
    val text = raw.toString(Charsets.ISO_8859_1)
    val status = text.substringBefore("\r\n").split(" ")[1].toInt()
    val headers = text.substringBefore("\r\n\r\n")
    var body = text.substringAfter("\r\n\r\n", "")
    if (headers.contains("Transfer-Encoding: chunked", ignoreCase = true)) body = dechunk(body)
    return RawResponse(status, body)
  }

  private fun dechunk(body: String): String {
    val out = StringBuilder()
    var rest = body
    while (rest.isNotEmpty()) {
      val sizeLine = rest.substringBefore("\r\n")
      val size = Integer.parseInt(sizeLine.trim(), 16)
      if (size == 0) break
      val start = sizeLine.length + 2
      out.append(rest.substring(start, start + size))
      rest = rest.substring(start + size + 2)
    }
    return out.toString()
  }
}
