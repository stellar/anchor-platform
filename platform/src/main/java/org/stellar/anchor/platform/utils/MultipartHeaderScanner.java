package org.stellar.anchor.platform.utils;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.apache.tomcat.util.http.fileupload.ParameterParser;

/**
 * Follows a multipart body as it arrives and counts the header lines of each part, the way Tomcat's
 * multipart parser splits it, so that a part can be refused before Tomcat builds its header map.
 *
 * <p>The delimiters, the end of a header section and the lines are found the way {@code
 * MultipartStream} and {@code FileUploadBase.getParsedHeaders} find them: the first delimiter is
 * {@code --boundary} anywhere in the preamble, later ones {@code \r\n--boundary}; after a delimiter
 * {@code \r\n} or a lone {@code \n} starts a header section and {@code --} ends the body; a header
 * section ends at the first {@code \r\n\r\n} found by Tomcat's own matcher (which restarts without
 * reconsidering the byte that broke a partial match); its lines end with {@code \r\n} and Tomcat
 * keeps those before the first empty line. Every such line is counted, folded or not.
 *
 * <p>A header section that contains {@code multipart/mixed} (ASCII letters in any case) is refused:
 * Tomcat parses such a part as a nested multipart body whose parts escape the part count.
 *
 * <p>The state is a few counters and two match tables the size of the boundary; nothing of the body
 * is kept.
 */
class MultipartHeaderScanner {
  enum Violation {
    LINES,
    NESTED_MULTIPART
  }

  private enum State {
    PREAMBLE,
    AFTER_DELIMITER,
    HEADERS,
    BODY,
    IGNORE
  }

  private static final byte CR = '\r';
  private static final byte LF = '\n';
  private static final byte DASH = '-';
  private static final byte[] HEADER_SEPARATOR = {CR, LF, CR, LF};
  private static final byte[] NESTED = "multipart/mixed".getBytes(StandardCharsets.ISO_8859_1);

  private final int maxLines;
  private final Matcher firstDelimiter;
  private final Matcher delimiter;
  private final Matcher nested = new Matcher(NESTED);
  private int bytesBeforeViolation = -1;

  private State state = State.PREAMBLE;
  // AFTER_DELIMITER: the first of the two bytes after a delimiter, or -1.
  private int marker = -1;
  // HEADERS: Tomcat's header separator matcher, the current line and the lines counted.
  private int separatorIndex;
  private int lineLength;
  private boolean previousWasCr;
  private boolean linesEnded;
  private int lines;

  private MultipartHeaderScanner(byte[] boundary, int maxLines) {
    this.maxLines = maxLines;
    this.firstDelimiter = new Matcher(concat(new byte[] {DASH, DASH}, boundary));
    this.delimiter = new Matcher(concat(new byte[] {CR, LF, DASH, DASH}, boundary));
  }

  /**
   * A scanner for a body of the given Content-Type, or {@code null} when it names no boundary
   * (Tomcat then refuses the body on its own). The boundary is read as {@code
   * FileUploadBase.getBoundary} reads it.
   */
  static MultipartHeaderScanner forContentType(String contentType, int maxLines) {
    ParameterParser parser = new ParameterParser();
    parser.setLowerCaseNames(true);
    Map<String, String> params = parser.parse(contentType, new char[] {';', ','});
    String boundary = params.get("boundary");
    if (boundary == null) {
      return null;
    }
    return new MultipartHeaderScanner(boundary.getBytes(StandardCharsets.ISO_8859_1), maxLines);
  }

  /** The header lines counted in the current part. */
  int lines() {
    return lines;
  }

  /**
   * How many bytes of the last {@link #scan} call came before the byte that crossed a limit; the
   * bytes before it are still inside the part's header section.
   */
  int bytesBeforeViolation() {
    return bytesBeforeViolation;
  }

  /**
   * Scans the next bytes of the body.
   *
   * @return the first limit crossed, or {@code null}; once a limit is crossed the scanner ignores
   *     the rest of the body
   */
  Violation scan(byte[] bytes, int offset, int length) {
    for (int i = offset; i < offset + length; i++) {
      Violation violation = next(bytes[i]);
      if (violation != null) {
        state = State.IGNORE;
        bytesBeforeViolation = i - offset;
        return violation;
      }
    }
    return null;
  }

  private Violation next(byte b) {
    switch (state) {
      case PREAMBLE:
        if (firstDelimiter.next(b)) {
          state = State.AFTER_DELIMITER;
          marker = -1;
        }
        return null;
      case BODY:
        if (delimiter.next(b)) {
          state = State.AFTER_DELIMITER;
          marker = -1;
        }
        return null;
      case AFTER_DELIMITER:
        afterDelimiter(b);
        return null;
      case HEADERS:
        return header(b);
      default:
        return null;
    }
  }

  /** {@code MultipartStream.readBoundary}: LF, CR LF or {@code --}; anything else ends parsing. */
  private void afterDelimiter(byte b) {
    if (marker < 0) {
      if (b == LF) {
        startHeaders();
      } else if (b == CR || b == DASH) {
        marker = b;
      } else {
        state = State.IGNORE;
      }
      return;
    }
    if (marker == CR && b == LF) {
      startHeaders();
    } else {
      // "--" is the end of the body (the epilogue is not parsed); anything else Tomcat refuses.
      state = State.IGNORE;
    }
  }

  private void startHeaders() {
    state = State.HEADERS;
    separatorIndex = 0;
    lineLength = 0;
    previousWasCr = false;
    linesEnded = false;
    lines = 0;
    nested.reset();
  }

  private Violation header(byte b) {
    if (nested.next(lowerAscii(b))) {
      return Violation.NESTED_MULTIPART;
    }
    if (!linesEnded) {
      lineLength++;
      if (previousWasCr && b == LF) {
        if (lineLength == 2) {
          // An empty line: Tomcat keeps no header after it.
          linesEnded = true;
        } else if (++lines > maxLines) {
          return Violation.LINES;
        }
        lineLength = 0;
      }
      previousWasCr = b == CR;
    }
    // MultipartStream.readHeaders: a mismatch resets the match without reconsidering the byte.
    if (b == HEADER_SEPARATOR[separatorIndex]) {
      separatorIndex++;
    } else {
      separatorIndex = 0;
    }
    if (separatorIndex == HEADER_SEPARATOR.length) {
      state = State.BODY;
      delimiter.reset();
    }
    return null;
  }

  private static byte lowerAscii(byte b) {
    return b >= 'A' && b <= 'Z' ? (byte) (b + ('a' - 'A')) : b;
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] result = new byte[a.length + b.length];
    System.arraycopy(a, 0, result, 0, a.length);
    System.arraycopy(b, 0, result, a.length, b.length);
    return result;
  }

  /** Finds the first occurrence of a pattern in a stream of bytes (Knuth-Morris-Pratt). */
  static class Matcher {
    private final byte[] pattern;
    private final int[] failure;
    private int matched;

    Matcher(byte[] pattern) {
      this.pattern = pattern;
      this.failure = new int[pattern.length];
      for (int i = 1, k = 0; i < pattern.length; i++) {
        while (k > 0 && pattern[i] != pattern[k]) {
          k = failure[k - 1];
        }
        if (pattern[i] == pattern[k]) {
          k++;
        }
        failure[i] = k;
      }
    }

    /** Feeds one byte; true when it completes the pattern (the match then starts over). */
    boolean next(byte b) {
      while (matched > 0 && b != pattern[matched]) {
        matched = failure[matched - 1];
      }
      if (b == pattern[matched]) {
        matched++;
      }
      if (matched == pattern.length) {
        matched = 0;
        return true;
      }
      return false;
    }

    void reset() {
      matched = 0;
    }
  }
}
