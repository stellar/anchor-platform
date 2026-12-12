package org.stellar.anchor.platform.utils;

import static org.stellar.anchor.util.Log.warnF;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.InputBuffer;
import org.apache.tomcat.util.net.ApplicationBufferHandler;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.stellar.anchor.platform.utils.MultipartHeaderScanner.Violation;

/**
 * Refuses a multipart part with more header lines than the limit, or one that nests a {@code
 * multipart/mixed} body, before Tomcat parses it.
 *
 * <p>Tomcat bounds the number of parts and the bytes of each part's headers, but not the lines:
 * each distinct header name is an entry of the part's header map, held until the request ends, so
 * 100 parts of 50 short lines cost megabytes for a body of a few KiB (HackerOne #4298512). The
 * parts of a nested {@code multipart/mixed} body are not counted at all. Tomcat has no setting for
 * either, so this valve wraps the input buffer of the Coyote request, as {@link
 * RequestBodyReadDeadlineValve} does, and follows the body with a {@link MultipartHeaderScanner} as
 * Tomcat reads it. The read that would hand over the offending byte hands over only the bytes
 * before it and then ends the body: Tomcat's parser stops inside a part's header section, fails on
 * the early end, and the application sees a multipart parse failure and answers 400. The wrapper
 * does not throw, because Tomcat answers any read error with its own error page before the
 * application can. The rest of the body stays on the connection, where Tomcat swallows it at the
 * end of the request as for any body the application did not read.
 */
public class MultipartPartHeaderLimitValve extends ValveBase {
  private final int maxPartHeaderLines;

  public MultipartPartHeaderLimitValve(int maxPartHeaderLines) {
    super(true);
    this.maxPartHeaderLines = maxPartHeaderLines;
  }

  /** The customizer that adds the valve to the server's Tomcat context. */
  public static WebServerFactoryCustomizer<TomcatServletWebServerFactory> customizer(
      int maxPartHeaderLines) {
    return factory ->
        factory.addContextValves(new MultipartPartHeaderLimitValve(maxPartHeaderLines));
  }

  public int getMaxPartHeaderLines() {
    return maxPartHeaderLines;
  }

  @Override
  public void invoke(Request request, Response response) throws IOException, ServletException {
    MultipartHeaderScanner scanner = scannerFor(request);
    if (scanner == null) {
      getNext().invoke(request, response);
      return;
    }
    org.apache.coyote.Request coyoteRequest = request.getCoyoteRequest();
    InputBuffer original = coyoteRequest.getInputBuffer();
    coyoteRequest.setInputBuffer(
        new PartHeaderLimitInputBuffer(
            original, scanner, maxPartHeaderLines, request.getMethod(), request.getRequestURI()));
    try {
      getNext().invoke(request, response);
    } finally {
      // Tomcat reuses the processor for the next request; a stale wrapper would scan it.
      coyoteRequest.setInputBuffer(original);
    }
  }

  /**
   * A scanner for a first dispatch whose body Tomcat would parse as multipart: the same
   * Content-Type test as Tomcat's {@code FileItemIteratorImpl}. {@code null} otherwise, and when
   * the Content-Type names no boundary (Tomcat refuses that body on its own).
   */
  private MultipartHeaderScanner scannerFor(Request request) {
    if (request.getDispatcherType() != DispatcherType.REQUEST) {
      return null;
    }
    String contentType = request.getContentType();
    if (contentType == null || !contentType.toLowerCase(Locale.ENGLISH).startsWith("multipart/")) {
      return null;
    }
    return MultipartHeaderScanner.forContentType(contentType, maxPartHeaderLines);
  }

  /** Delivers the body from the original buffer and ends it at the read that crosses a limit. */
  static class PartHeaderLimitInputBuffer implements InputBuffer {
    private final InputBuffer delegate;
    private final MultipartHeaderScanner scanner;
    private final int maxLines;
    private final String method;
    private final String uri;
    private boolean refused = false;
    private int violationOffset;
    private byte[] scratch;

    PartHeaderLimitInputBuffer(
        InputBuffer delegate,
        MultipartHeaderScanner scanner,
        int maxLines,
        String method,
        String uri) {
      this.delegate = delegate;
      this.scanner = scanner;
      this.maxLines = maxLines;
      this.method = method;
      this.uri = uri;
    }

    @Override
    public int doRead(ApplicationBufferHandler handler) throws IOException {
      if (refused) {
        return -1;
      }
      int n = delegate.doRead(handler);
      if (n <= 0) {
        return n;
      }
      ByteBuffer buffer = handler.getByteBuffer();
      int position = buffer.position();
      Violation violation = scan(buffer, n);
      if (violation == null) {
        return n;
      }
      refused = true;
      String reason =
          violation == Violation.NESTED_MULTIPART
              ? "a part nests a multipart/mixed body"
              : "a part has more than " + maxLines + " header lines";
      warnF("Refusing the multipart body of {} {}: {}", method, uri, reason);
      // Hand over the header bytes before the offending one, so the parser is inside a header
      // section when the body ends: an end before the first part would read as zero parts.
      // Tomcat reads what is left in the buffer before it looks at the end of the stream.
      buffer.limit(position + violationOffset);
      return violationOffset > 0 ? violationOffset : -1;
    }

    @Override
    public int available() {
      return delegate.available();
    }

    /**
     * Scans the {@code n} bytes the read put at the buffer's position, leaving the buffer as is.
     */
    private Violation scan(ByteBuffer buffer, int n) {
      if (buffer.hasArray()) {
        Violation violation =
            scanner.scan(buffer.array(), buffer.arrayOffset() + buffer.position(), n);
        violationOffset = scanner.bytesBeforeViolation();
        return violation;
      }
      ByteBuffer view = buffer.duplicate();
      if (scratch == null) {
        scratch = new byte[8192];
      }
      int done = 0;
      while (done < n) {
        int chunk = Math.min(n - done, scratch.length);
        view.get(scratch, 0, chunk);
        Violation violation = scanner.scan(scratch, 0, chunk);
        if (violation != null) {
          violationOffset = done + scanner.bytesBeforeViolation();
          return violation;
        }
        done += chunk;
      }
      return null;
    }
  }
}
