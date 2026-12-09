package org.stellar.anchor.util;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.SocketFactory;

/**
 * A {@link SocketFactory} whose sockets deliver at most {@link #MAX_EXCHANGE_BYTES} bytes per
 * exchange.
 *
 * <p>An HTTP client bounds time and the decoded body, but not what its codec reads from the host
 * before it returns a body byte: OkHttp reads an HTTP/1.1 chunk-size line with no limit, so a host
 * that never ends that line makes the client buffer everything it receives. Counting the bytes on
 * the socket stops that for the chunk-size line, chunk extensions, trailers, headers and TLS
 * records alike.
 *
 * <p>An exchange is the bytes the host sends without the client writing anything: the count
 * restarts at 0 whenever the client writes to the socket, so a kept-alive connection gets a fresh
 * budget for each request. A read that would deliver a byte beyond the budget throws {@link
 * IOException}; no byte beyond the budget is ever returned.
 */
public class ByteLimitedSocketFactory extends SocketFactory {
  public static final long MAX_EXCHANGE_BYTES = 1_048_576L;

  @Override
  public Socket createSocket() {
    return new LimitedSocket();
  }

  @Override
  public Socket createSocket(String host, int port) throws IOException {
    return connected(new InetSocketAddress(host, port), null);
  }

  @Override
  public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
      throws IOException {
    return connected(
        new InetSocketAddress(host, port), new InetSocketAddress(localHost, localPort));
  }

  @Override
  public Socket createSocket(InetAddress host, int port) throws IOException {
    return connected(new InetSocketAddress(host, port), null);
  }

  @Override
  public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
      throws IOException {
    return connected(
        new InetSocketAddress(address, port), new InetSocketAddress(localAddress, localPort));
  }

  private static Socket connected(InetSocketAddress remote, InetSocketAddress local)
      throws IOException {
    Socket socket = new LimitedSocket();
    try {
      if (local != null) {
        socket.bind(local);
      }
      socket.connect(remote);
      return socket;
    } catch (IOException | RuntimeException e) {
      try {
        socket.close();
      } catch (IOException ignored) {
        // the connect failure is the one to report
      }
      throw e;
    }
  }

  private static final class LimitedSocket extends Socket {
    private final AtomicLong count = new AtomicLong();
    private InputStream limitedIn;
    private OutputStream restartingOut;

    @Override
    public synchronized InputStream getInputStream() throws IOException {
      if (limitedIn == null) {
        limitedIn = new LimitedInputStream(super.getInputStream(), count);
      }
      return limitedIn;
    }

    @Override
    public synchronized OutputStream getOutputStream() throws IOException {
      if (restartingOut == null) {
        restartingOut = new RestartingOutputStream(super.getOutputStream(), count);
      }
      return restartingOut;
    }
  }

  private static final class LimitedInputStream extends FilterInputStream {
    private final AtomicLong count;

    LimitedInputStream(InputStream in, AtomicLong count) {
      super(in);
      this.count = count;
    }

    private static IOException exceeded() {
      return new IOException(
          "Response exceeds the connection byte limit of " + MAX_EXCHANGE_BYTES + " bytes");
    }

    @Override
    public int read() throws IOException {
      boolean overBudget = count.get() >= MAX_EXCHANGE_BYTES;
      int b = in.read();
      if (b >= 0) {
        if (overBudget) {
          throw exceeded();
        }
        count.incrementAndGet();
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) {
        return in.read(b, off, len);
      }
      long remaining = MAX_EXCHANGE_BYTES - count.get();
      // Ask for no more than the budget left; at the limit ask for one byte to learn whether the
      // host sends more.
      int ask = remaining > 0 ? (int) Math.min(len, remaining) : 1;
      int n = in.read(b, off, ask);
      if (n > 0) {
        if (remaining <= 0) {
          throw exceeded();
        }
        count.addAndGet(n);
      }
      return n;
    }

    @Override
    public long skip(long n) throws IOException {
      if (n <= 0) {
        return 0;
      }
      long remaining = MAX_EXCHANGE_BYTES - count.get();
      long ask = remaining > 0 ? Math.min(n, remaining) : 1;
      long skipped = in.skip(ask);
      if (skipped > 0) {
        if (remaining <= 0) {
          throw exceeded();
        }
        count.addAndGet(skipped);
      }
      return skipped;
    }
  }

  private static final class RestartingOutputStream extends FilterOutputStream {
    private final AtomicLong count;

    RestartingOutputStream(OutputStream out, AtomicLong count) {
      super(out);
      this.count = count;
    }

    @Override
    public void write(int b) throws IOException {
      count.set(0);
      out.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      count.set(0);
      out.write(b, off, len);
    }
  }
}
