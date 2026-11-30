package org.stellar.anchor.util

import java.net.InetAddress
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.EDNSOption
import org.xbill.DNS.Message
import org.xbill.DNS.NSRecord
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Resolver
import org.xbill.DNS.Section
import org.xbill.DNS.TSIG
import org.xbill.DNS.Type

class RecordLimitingResolverTest {
  private val limit = 16
  private val query =
    Message.newQuery(Record.newRecord(Name.fromString("evil.example."), Type.A, DClass.IN))

  private class FixedResolver(private val response: CompletionStage<Message>) : Resolver {
    override fun setPort(port: Int) {}

    override fun setTCP(flag: Boolean) {}

    override fun setIgnoreTruncation(flag: Boolean) {}

    override fun setEDNS(
      version: Int,
      payloadSize: Int,
      flags: Int,
      options: MutableList<EDNSOption>?,
    ) {}

    override fun setTSIGKey(key: TSIG?) {}

    override fun setTimeout(timeout: Duration) {}

    override fun sendAsync(query: Message): CompletionStage<Message> = response

    override fun sendAsync(query: Message, executor: Executor): CompletionStage<Message> = response
  }

  private fun address(i: Int): InetAddress =
    InetAddress.getByAddress(byteArrayOf(20, (i shr 16).toByte(), (i shr 8).toByte(), i.toByte()))

  private fun aRecord(owner: String, i: Int): Record =
    ARecord(Name.fromString(owner), DClass.IN, 604_800, address(i))

  private fun nsRecord(i: Int): Record =
    NSRecord(
      Name.fromString("evil.example."),
      DClass.IN,
      604_800,
      Name.fromString("ns$i.evil.example."),
    )

  private fun response(
    answers: Int = 0,
    authority: Int = 0,
    additional: Int = 0,
  ): Message {
    val message = Message(query.header.id)
    message.addRecord(query.question, Section.QUESTION)
    repeat(answers) { message.addRecord(aRecord("evil.example.", it), Section.ANSWER) }
    repeat(authority) { message.addRecord(nsRecord(it), Section.AUTHORITY) }
    repeat(additional) { message.addRecord(aRecord("ns$it.evil.example.", it), Section.ADDITIONAL) }
    return message
  }

  private fun limited(response: Message): Message =
    RecordLimitingResolver(FixedResolver(CompletableFuture.completedFuture(response)), limit)
      .sendAsync(query)
      .toCompletableFuture()
      .get()

  @Test
  fun `test an answer section of 4000 records is cut to the first 16`() {
    val input = response(answers = 4_000)
    val expected = input.getSection(Section.ANSWER).take(limit)

    val out = limited(input)

    assertEquals(expected, out.getSection(Section.ANSWER))
    assertEquals(limit, out.header.getCount(Section.ANSWER))
  }

  @Test
  fun `test an authority section of 4000 records is cut to the first 16`() {
    val input = response(authority = 4_000)
    val expected = input.getSection(Section.AUTHORITY).take(limit)

    val out = limited(input)

    assertEquals(expected, out.getSection(Section.AUTHORITY))
    assertEquals(limit, out.header.getCount(Section.AUTHORITY))
  }

  @Test
  fun `test an additional section of 4000 records is cut to the first 16`() {
    val input = response(additional = 4_000)
    val expected = input.getSection(Section.ADDITIONAL).take(limit)

    val out = limited(input)

    assertEquals(expected, out.getSection(Section.ADDITIONAL))
    assertEquals(limit, out.header.getCount(Section.ADDITIONAL))
  }

  @Test
  fun `test each section is cut independently`() {
    val out = limited(response(answers = 40, authority = 3, additional = 4_000))

    assertEquals(limit, out.getSection(Section.ANSWER).size)
    assertEquals(3, out.getSection(Section.AUTHORITY).size)
    assertEquals(limit, out.getSection(Section.ADDITIONAL).size)
    assertEquals(1, out.getSection(Section.QUESTION).size)
  }

  @Test
  fun `test a section of exactly 16 records is unchanged`() {
    val input = response(answers = 16, authority = 16, additional = 16)
    val answers = input.getSection(Section.ANSWER).toList()
    val authority = input.getSection(Section.AUTHORITY).toList()
    val additional = input.getSection(Section.ADDITIONAL).toList()

    val out = limited(input)

    assertEquals(answers, out.getSection(Section.ANSWER))
    assertEquals(authority, out.getSection(Section.AUTHORITY))
    assertEquals(additional, out.getSection(Section.ADDITIONAL))
  }

  @Test
  fun `test a section of 17 records loses only the 17th`() {
    val input = response(answers = 17)
    val all = input.getSection(Section.ANSWER).toList()

    val out = limited(input)

    assertEquals(all.take(16), out.getSection(Section.ANSWER))
    assertTrue(!out.getSection(Section.ANSWER).contains(all[16]))
  }

  @Test
  fun `test 17 records in the authority or additional section lose only the 17th`() {
    val authority = response(authority = 17)
    val authorityAll = authority.getSection(Section.AUTHORITY).toList()
    val additional = response(additional = 17)
    val additionalAll = additional.getSection(Section.ADDITIONAL).toList()

    assertEquals(authorityAll.take(16), limited(authority).getSection(Section.AUTHORITY))
    assertEquals(additionalAll.take(16), limited(additional).getSection(Section.ADDITIONAL))
  }

  @Test
  fun `test an empty section stays empty and the header counts match`() {
    val out = limited(response(answers = 4_000))

    assertTrue(out.getSection(Section.AUTHORITY).isEmpty())
    assertTrue(out.getSection(Section.ADDITIONAL).isEmpty())
    for (section in listOf(Section.ANSWER, Section.AUTHORITY, Section.ADDITIONAL)) {
      assertEquals(out.getSection(section).size, out.header.getCount(section))
    }
  }

  @Test
  fun `test the executor variant cuts the response too`() {
    val resolver =
      RecordLimitingResolver(
        FixedResolver(CompletableFuture.completedFuture(response(answers = 4_000))),
        limit,
      )

    val out = resolver.sendAsync(query, Executor { it.run() }).toCompletableFuture().get()

    assertEquals(limit, out.getSection(Section.ANSWER).size)
  }

  @Test
  fun `test a delegate failure is propagated unchanged`() {
    val failure = java.io.IOException("nameserver unreachable")
    val resolver =
      RecordLimitingResolver(
        FixedResolver(CompletableFuture.failedFuture(failure)),
        limit,
      )

    val ex =
      assertThrows(ExecutionException::class.java) {
        resolver.sendAsync(query).toCompletableFuture().get()
      }

    assertSame(failure, ex.cause)
  }

  @Test
  fun `test a delegate failure is propagated unchanged through the executor variant`() {
    val failure = java.io.IOException("nameserver unreachable")
    val resolver =
      RecordLimitingResolver(
        FixedResolver(CompletableFuture.failedFuture(failure)),
        limit,
      )

    val ex =
      assertThrows(ExecutionException::class.java) {
        resolver.sendAsync(query, Executor { it.run() }).toCompletableFuture().get()
      }

    assertSame(failure, ex.cause)
  }
}
