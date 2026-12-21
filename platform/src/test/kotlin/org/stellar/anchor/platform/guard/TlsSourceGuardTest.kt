package org.stellar.anchor.platform.guard

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The security scan flagged trust-all TLS setups (insecure-trust-manager, bypass-tls-verification,
 * weak-ssl-context). None may come back into the platform's production sources.
 */
class TlsSourceGuardTest {
  private val forbidden =
    listOf(
      "SSLContext.getInstance(\"SSL\")" to
        Regex("""SSLContext\s*\.\s*getInstance\s*\(\s*"SSL"\s*\)"""),
      "TrustAllSslEngineFactory" to Regex("""TrustAllSslEngineFactory"""),
      "a hostname verifier that always returns true" to
        Regex("""hostnameVerifier\s*\(\s*\(?[^)]*\)?\s*->\s*true\s*\)"""),
      "an empty checkServerTrusted" to
        Regex(
          """void\s+checkServerTrusted\s*\([^)]*\)\s*(throws\s+[\w.,\s]+)?\{\s*(//[^\n]*\s*)*}"""
        ),
    )

  private fun mainSources(): List<File> {
    val root =
      listOf(File("src/main/java"), File("platform/src/main/java")).first { it.isDirectory }
    return root.walkTopDown().filter { it.isFile && it.extension == "java" }.toList()
  }

  @Test
  fun `production sources hold no trust-all TLS setup`() {
    val sources = mainSources()
    assertTrue(sources.size > 100, "found only ${sources.size} sources")

    val hits =
      sources.flatMap { file ->
        val text = file.readText()
        forbidden
          .filter { (_, pattern) -> pattern.containsMatchIn(text) }
          .map { (name, _) -> "${file.path}: $name" }
      }

    assertEquals(emptyList<String>(), hits)
  }

  @Test
  fun `the guard patterns catch the removed code`() {
    val removed =
      """
      SSLContext sslContext = SSLContext.getInstance("SSL");
      builder.hostnameVerifier((hostname, session) -> true);
      public void checkServerTrusted(X509Certificate[] certs, String authType) {
        // empty
      }
      props.put(SSL_ENGINE_FACTORY_CLASS_CONFIG, TrustAllSslEngineFactory.class);
      """

    forbidden.forEach { (name, pattern) -> assertTrue(pattern.containsMatchIn(removed), name) }
  }
}
