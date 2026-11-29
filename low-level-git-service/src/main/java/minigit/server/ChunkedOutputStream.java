package minigit.server;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * HTTP/1.1 chunked transfer-encoding encoder with a fixed-size staging buffer.
 *
 * <p>Producers can write a packfile in arbitrarily small pieces; this stream copies
 * them into a 64&nbsp;KB buffer and emits one HTTP chunk whenever the buffer fills.
 * Memory use is therefore independent of the payload size.</p>
 */
public class ChunkedOutputStream extends OutputStream {

    /** Fixed staging buffer used for every chunked response. */
    public static final int CHUNK_SIZE = 64 * 1024;

    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] LAST_CHUNK = {'0', '\r', '\n', '\r', '\n'};

    private final OutputStream out;
    private final byte[] buffer;
    private int buffered;
    private boolean finished;

    public ChunkedOutputStream(OutputStream out) {
        this(out, CHUNK_SIZE);
    }

    public ChunkedOutputStream(OutputStream out, int chunkSize) {
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive");
        }
        this.out = out;
        this.buffer = new byte[chunkSize];
    }

    @Override
    public void write(int b) throws IOException {
        ensureOpen();
        if (buffered == buffer.length) {
            flushChunk();
        }
        buffer[buffered++] = (byte) b;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        ensureOpen();
        java.util.Objects.checkFromIndexSize(off, len, b.length);

        // Large writes can bypass the staging copy while preserving chunk framing.
        if (buffered == 0 && len >= buffer.length) {
            int pos = off;
            int remaining = len;
            while (remaining > 0) {
                int n = Math.min(remaining, buffer.length);
                writeChunk(b, pos, n);
                pos += n;
                remaining -= n;
            }
            return;
        }

        while (len > 0) {
            int room = buffer.length - buffered;
            int n = Math.min(room, len);
            System.arraycopy(b, off, buffer, buffered, n);
            buffered += n;
            off += n;
            len -= n;
            if (buffered == buffer.length) {
                flushChunk();
            }
        }
    }

    /** Emits the pending data plus the terminating zero-length chunk. */
    public void finish() throws IOException {
        if (finished) {
            return;
        }
        flushChunk();
        out.write(LAST_CHUNK);
        out.flush();
        finished = true;
    }

    @Override
    public void flush() throws IOException {
        flushChunk();
        out.flush();
    }

    @Override
    public void close() throws IOException {
        finish();
    }

    private void flushChunk() throws IOException {
        if (buffered == 0) {
            return;
        }
        writeChunk(buffer, 0, buffered);
        buffered = 0;
    }

    private void writeChunk(byte[] data, int off, int len) throws IOException {
        out.write(Integer.toHexString(len).getBytes(StandardCharsets.US_ASCII));
        out.write(CRLF);
        out.write(data, off, len);
        out.write(CRLF);
    }

    private void ensureOpen() throws IOException {
        if (finished) {
            throw new IOException("Chunked stream already finished");
        }
    }
}
