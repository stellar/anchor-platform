package org.stellar.anchor.platform.controller.sep

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.gson.GsonAutoConfiguration
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.http.MediaType
import org.springframework.http.converter.GenericHttpMessageConverter
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.GsonHttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter
import org.stellar.anchor.api.sep.sep24.InteractiveTransactionResponse
import org.stellar.anchor.auth.WebAuthJwt
import org.stellar.anchor.filter.AbstractJwtFilter.JWT_TOKEN
import org.stellar.anchor.platform.component.sep.SepBeans
import org.stellar.anchor.platform.config.SepServerConfig
import org.stellar.anchor.platform.utils.BoundedGsonHttpMessageConverter
import org.stellar.anchor.platform.utils.TransactionCreationRateLimiter
import org.stellar.anchor.sep24.Sep24Service
import org.stellar.anchor.util.GsonUtils

/**
 * The SEP server runs with kotlinx-serialization on its classpath (the service runner ships it), so
 * Spring puts its Kotlin converters ahead of Gson. These tests build the converter list the way
 * Spring Boot does, with that library present, which a test of the bounded converter alone does
 * not.
 */
class SepMvcConverterOrderTest {
  private val gson: Gson = GsonUtils.getInstance()
  private val mapType = object : TypeToken<HashMap<String, String>>() {}.type

  private fun runner(withRemover: Boolean): WebApplicationContextRunner {
    val runner =
      WebApplicationContextRunner()
        .withConfiguration(
          AutoConfigurations.of(
            GsonAutoConfiguration::class.java,
            JacksonAutoConfiguration::class.java,
            HttpMessageConvertersAutoConfiguration::class.java,
            DispatcherServletAutoConfiguration::class.java,
            WebMvcAutoConfiguration::class.java,
          )
        )
        .withPropertyValues("spring.mvc.converters.preferred-json-mapper=gson")
        .withBean(Gson::class.java, { gson })
        .withBean(
          GsonHttpMessageConverter::class.java,
          {
            SepBeans()
              .sepBoundedGsonHttpMessageConverter(
                gson,
                SepServerConfig().apply {
                  maxJsonNodes = 5000
                  maxJsonDepth = 32
                },
              )
          },
        )
    return if (withRemover)
      runner.withBean(
        WebMvcConfigurer::class.java,
        { SepBeans().sepKotlinSerializationConverterRemover() }
      )
    else runner
  }

  private fun mvcConverters(
    context: AssertableWebApplicationContext
  ): List<HttpMessageConverter<*>> =
    context.getBean(RequestMappingHandlerAdapter::class.java).messageConverters

  // The first converter Spring would try for a `HashMap<String, String>` request body.
  private fun firstReaderOfMap(converters: List<HttpMessageConverter<*>>) =
    converters.first {
      it is GenericHttpMessageConverter<*> && it.canRead(mapType, null, MediaType.APPLICATION_JSON)
    }

  private fun isKotlin(c: HttpMessageConverter<*>) =
    c.javaClass.simpleName.startsWith("KotlinSerialization")

  private fun sep24Mvc(converters: List<HttpMessageConverter<*>>): MockMvc {
    val sep24 = mockk<Sep24Service>()
    every { sep24.deposit(any(), any()) } returns
      InteractiveTransactionResponse("interactive_customer_info_needed", "https://x", "id")
    return MockMvcBuilders.standaloneSetup(
        Sep24Controller(sep24, mockk<TransactionCreationRateLimiter>(relaxed = true))
      )
      .setControllerAdvice(SepControllerExceptionHandler())
      .setMessageConverters(*converters.toTypedArray())
      .build()
  }

  private fun body(entries: Int) =
    (0 until entries).joinToString(",", "{", "}") { "\"k$it\":\"v\"" }

  private fun post(mvc: MockMvc, path: String, entries: Int) =
    mvc.perform(
      post(path)
        .requestAttr(JWT_TOKEN, mockk<WebAuthJwt>(relaxed = true))
        .contentType(MediaType.APPLICATION_JSON)
        .content(body(entries))
    )

  @Test
  fun `without the remover a kotlin converter reads a map body ahead of the bounded one`() {
    // Guards the premise: if kotlinx-serialization leaves the classpath this test fails loudly
    // instead of the tests below passing for the wrong reason.
    runner(withRemover = false).run { context ->
      val converters = mvcConverters(context)
      val first = firstReaderOfMap(converters)
      assertTrue(isKotlin(first), "expected a Kotlin serialization converter first, got $first")
      post(sep24Mvc(converters), "/sep24/transactions/deposit/interactive", 6000)
        .andExpect(status().isOk)
    }
  }

  @Test
  fun `the remover leaves no kotlin converter and the bounded converter reads a map body`() {
    runner(withRemover = true).run { context ->
      val converters = mvcConverters(context)
      assertTrue(converters.none { isKotlin(it) }, "kotlin converters remain: $converters")
      val first = firstReaderOfMap(converters)
      assertInstanceOf(BoundedGsonHttpMessageConverter::class.java, first)
    }
  }

  @Test
  fun `sep24 deposit and withdraw refuse a map body over the node limit`() {
    runner(withRemover = true).run { context ->
      val mvc = sep24Mvc(mvcConverters(context))
      listOf("deposit", "withdraw").forEach {
        post(mvc, "/sep24/transactions/$it/interactive", 6000)
          .andExpect(status().isBadRequest)
          .andExpect(content().json(TOO_COMPLEX_BODY, true))
      }
    }
  }

  @Test
  fun `sep24 deposit still accepts a map body within the limit`() {
    runner(withRemover = true).run { context ->
      val mvc = sep24Mvc(mvcConverters(context))
      val result = post(mvc, "/sep24/transactions/deposit/interactive", 4000).andReturn()
      assertEquals(200, result.response.status)
    }
  }

  @Test
  fun `the remover keeps every other converter`() {
    var without = emptyList<Class<*>>()
    runner(withRemover = false).run { context ->
      without = mvcConverters(context).filterNot { isKotlin(it) }.map { it.javaClass }
    }
    runner(withRemover = true).run { context ->
      assertEquals(without, mvcConverters(context).map { it.javaClass })
    }
  }
}
