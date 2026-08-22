package minigit.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Streaming (incremental) SHA-1 hashing.
 *
 * <p>The classic approach — {@code Sha1Hasher.hash(Files.readAllBytes(path))} — loads the entire
 * payload into heap before hashing. For a 100&nbsp;MB upload that means a 100&nbsp;MB byte array,
 * and for multi-GB objects it is an {@link OutOfMemoryError} waiting to happen.</p>
 *
 * <h2>How streaming works</h2>
 * <p>{@link MessageDigest} is an incremental primitive: {@code update(byte[], off, len)} folds
 * chunks into the internal hash state one at a time, and only {@code digest()} finalizes. That
 * means we can pipe an {@link InputStream} through the digest using a small fixed-size buffer
 * (64&nbsp;KB here) and never hold more than one chunk in memory, regardless of input size.</p>
 *
 * <p>This mirrors how real content-addressable stores (Git's {@code git hash-object --stdin},
 * Docker layers, IPFS) ingest large payloads.</p>
 */
public final class StreamingSha1Hasher {

    /** 64 KB read/update chunk — comfortably fits in CPU cache-friendly sizes while amortizing I/O. */
    public static final int CHUNK_SIZE = 64 * 1024;

    private StreamingSha1Hasher() {
    }

    /**
     * Creates a fresh SHA-1 digest instance.
     */
    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-1 algorithm not available", e);
        }
    }

    /**
     * Hashes a stream incrementally, reading in fixed-size chunks.
     * The stream is fully consumed but NOT closed — the caller owns it.
     *
     * @param in source of bytes (must not be null)
     * @return 40-character lowercase hex SHA-1
     * @throws IOException if reading fails
     */
    public static String hashStream(InputStream in) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buffer = new byte[CHUNK_SIZE];
        int read;
        while ((read = in.read(buffer, 0, buffer.length)) != -1) {
            digest.update(buffer, 0, read);
        }
        return Sha1Hasher.toHex(digest.digest());
    }

    /**
     * Convenience overload: hashes a file without loading it into memory.
     *
     * @param path file to hash
     * @return 40-character lowercase hex SHA-1
     * @throws IOException if reading fails
     */
    public static String hashFile(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            return hashStream(in);
        }
    }

    /**
     * Feeds a single chunk into an existing digest — exposed so callers that manage their own
     * read loop (e.g. hashing header+content from different sources) can reuse this class.
     */
    public static void update(MessageDigest digest, byte[] data, int off, int len) {
        digest.update(data, off, len);
    }
}
