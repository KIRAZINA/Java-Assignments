package minigit.core;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.CountingOutputStream;
import minigit.util.StreamingSha1Hasher;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.UncheckedIOException;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Minimal Git packfile codec (Task 3) — write and read v2 packfiles containing
 * full (non-delta) objects of type commit, tree, or blob.
 *
 * <h2>Packfile layout</h2>
 * <pre>
 *   "PACK"          4 bytes magic
 *   version         4 bytes big-endian (always 2)
 *   object count    4 bytes big-endian
 *   entries...      one per object:
 *       header      variable-length: [cont|type(3)|size(4)] then [cont|size(7)]*
 *       data        zlib-deflated object content
 *   trailer         20-byte SHA-1 over everything before it
 * </pre>
 *
 * <h2>Streaming</h2>
 * <p>The reader consumes an {@link InputStream} directly. It never buffers the raw
 * packfile: each entry is inflated through a fixed 64&nbsp;KB zlib buffer and handed to
 * the caller as it is decoded. The writer mirrors this by emitting header bytes and
 * deflated data straight into an {@link OutputStream}. The SHA-1 trailer is calculated
 * incrementally in both directions. {@code readPack(byte[])} and {@code writePack(List)}
 * remain as convenience wrappers for small in-memory tests.</p>
 *
 * <h2>Delta compression</h2>
 * <p>Real packfiles also contain OBJ_OFS_DELTA (6) and OBJ_REF_DELTA (7) entries that store
 * diffs against other objects. They are deliberately out of scope here — every entry we emit or
 * accept is a full object, which is exactly what a fresh {@code git init} + first push produces.</p>
 */
public final class PackfileParser {

    private static final byte[] MAGIC = {'P', 'A', 'C', 'K'};
    private static final int VERSION = 2;
    /** 20-byte SHA-1 checksum trailer at the end of every packfile. */
    public static final int TRAILER_SIZE = 20;
    /** Fixed zlib and copy buffer used by both directions. */
    public static final int BUFFER_SIZE = StreamingSha1Hasher.CHUNK_SIZE;
    /** SHA-1 always hashes the 20 bytes of the trailer separately. */
    private static final int HASH_TAIL_SIZE = TRAILER_SIZE;

    /** Git wire codes for the three supported full-object types. */
    public static final int OBJ_COMMIT = 1;
    public static final int OBJ_TREE = 2;
    public static final int OBJ_BLOB = 3;

    private PackfileParser() {
    }

    // ==================== Type mapping ====================

    public static ObjectType codeToType(int code) {
        return switch (code) {
            case OBJ_COMMIT -> ObjectType.COMMIT;
            case OBJ_TREE -> ObjectType.TREE;
            case OBJ_BLOB -> ObjectType.BLOB;
            default -> throw new IllegalArgumentException("Unsupported pack entry type: " + code);
        };
    }

    public static int typeToCode(ObjectType type) {
        return switch (type) {
            case COMMIT -> OBJ_COMMIT;
            case TREE -> OBJ_TREE;
            case BLOB -> OBJ_BLOB;
        };
    }

    // ==================== Writing ====================

    /**
     * Serializes objects into a complete packfile including the SHA-1 trailer.
     * This convenience overload materializes the result; prefer
     * {@link #writePack(List, OutputStream)} for large packs.
     *
     * @param objects objects to pack (order preserved)
     * @return packfile bytes
     */
    public static byte[] writePack(List<GitObject> objects) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            writePack(objects, out);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write in-memory packfile", e);
        }
        return out.toByteArray();
    }

    /**
     * Streams a complete v2 packfile into {@code out}, including the SHA-1 trailer.
     * The stream is not closed. Memory use is bounded by {@link #BUFFER_SIZE}.
     *
     * @param objects objects to pack (order preserved)
     * @param out     destination stream
     * @return number of bytes written, including the 20-byte trailer
     * @throws IOException if writing fails
     */
    public static long writePack(List<GitObject> objects, OutputStream out) throws IOException {
        Objects.requireNonNull(objects, "objects");
        return writePack(objects.size(), objects, out);
    }

    /**
     * Streams a packfile from a lazy object source. The caller must pass the exact object
     * count because the pack header precedes the entries; no object list is materialized.
     *
     * @param objectCount number of objects that {@code objects} will yield
     * @param objects     lazy object source, consumed once
     * @param out         destination stream (not closed)
     * @return number of bytes written, including the trailer
     * @throws IOException if writing or retrieving an object fails
     */
    public static long writePack(int objectCount, Iterable<GitObject> objects,
                                 OutputStream out) throws IOException {
        Objects.requireNonNull(objects, "objects");
        Objects.requireNonNull(out, "out");
        if (objectCount < 0) {
            throw new IllegalArgumentException("objectCount must be non-negative");
        }

        CountingOutputStream counter = new CountingOutputStream(out);
        MessageDigest digest = StreamingSha1Hasher.newDigest();
        DigestOutputStream digestOut = new DigestOutputStream(counter, digest);

        digestOut.write(MAGIC);
        writeUInt32(digestOut, VERSION);
        writeUInt32(digestOut, objectCount);

        byte[] buffer = new byte[BUFFER_SIZE];
        int emitted = 0;
        for (GitObject obj : objects) {
            if (emitted >= objectCount) {
                throw new IOException("Object source yielded more than " + objectCount + " objects");
            }
            Objects.requireNonNull(obj, "objects contains null");
            byte[] content = obj.getContent();
            writeEntryHeader(digestOut, typeToCode(obj.getType()), content.length);

            // zlib-compress the raw content (default Deflater = zlib-wrapped, same as Git).
            Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
            try {
                deflater.setInput(content);
                deflater.finish();
                while (!deflater.finished()) {
                    int n = deflater.deflate(buffer);
                    if (n == 0 && !deflater.finished()) {
                        throw new IOException("Deflater made no progress");
                    }
                    if (n > 0) {
                        digestOut.write(buffer, 0, n);
                    }
                }
            } finally {
                deflater.end();
            }
            emitted++;
        }
        if (emitted != objectCount) {
            throw new IOException("Object source yielded " + emitted
                    + " objects, expected " + objectCount);
        }

        // Trailer: SHA-1 over everything written before it. Write it directly to the
        // counting stream, not through the digest stream, or it would hash itself.
        byte[] trailer = digest.digest();
        counter.write(trailer);
        return counter.getCount();
    }

    /** Writes the variable-length type+size entry header.
     *  First byte layout: [cont(1)][type(3)][low-4-size-bits]; continuation bytes carry the
     *  next 7 size bits each, least-significant group first (little-endian bit groups). */
    static void writeEntryHeader(ByteArrayOutputStream out, int typeCode, long size) {
        try {
            writeEntryHeader((OutputStream) out, typeCode, size);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Streaming counterpart of {@link #writeEntryHeader(ByteArrayOutputStream, int, long)}. */
    static void writeEntryHeader(OutputStream out, int typeCode, long size) throws IOException {
        int b = (typeCode << 4) | ((int) (size & 0x0F));
        size >>>= 4;
        if (size != 0) {
            b |= 0x80;
        }
        out.write(b);
        while (size != 0) {
            int c = (int) (size & 0x7F);
            size >>>= 7;
            if (size != 0) {
                c |= 0x80;
            }
            out.write(c);
        }
    }

    private static void writeUInt32(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeUInt32(OutputStream out, int value) throws IOException {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    // ==================== Reading ====================

    /**
     * Parses a packfile back into objects. Verifies magic, version and the SHA-1 trailer,
     * then inflates each entry. Delta entries are rejected with a descriptive error.
     *
     * @param pack packfile bytes
     * @return decoded objects in pack order
     * @throws IllegalArgumentException on any structural problem
     */
    public static List<GitObject> readPack(byte[] pack) {
        if (pack == null || pack.length < 12 + TRAILER_SIZE) {
            throw new IllegalArgumentException("Packfile too small");
        }
        try {
            return readPack(new ByteArrayInputStream(pack));
        } catch (IOException e) {
            throw new IllegalArgumentException("Malformed packfile", e);
        }
    }

    /**
     * Parses a packfile directly from a stream. No raw-pack buffer is allocated.
     *
     * @param input packfile source (not closed)
     * @return decoded objects in pack order
     * @throws IOException              if the source fails
     * @throws IllegalArgumentException on structural or checksum errors
     */
    public static List<GitObject> readPack(InputStream input) throws IOException {
        List<GitObject> result = new ArrayList<>();
        readPack(input, result::add);
        return result;
    }

    /** Receives each decoded object as soon as its entry has been inflated. */
    @FunctionalInterface
    public interface EntryConsumer {
        void accept(GitObject object) throws IOException;
    }

    /**
     * Streams a packfile, passing each fully inflated object to {@code consumer} before
     * reading the next entry. This keeps at most one object plus one 64&nbsp;KB zlib
     * buffer live, even for a pack containing thousands of objects.
     *
     * <p>The SHA-1 trailer can only be checked after all entries have been consumed, so
     * a consumer may observe objects before a checksum failure is reported. Callers that
     * require all-or-nothing publication (for example a ref update) should defer that
     * publication until this method returns normally.</p>
     *
     * @param input    packfile source (not closed)
     * @param consumer called once per decoded object
     * @throws IOException              if the source or consumer fails
     * @throws IllegalArgumentException on structural or checksum errors
     */
    public static void readPack(InputStream input, EntryConsumer consumer) throws IOException {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(consumer, "consumer");

        // Buffer the transport once, then layer a lagging SHA-1 over the bytes actually
        // returned to the parser. The digest trail holds the final 20 bytes (the trailer)
        // back so the checksum is computed over exactly the bytes preceding it.
        InputStream buffered = input instanceof BufferedInputStream
                ? input : new BufferedInputStream(input, BUFFER_SIZE);
        TrailingDigestInputStream hashing = new TrailingDigestInputStream(buffered);
        PushbackInputStream in = new PushbackInputStream(hashing, BUFFER_SIZE);

        byte[] header = new byte[12];
        if (!readFully(in, header, 0, header.length)) {
            throw new IllegalArgumentException("Packfile too small");
        }
        if (header[0] != MAGIC[0] || header[1] != MAGIC[1]
                || header[2] != MAGIC[2] || header[3] != MAGIC[3]) {
            throw new IllegalArgumentException("Bad packfile magic");
        }
        int version = readUInt32(header, 4);
        if (version != VERSION) {
            throw new IllegalArgumentException("Unsupported pack version: " + version);
        }
        int count = readUInt32(header, 8);
        if (count < 0) {
            throw new IllegalArgumentException("Invalid object count: " + Integer.toUnsignedString(count));
        }

        for (int i = 0; i < count; i++) {
            EntryHeader entry = readEntryHeader(in);
            if (entry.typeCode() == 6 || entry.typeCode() == 7) {
                throw new IllegalArgumentException(
                        "Delta objects (OFS/REF) are not supported by this packfile reader");
            }
            if (entry.size() < 0 || entry.size() > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Pack object too large: " + entry.size());
            }
            ObjectType type = codeToType(entry.typeCode());
            byte[] content = inflateEntry(in, entry.size());
            consumer.accept(new GitObject(type, content));
        }

        byte[] actualTrailer = new byte[TRAILER_SIZE];
        if (!readFully(in, actualTrailer, 0, TRAILER_SIZE)) {
            throw new IllegalArgumentException("Packfile truncated: missing checksum trailer");
        }
        if (in.read() != -1) {
            throw new IllegalArgumentException("Trailing data after packfile checksum");
        }

        byte[] expectedTrailer = hashing.digest();
        if (!java.util.Arrays.equals(expectedTrailer, actualTrailer)) {
            throw new IllegalArgumentException("Packfile checksum mismatch");
        }
    }

    /** Parsed entry header: type code, uncompressed size, offset after the header. */
    record EntryHeader(int typeCode, long size, int nextOffset) {
    }

    static EntryHeader readEntryHeader(byte[] data, int offset) {
        int b = data[offset] & 0xFF;
        int typeCode = (b >> 4) & 0x07;
        long size = b & 0x0F;
        int shift = 4;
        int pos = offset + 1;
        while ((b & 0x80) != 0) {
            if (pos >= data.length) {
                throw new IllegalArgumentException("Truncated pack entry header");
            }
            b = data[pos++] & 0xFF;
            size |= ((long) (b & 0x7F)) << shift;
            shift += 7;
            if (shift > 63) {
                throw new IllegalArgumentException("Pack entry size overflow");
            }
        }
        return new EntryHeader(typeCode, size, pos);
    }

    /** Streaming entry-header parser; no look-ahead into the compressed payload. */
    static EntryHeader readEntryHeader(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) {
            throw new IllegalArgumentException("Packfile truncated: expected entry header");
        }
        int typeCode = (b >> 4) & 0x07;
        long size = b & 0x0F;
        int shift = 4;
        while ((b & 0x80) != 0) {
            b = in.read();
            if (b == -1) {
                throw new IllegalArgumentException("Truncated pack entry header");
            }
            size |= ((long) (b & 0x7F)) << shift;
            shift += 7;
            if (shift > 63) {
                throw new IllegalArgumentException("Pack entry size overflow");
            }
        }
        return new EntryHeader(typeCode, size, -1);
    }

    /**
     * Inflates exactly {@code size} bytes from the stream and pushes back any compressed
     * bytes the Inflater read beyond the end of this zlib stream.
     */
    private static byte[] inflateEntry(PushbackInputStream in, long size) throws IOException {
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Pack object too large: " + size);
        }
        byte[] content = new byte[(int) size];
        byte[] input = new byte[BUFFER_SIZE];
        byte[] overflow = new byte[1];
        Inflater inflater = new Inflater(false);
        int inputLength = 0;
        int total = 0;
        try {
            while (!inflater.finished()) {
                if (inflater.needsInput()) {
                    inputLength = in.read(input);
                    if (inputLength == -1) {
                        throw new IllegalArgumentException("Truncated pack entry data");
                    }
                    if (inputLength == 0) {
                        int single = in.read();
                        if (single == -1) {
                            throw new IllegalArgumentException("Truncated pack entry data");
                        }
                        input[0] = (byte) single;
                        inputLength = 1;
                    }
                    inflater.setInput(input, 0, inputLength);
                }

                byte[] target;
                int offset;
                int length;
                if (total < content.length) {
                    target = content;
                    offset = total;
                    length = content.length - total;
                } else {
                    target = overflow;
                    offset = 0;
                    length = 1;
                }

                int produced = inflater.inflate(target, offset, length);
                if (produced > 0) {
                    if (total >= content.length) {
                        throw new IllegalArgumentException("Inflated size mismatch: expected "
                                + size + ", got more");
                    }
                    total += produced;
                } else if (inflater.needsDictionary()) {
                    throw new IllegalArgumentException("Corrupt zlib data in packfile: dictionary required");
                } else if (inflater.needsInput()) {
                    // Read another compressed chunk on the next iteration.
                } else if (!inflater.finished()) {
                    throw new IllegalArgumentException("Corrupt zlib data in packfile: no progress");
                }
            }

            if (total != content.length) {
                throw new IllegalArgumentException("Inflated size mismatch: expected "
                        + size + ", got " + total);
            }

            int remaining = inflater.getRemaining();
            if (remaining > 0) {
                in.unread(input, inputLength - remaining, remaining);
            }
            return content;
        } catch (DataFormatException e) {
            throw new IllegalArgumentException("Corrupt zlib data in packfile", e);
        } finally {
            inflater.end();
        }
    }

    private static int readUInt32(byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 24)
                | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
    }

    private static boolean readFully(InputStream in, byte[] buffer, int offset, int length)
            throws IOException {
        int total = 0;
        while (total < length) {
            int n = in.read(buffer, offset + total, length - total);
            if (n == -1) {
                return false;
            }
            if (n == 0) {
                int single = in.read();
                if (single == -1) {
                    return false;
                }
                buffer[offset + total] = (byte) single;
                n = 1;
            }
            total += n;
        }
        return true;
    }

    /**
     * SHA-1 over a stream while retaining the final 20 bytes. That lag is exactly what
     * lets the parser hash all pack bytes except the trailer even though zlib read-ahead
     * may already have pulled trailer bytes from the transport.
     */
    private static final class TrailingDigestInputStream extends FilterInputStream {

        private final MessageDigest digest;
        private final byte[] tail = new byte[HASH_TAIL_SIZE];
        private int tailLength;
        private byte[] finalized;

        private TrailingDigestInputStream(InputStream in) {
            super(in);
            this.digest = StreamingSha1Hasher.newDigest();
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b != -1) {
                consume((byte) b);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                consume(b, off, n);
            }
            return n;
        }

        private void consume(byte b) {
            int excess = tailLength + 1 - HASH_TAIL_SIZE;
            if (excess > 0) {
                digest.update(tail, 0, excess);
                System.arraycopy(tail, excess, tail, 0, tailLength - excess);
                tailLength -= excess;
            }
            tail[tailLength++] = b;
        }

        private void consume(byte[] b, int off, int len) {
            if (len >= HASH_TAIL_SIZE) {
                digest.update(tail, 0, tailLength);
                int bulk = len - HASH_TAIL_SIZE;
                if (bulk > 0) {
                    digest.update(b, off, bulk);
                }
                System.arraycopy(b, off + bulk, tail, 0, HASH_TAIL_SIZE);
                tailLength = HASH_TAIL_SIZE;
                return;
            }

            int excess = tailLength + len - HASH_TAIL_SIZE;
            if (excess > 0) {
                digest.update(tail, 0, excess);
                System.arraycopy(tail, excess, tail, 0, tailLength - excess);
                tailLength -= excess;
            }
            System.arraycopy(b, off, tail, tailLength, len);
            tailLength += len;
        }

        private byte[] digest() {
            if (finalized == null) {
                finalized = digest.digest();
            }
            return finalized;
        }
    }
}