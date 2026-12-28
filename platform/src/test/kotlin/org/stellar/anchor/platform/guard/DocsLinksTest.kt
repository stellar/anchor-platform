package org.stellar.anchor.platform.guard

import java.io.File
import java.net.URLDecoder
import java.nio.file.Path
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Every link in `docs/` resolves, and every file in it is linked from another document. */
class DocsLinksTest {
  @TempDir lateinit var tmp: Path

  private val repoRoot = File("..").canonicalFile

  /** The entry page, and the dashboard that ANCHOR-982 replaces. */
  private val unlinked =
    setOf(
      "docs/README.md",
      "docs/resources/grafana-dashboard/anchor-platform-grafana-dashboard.json",
    )

  /** `[text](target)`, with an optional title, and the definition `[ref]: target`. */
  private val link =
    Regex("""\]\(([^)\s]+)(?:\s+"[^"]*")?\)|^ {0,3}\[[^\]]+]:\s*(\S+)""", RegexOption.MULTILINE)
  private val scheme = Regex("^[a-z][a-z0-9+.-]*:", RegexOption.IGNORE_CASE)

  private fun docs(root: File) =
    File(root, "docs").walkTopDown().filter { it.isFile && !it.isHidden }.toList()

  /** The repository files that [doc] links to, by link. External links and anchors are left out. */
  private fun targets(root: File, doc: File): Map<String, File> =
    link
      .findAll(doc.readText())
      .map { it.groupValues[1] + it.groupValues[2] }
      .filterNot { it.startsWith("#") || scheme.containsMatchIn(it) }
      .associateWith {
        val path = URLDecoder.decode(it.substringBefore("#").replace("+", "%2B"), "UTF-8")
        val base = if (path.startsWith("/")) root else doc.parentFile
        File(base, path).canonicalFile
      }

  private fun brokenLinks(root: File): List<String> =
    docs(root)
      .filter { it.extension == "md" }
      .flatMap { doc ->
        targets(root, doc)
          .filterValues { !it.exists() }
          .keys
          .map { "${doc.relativeTo(root).path}: $it" }
      }

  private fun orphans(root: File): List<String> {
    val files = docs(root)
    val linked =
      files
        .filter { it.extension == "md" }
        .flatMap { doc -> targets(root, doc).values.filter { it != doc } }
        .toSet()
    return files.filter { it !in linked }.map { it.relativeTo(root).path }.sorted()
  }

  private fun write(path: String, content: String) =
    File(tmp.toFile(), path).let {
      it.parentFile.mkdirs()
      it.writeText(content)
    }

  @Test
  fun `test every link in docs resolves`() {
    assertEquals(emptyList(), brokenLinks(repoRoot))
  }

  @Test
  fun `test every file in docs is linked from another document`() {
    assertEquals(unlinked.toList().sorted(), orphans(repoRoot))
  }

  @Test
  fun `test the docs readme is the repository readme`() {
    assertEquals(
      File(repoRoot, "README.md").readText(),
      File(repoRoot, "docs/README.md").readText()
    )
  }

  @Test
  fun `test a broken link and an orphan are reported by name`() {
    val root = tmp.toFile().canonicalFile
    write(
      "docs/README.md",
      "[a](01%20-%20Guides/a.md#part) [b](/docs/b.md) [gone](gone.md) [top](#top) " +
        "[web](https://stellar.org/x.md) [mail](mailto:a@example.com) [t](titled.md \"T\") [r][ref]\n\n" +
        "[ref]: reference.md\n"
    )
    write("docs/01 - Guides/a.md", "![img](/docs/img.png)")
    write("docs/b.md", "[self](b.md)")
    write("docs/img.png", "")
    write("docs/orphan.md", "[self](orphan.md)")

    assertEquals(
      listOf("gone.md", "titled.md", "reference.md").map { "docs/README.md: $it" },
      brokenLinks(root)
    )
    assertEquals(listOf("docs/README.md", "docs/orphan.md"), orphans(root))
  }
}
