package org.stellar.anchor.platform.component.sep

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.bind.annotation.RequestMapping
import org.stellar.anchor.platform.controller.sep.Sep10Controller
import org.stellar.anchor.platform.controller.sep.Sep12Controller
import org.stellar.anchor.platform.controller.sep.Sep1Controller
import org.stellar.anchor.platform.controller.sep.Sep24Controller
import org.stellar.anchor.platform.controller.sep.Sep31Controller
import org.stellar.anchor.platform.controller.sep.Sep38Controller
import org.stellar.anchor.platform.controller.sep.Sep45Controller
import org.stellar.anchor.platform.controller.sep.Sep6Controller

class SepRouteMultipartResolverTest {
  private val resolver = SepRouteMultipartResolver()

  private fun request(
    method: String,
    path: String,
    type: String = "multipart/form-data; boundary=B",
    contextPath: String = "",
  ) =
    MockHttpServletRequest(method, contextPath + path).apply {
      this.contextPath = contextPath
      contentType = type
    }

  // MPROUTE-03 (resolver)
  @ParameterizedTest
  @CsvSource(
    "PUT, /sep12/customer",
    "DELETE, /sep12/customer/GABCD",
    "POST, /sep24/transactions/deposit/interactive",
    "POST, /sep24/transactions/withdraw/interactive",
  )
  fun `the four multipart routes are resolved as multipart`(method: String, path: String) {
    assertTrue(resolver.isMultipart(request(method, path)))
    assertTrue(resolver.isMultipart(request(method, path, contextPath = "/anchor")))
  }

  // MPROUTE-01, MPROUTE-02 (resolver)
  @ParameterizedTest
  @CsvSource(
    "POST, /auth",
    "GET, /auth",
    "POST, /sep45/auth",
    "GET, /sep12/customer",
    "PUT, /sep12/customer/x",
    "POST, /sep12/customer",
    "DELETE, /sep12/customer",
    "DELETE, /sep12/customer/",
    "DELETE, /sep12/customer/a/b",
    "POST, /sep24/transactions/deposit/interactive/",
    "PUT, /sep24/transactions/deposit/interactive",
    "POST, /sep31/transactions",
    "POST, /sep38/quote",
    "GET, /sep6/deposit",
  )
  fun `other routes are not resolved as multipart`(method: String, path: String) {
    assertEquals(false, resolver.isMultipart(request(method, path)))
  }

  @Test
  fun `a multipart route with a non-multipart body is not resolved as multipart`() {
    assertEquals(false, resolver.isMultipart(request("PUT", "/sep12/customer", "application/json")))
    assertEquals(
      false,
      resolver.isMultipart(request("PUT", "/sep12/customer", "application/x-www-form-urlencoded"))
    )
  }

  // MPROUTE-04
  @Test
  fun `the routes are exactly the SEP mappings that consume multipart`() {
    val controllers =
      listOf(
        Sep1Controller::class.java,
        Sep6Controller::class.java,
        Sep10Controller::class.java,
        Sep12Controller::class.java,
        Sep24Controller::class.java,
        Sep31Controller::class.java,
        Sep38Controller::class.java,
        Sep45Controller::class.java,
      )
    val found = mutableSetOf<String>()
    for (controller in controllers) {
      val prefixes =
        AnnotatedElementUtils.findMergedAnnotation(controller, RequestMapping::class.java)
          ?.path
          ?.toList()
          ?.ifEmpty { null }
          ?: listOf("")
      for (method in controller.declaredMethods) {
        val mapping =
          AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping::class.java) ?: continue
        if (mapping.consumes.none { it == MediaType.MULTIPART_FORM_DATA_VALUE }) continue
        for (prefix in prefixes) for (path in mapping.path.ifEmpty { arrayOf("") }) for (verb in
          mapping.method) {
          val full = ("/" + prefix.trim('/') + "/" + path.trim('/')).replace(Regex("/+"), "/")
          found.add("${verb.name} ${full.trimEnd('/')}")
        }
      }
    }
    assertEquals(SepRouteMultipartResolver.ROUTES.toSet(), found)
  }
}
