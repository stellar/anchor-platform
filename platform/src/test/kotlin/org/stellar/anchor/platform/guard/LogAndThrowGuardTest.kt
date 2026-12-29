package org.stellar.anchor.platform.guard

import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LogAndThrowGuardTest {
  @TempDir lateinit var tmp: Path

  private fun write(relativePath: String, content: String) =
    File(tmp.toFile(), relativePath).let {
      it.parentFile.mkdirs()
      it.writeText(content)
    }

  private fun scan() = LogAndThrowScanner.scan(tmp.toFile())

  @Test
  fun `test a warn or error line before a throw fails naming file and line`() {
    write("a/src/main/java/A.java", "\nLog.errorF(\n  \"bad (\\\" {}\", id());\nthrow e;\n")

    val error =
      assertFailsWith<AssertionError> { LogAndThrowScanner.assertNoLogAndThrow(tmp.toFile()) }

    assertTrue(error.message!!.contains("a/src/main/java/A.java:2"), error.message)
  }

  @Test
  fun `test every warn and error form is found`() {
    val calls =
      listOf(
        "error(m)",
        "Log.error(m)",
        "errorEx(m, e)",
        "warnF(m)",
        "Log.warnEx(e)",
        "org.stellar.anchor.util.Log.error(m)",
      )
    calls.forEachIndexed { i, call -> write("a/src/main/java/A$i.java", "$call;\nthrow e;\n") }
    write("b/src/main/kotlin/B.kt", "logger.error(t) { \"stopped\" }\nthrow t\n")
    write("b/src/main/kotlin/C.kt", "log.warn { \"stopped\" }\n// why\nthrow t\n")

    assertEquals(
      calls.indices.map { "a/src/main/java/A$it.java:1" } +
        listOf("b/src/main/kotlin/B.kt:1", "b/src/main/kotlin/C.kt:1"),
      scan(),
    )
  }

  @Test
  fun `test a line with the comment above it is accepted`() {
    write(
      "a/src/main/java/A.java",
      "// log-and-throw: the reason,\n// more.\nerror(m);\nthrow e;\n"
    )
    write("a/src/main/java/B.java", "// another comment\nerror(m);\nthrow e;\n")
    write("a/src/main/java/C.java", "// log-and-throw: far away\nint i;\nerror(m);\nthrow e;\n")

    assertEquals(listOf("a/src/main/java/B.java:2", "a/src/main/java/C.java:3"), scan())
  }

  @Test
  fun `test lower levels, lines without a throw and test code are ignored`() {
    write(
      "a/src/main/java/A.java",
      "infoF(m);\nthrow e;\ndebugF(m);\nthrow e;\ntrace(m);\nthrow e;\n"
    )
    write("a/src/main/java/B.java", "error(m);\nreturn;\n")
    write("a/src/test/java/C.java", "error(m);\nthrow e;\n")

    assertEquals(emptyList(), scan())
  }

  @Test
  fun `test the repository has no unexplained log-and-throw`() {
    LogAndThrowScanner.assertNoLogAndThrow(File("..").canonicalFile)
  }
}
