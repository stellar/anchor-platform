package org.stellar.anchor.util;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import org.xbill.DNS.EDNSOption;
import org.xbill.DNS.Message;
import org.xbill.DNS.Record;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.Section;
import org.xbill.DNS.TSIG;

/**
 * Hands the lookup session a response with at most {@code maxRecordsPerSection} records in each of
 * its answer, authority and additional sections.
 *
 * <p>dnsjava's {@code Cache} keeps every RRset of a response for its TTL, including the NS records
 * of the authority section and the glue addresses of the additional section, and it counts names,
 * not records. A nameserver that sends thousands of records per name would otherwise decide how
 * much heap each looked-up name costs. The cut happens before the session sees the response, so a
 * lookup that the caller already abandoned stores the same few records.
 */
class RecordLimitingResolver implements Resolver {
  private static final int[] SECTIONS = {Section.ANSWER, Section.AUTHORITY, Section.ADDITIONAL};

  private final Resolver delegate;
  // Package-private so tests can assert the cap a constructor chain applied.
  final int maxRecordsPerSection;

  RecordLimitingResolver(Resolver delegate, int maxRecordsPerSection) {
    this.delegate = delegate;
    this.maxRecordsPerSection = maxRecordsPerSection;
  }

  @Override
  public CompletionStage<Message> sendAsync(Message query) {
    return delegate.sendAsync(query).thenApply(this::limit);
  }

  @Override
  public CompletionStage<Message> sendAsync(Message query, Executor executor) {
    return delegate.sendAsync(query, executor).thenApply(this::limit);
  }

  private Message limit(Message response) {
    for (int section : SECTIONS) {
      List<Record> records = response.getSection(section);
      if (records.size() > maxRecordsPerSection) {
        List<Record> kept = List.copyOf(records.subList(0, maxRecordsPerSection));
        response.removeAllRecords(section);
        for (Record record : kept) {
          response.addRecord(record, section);
        }
      }
    }
    return response;
  }

  @Override
  public void setPort(int port) {
    delegate.setPort(port);
  }

  @Override
  public void setTCP(boolean flag) {
    delegate.setTCP(flag);
  }

  @Override
  public void setIgnoreTruncation(boolean flag) {
    delegate.setIgnoreTruncation(flag);
  }

  @Override
  public void setEDNS(int version, int payloadSize, int flags, List<EDNSOption> options) {
    delegate.setEDNS(version, payloadSize, flags, options);
  }

  @Override
  public void setTSIGKey(TSIG key) {
    delegate.setTSIGKey(key);
  }

  @Override
  public void setTimeout(Duration timeout) {
    delegate.setTimeout(timeout);
  }

  @Override
  public Duration getTimeout() {
    return delegate.getTimeout();
  }
}
