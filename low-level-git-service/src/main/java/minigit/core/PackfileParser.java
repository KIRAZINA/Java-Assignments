package minigit.core;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.Sha1Hasher;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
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
 * <h2>The variable-length size encoding</h2>
 * <p>Git packs sizes into as few bytes as possible. The first byte carries the object type in
 * bits 6-4 and the lowest 4 size bits in bits 3-0; bit 7 marks "more bytes follow". Each
 * continuation byte contributes the NEXT 7 size bits (little-endian order). A 100-byte blob
 * therefore needs just two bytes of header.</p>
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
     *
     * @param objects objects to pack (order preserved)
     * @return packfile bytes
     */
    public static byte[] writePack(List<GitObject> objects) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(MAGIC);
        writeUInt32(out, VERSION);
        writeUInt32(out, objects.size());

        for (GitObject obj : objects) {
            byte[] content = obj.getContent();
            writeEntryHeader(out, typeToCode(obj.getType()), content.length);

            // zlib-compress the raw content (default Deflater = zlib-wrapped, same as Git).
            Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
            try {
                deflater.setInput(content);
                deflater.finish();
                byte[] buf = new byte[8192];
                while (!deflater.finished()) {
                    int n = deflater.deflate(buf);
                    out.writeBytes(java.util.Arrays.copyOfRange(buf, 0, n));
                }
            } finally {
                deflater.end();
            }
        }

        // Trailer: SHA-1 over everything written so far.
        String checksum = Sha1Hasher.hash(out.toByteArray());
        out.writeBytes(Sha1Hasher.hexToBytes(checksum));
        return out.toByteArray();
    }

    /** Writes the variable-length type+size entry header.
     *  First byte layout: [cont(1)][type(3)][low-4-size-bits]; continuation bytes carry the
     *  next 7 size bits each, least-significant group first (little-endian bit groups). */
    static void writeEntryHeader(ByteArrayOutputStream out, int typeCode, long size) {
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
        if (pack[0] != 'P' || pack[1] != 'A' || pack[2] != 'C' || pack[3] != 'K') {
            throw new IllegalArgumentException("Bad packfile magic");
        }
        int version = readUInt32(pack, 4);
        if (version != VERSION) {
            throw new IllegalArgumentException("Unsupported pack version: " + version);
        }

        // Verify the trailing SHA-1 over all preceding bytes.
        byte[] expected = Sha1Hasher.hexToBytes(
                Sha1Hasher.hash(java.util.Arrays.copyOfRange(pack, 0, pack.length - TRAILER_SIZE)));
        byte[] actual = java.util.Arrays.copyOfRange(pack, pack.length - TRAILER_SIZE, pack.length);
        if (!java.util.Arrays.equals(expected, actual)) {
            throw new IllegalArgumentException("Packfile checksum mismatch");
        }

        int count = readUInt32(pack, 8);
        List<GitObject> result = new ArrayList<>(count);

        int pos = 12;
        for (int i = 0; i < count; i++) {
            EntryHeader header = readEntryHeader(pack, pos);
            pos = header.nextOffset();

            if (header.typeCode() == 6 || header.typeCode() == 7) {
                throw new IllegalArgumentException(
                        "Delta objects (OFS/REF) are not supported by this packfile reader");
            }

            ObjectType type = codeToType(header.typeCode());
            InflatedEntry entry = inflateEntry(pack, pos, header.size());
            result.add(new GitObject(type, entry.content()));
            pos += entry.consumedBytes();
        }

        if (result.size() != count) {
            throw new IllegalArgumentException("Packfile truncated: expected "
                    + count + " objects, decoded " + result.size());
        }
        return result;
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
        }
        return new EntryHeader(typeCode, size, pos);
    }

    /** Inflated entry payload plus how many compressed bytes it consumed. */
    record InflatedEntry(byte[] content, int consumedBytes) {
    }

    /**
     * Inflates exactly {@code size} uncompressed bytes starting at {@code offset} and reports
     * the number of compressed bytes consumed (via the Inflater's remaining-input counter) so
     * the caller can locate the next pack entry.
     */
    private static InflatedEntry inflateEntry(byte[] data, int offset, long size) {
        Inflater inflater = new Inflater(false);
        try {
            inflater.setInput(data, offset, data.length - offset);
            byte[] out = new byte[(int) size];
            int total = 0;
            while (total < out.length && !inflater.finished()) {
                int n = inflater.inflate(out, total, out.length - total);
                if (n == 0 && inflater.needsInput()) {
                    throw new IllegalArgumentException("Truncated pack entry data");
                }
                total += n;
            }
            if (total != out.length) {
                throw new IllegalArgumentException("Inflated size mismatch: expected "
                        + size + ", got " + total);
            }
            return new InflatedEntry(out, (data.length - offset) - inflater.getRemaining());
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
}
