package minigit.server;

import java.io.IOException;
import java.io.InputStream;

/**
 * Exposes exactly the bytes of an HTTP message body delimited by Content-Length.
 *
 * <p>The wrapper never reads past the declared length, so a request body can be
 * consumed incrementally while the socket remains positioned for whatever comes
 * next. It deliberately does not close the underlying socket stream.</p>
 */
public class BoundedInputStream extends InputStream {

    private final InputStream in;
    private long remaining;

    public BoundedInputStream(InputStream in, long limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must be non-negative");
        }
        this.in = in;
        this.remaining = limit;
    }

    /** @return bytes still available from the declared Content-Length */
    public long remaining() {
        return remaining;
    }

    @Override
    public int read() throws IOException {
        if (remaining == 0) {
            return -1;
        }
        int b = in.read();
        if (b != -1) {
            remaining--;
        }
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (remaining == 0) {
            return -1;
        }
        if (len == 0) {
            return 0;
        }
        int n = in.read(b, off, (int) Math.min((long) len, remaining));
        if (n > 0) {
            remaining -= n;
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        long skipped = in.skip(Math.min(n, remaining));
        remaining -= skipped;
        return skipped;
    }

    @Override
    public int available() throws IOException {
        return (int) Math.min(in.available(), remaining);
    }

    @Override
    public void close() {
        // The HTTP connection owns the socket; closing the body must not close it.
    }
}
