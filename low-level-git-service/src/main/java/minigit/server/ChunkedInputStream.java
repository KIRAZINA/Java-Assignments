package minigit.server;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Incremental HTTP/1.1 chunked transfer-encoding decoder.
 *
 * <p>Only one chunk header, the chunk's body bytes as requested by the caller, and
 * the terminating CRLF are held in memory at a time. That is what lets a
 * {@code git-receive-pack} upload be handed straight to the packfile parser instead
 * of first being expanded into a body-sized byte array.</p>
 */
public class ChunkedInputStream extends InputStream {

    private static final int MAX_CHUNK_LINE = 8 * 1024;

    private final InputStream in;
    private long chunkRemaining;
    private boolean finished;

    public ChunkedInputStream(InputStream in) {
        this.in = in;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n == -1 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        java.util.Objects.checkFromIndexSize(off, len, b.length);
        if (finished) {
            return -1;
        }
        if (len == 0) {
            return 0;
        }

        if (chunkRemaining == 0) {
            if (!readNextChunk()) {
                return -1;
            }
        }

        int n = in.read(b, off, (int) Math.min((long) len, chunkRemaining));
        if (n == -1) {
            throw new EOFException("Unexpected end of chunked request body");
        }
        chunkRemaining -= n;
        if (chunkRemaining == 0) {
            readCrlf();
        }
        return n;
    }

    /** Reads the next chunk-size line, or consumes trailers after the last chunk. */
    private boolean readNextChunk() throws IOException {
        String line = readAsciiLine();
        if (line == null) {
            throw new EOFException("Unexpected end of chunked request body");
        }
        int semicolon = line.indexOf(';');
        String sizeText = (semicolon >= 0 ? line.substring(0, semicolon) : line).trim();
        if (sizeText.isEmpty()) {
            throw new IOException("Malformed chunk size");
        }
        long size;
        try {
            size = Long.parseLong(sizeText, 16);
        } catch (NumberFormatException e) {
            throw new IOException("Malformed chunk size: " + sizeText, e);
        }
        if (size < 0) {
            throw new IOException("Negative chunk size");
        }
        if (size == 0) {
            consumeTrailers();
            finished = true;
            return false;
        }
        chunkRemaining = size;
        return true;
    }

    private void consumeTrailers() throws IOException {
        while (true) {
            String line = readAsciiLine();
            if (line == null) {
                throw new EOFException("Unexpected end of chunked trailers");
            }
            if (line.isEmpty()) {
                return;
            }
        }
    }

    private void readCrlf() throws IOException {
        int cr = in.read();
        int lf = in.read();
        if (cr != '\r' || lf != '\n') {
            throw new IOException("Malformed chunk terminator");
        }
    }

    private String readAsciiLine() throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int b = in.read();
            if (b == -1) {
                return line.length() == 0 ? null : line.toString();
            }
            if (b == '\n') {
                int end = line.length();
                if (end > 0 && line.charAt(end - 1) == '\r') {
                    line.setLength(end - 1);
                }
                return line.toString();
            }
            if (line.length() >= MAX_CHUNK_LINE) {
                throw new IOException("Chunk header line too long");
            }
            line.append((char) b);
        }
    }

    @Override
    public int available() throws IOException {
        if (finished) {
            return 0;
        }
        return (int) Math.min(in.available(), chunkRemaining);
    }

    @Override
    public void close() {
        // The HTTP connection owns the socket; closing the body must not close it.
    }
}