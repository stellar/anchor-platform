package org.stellar.anchor.ledger;

import static org.stellar.anchor.util.Log.warnF;

import java.io.IOException;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;

/**
 * An OkHttp application interceptor that refuses a response body larger than a limit, so a very
 * large Horizon or RPC answer is never read into memory.
 *
 * <p>A response that declares a {@code Content-Length} above the limit is refused before any body
 * byte is read. Any other body is wrapped in a source that fails at the first byte over the limit,
 * so a chunked body or one that outgrows its declared length is cut off as well. An event stream
 * has no total size and is passed through untouched.
 *
 * <p>The refusal is a {@link ResponseTooLargeException}. The SDK wraps the {@code IOException} it
 * gets from a call, so callers look for the refusal in the cause chain with {@link
 * #findRefusal(Throwable)}.
 */
public class ResponseSizeLimitInterceptor implements Interceptor {
  private final long maxBytes;

  public ResponseSizeLimitInterceptor(long maxBytes) {
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("The response size limit must be positive: " + maxBytes);
    }
    this.maxBytes = maxBytes;
  }

  @Override
  public Response intercept(Chain chain) throws IOException {
    Response response = chain.proceed(chain.request());
    ResponseBody body = response.body();
    if (body == null || isEventStream(body.contentType())) {
      return response;
    }
    String path = chain.request().url().encodedPath();
    if (body.contentLength() > maxBytes) {
      response.close();
      throw refusal(path);
    }
    Source limited = new LimitedSource(body.source(), maxBytes, path);
    ResponseBody wrapped =
        ResponseBody.create(Okio.buffer(limited), body.contentType(), body.contentLength());
    return response.newBuilder().body(wrapped).build();
  }

  /** Finds a {@link ResponseTooLargeException} in the cause chain of {@code t}, or null. */
  public static ResponseTooLargeException findRefusal(Throwable t) {
    for (int depth = 0; t != null && depth < 16; depth++) {
      if (t instanceof ResponseTooLargeException refusal) {
        return refusal;
      }
      t = t.getCause();
    }
    return null;
  }

  private static boolean isEventStream(MediaType type) {
    return type != null && "text".equals(type.type()) && "event-stream".equals(type.subtype());
  }

  private ResponseTooLargeException refusal(String path) {
    warnF("Refusing the response of {}: it is larger than {} bytes", path, maxBytes);
    return new ResponseTooLargeException(path, maxBytes);
  }

  /** Fails at the first byte over the limit; never pulls more than one byte past it. */
  private class LimitedSource extends ForwardingSource {
    private final long limit;
    private final String path;
    private long read = 0;

    LimitedSource(Source delegate, long limit, String path) {
      super(delegate);
      this.limit = limit;
      this.path = path;
    }

    @Override
    public long read(Buffer sink, long byteCount) throws IOException {
      long toRead = Math.min(byteCount, limit - read + 1);
      long n = super.read(sink, toRead);
      if (n > 0) {
        read += n;
        if (read > limit) {
          throw refusal(path);
        }
      }
      return n;
    }
  }

  /** A response body is larger than the configured limit. */
  public static class ResponseTooLargeException extends IOException {
    private final long limit;

    public ResponseTooLargeException(String path, long limit) {
      super(String.format("Response of %s is larger than the limit of %d bytes", path, limit));
      this.limit = limit;
    }

    public long getLimit() {
      return limit;
    }
  }
}
