package minigit.core;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.Sha1Hasher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Git delta decoding, OFS/REF base resolution, delta chains, and malformed-patch
 * rejection. Packs are assembled byte-for-byte so every offset and opcode is deterministic.
 */
class DeltaResolutionTest {

    @TempDir
    Path tempDir;

    @Test
    void appliesCopyAndInsertOpcodes() {
        byte[] base = bytes("hello world");
        byte[] target = bytes("hello brave world");

        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        writeVarint(delta, base.length);
        writeVarint(delta, target.length);
        // Copy six bytes at offset 0: opcode 0x90 carries only size-byte 0.
        delta.write(0x90);
        delta.write(6);
        // Insert the six literal bytes "brave ".
        delta.write(6);
        delta.writeBytes(bytes("brave "));
        // Copy five bytes at offset 6: opcode 0x91 carries offset-byte 0 and size-byte 0.
        delta.write(0x91);
        delta.write(6);
        delta.write(5);

        assertArrayEquals(target, DeltaDecoder.apply(base, delta.toByteArray()));
    }

    @Test
    void appliesMultiByteCopySizeFields() {
        byte[] base = new byte[1000];
        for (int i = 0; i < base.length; i++) {
            base[i] = (byte) (i * 17 + 3);
        }

        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        writeVarint(delta, base.length);
        writeVarint(delta, 300);
        // Copy 300 bytes at offset 256: both offset bytes and both size bytes follow.
        delta.write(0xB3);
        delta.write(0x00);
        delta.write(0x01);
        delta.write(0x2C);
        delta.write(0x01);

        byte[] expected = new byte[300];
        System.arraycopy(base, 256, expected, 0, expected.length);
        assertArrayEquals(expected, DeltaDecoder.apply(base, delta.toByteArray()));
    }

    @Test
    void copySizeZeroMeansSixtyFourKilobytes() {
        byte[] base = new byte[DeltaDecoder.MAX_COPY_SIZE];
        for (int i = 0; i < base.length; i++) {
            base[i] = (byte) (i * 31 + 7);
        }

        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        writeVarint(delta, base.length);
        writeVarint(delta, base.length);
        delta.write(0x80); // copy offset 0, implicit size 65536

        assertArrayEquals(base, DeltaDecoder.apply(base, delta.toByteArray()));
    }

    @Test
    void resolvesMultipleOfsDeltaChain() {
        GitObject base = blob("base text");
        String secondText = "base text plus second";
        String thirdText = "base text plus second plus third";

        PackBuilder pack = new PackBuilder();
        long baseOffset = pack.addFull(PackfileParser.OBJ_BLOB, base.getContent());
        long secondOffset = pack.addOfsDelta(baseOffset,
                insertOnly(base.getContent(), bytes(secondText)));
        pack.addOfsDelta(secondOffset, insertOnly(bytes(secondText), bytes(thirdText)));

        List<GitObject> decoded = PackfileParser.readPack(pack.finish());
        assertEquals(3, decoded.size());
        assertArrayEquals(base.getContent(), decoded.get(0).getContent());
        assertArrayEquals(bytes(secondText), decoded.get(1).getContent());
        assertArrayEquals(bytes(thirdText), decoded.get(2).getContent());
        assertEquals(blob(thirdText).getHash(), decoded.get(2).getHash());
        assertEquals(ObjectType.BLOB, decoded.get(2).getType());
    }

    @Test
    void resolvesRefDeltaAgainstEarlierPackObject() {
        GitObject base = blob("ref base contents");
        String targetText = "ref base contents with an addition";

        PackBuilder pack = new PackBuilder();
        pack.addFull(PackfileParser.OBJ_BLOB, base.getContent());
        pack.addRefDelta(base.getHash(), insertOnly(base.getContent(), bytes(targetText)));

        List<GitObject> decoded = PackfileParser.readPack(pack.finish());
        assertEquals(2, decoded.size());
        assertArrayEquals(bytes(targetText), decoded.get(1).getContent());
        assertEquals(blob(targetText).getHash(), decoded.get(1).getHash());
    }

    @Test
    void resolvesRefDeltaAgainstStoredObject() {
        GitObject base = blob("already stored base");
        String targetText = "already stored base plus new text";
        ObjectStore store = new ObjectStore(tempDir);
        store.store(base);

        PackBuilder pack = new PackBuilder();
        pack.addRefDelta(base.getHash(), insertOnly(base.getContent(), bytes(targetText)));

        List<GitObject> decoded = PackfileParser.readPack(pack.finish(), store);
        assertEquals(1, decoded.size());
        assertArrayEquals(bytes(targetText), decoded.get(0).getContent());
        assertEquals(blob(targetText).getHash(), decoded.get(0).getHash());
    }

    @Test
    void resolvesOfsDeltaWithMultiByteDistance() {
        byte[] base = new byte[8192];
        for (int i = 0; i < base.length; i++) {
            base[i] = (byte) (i * 31 + 7);
        }
        byte[] target = base.clone();
        target[target.length / 2] ^= 0x5A;

        PackBuilder pack = new PackBuilder();
        long baseOffset = pack.addFull(PackfileParser.OBJ_BLOB, base);
        long deltaOffset = pack.addOfsDelta(baseOffset, insertOnly(base, target));
        assertTrue(deltaOffset - baseOffset > 127,
                "test must exercise a multi-byte OFS distance");

        List<GitObject> decoded = PackfileParser.readPack(pack.finish());
        assertEquals(2, decoded.size());
        assertArrayEquals(target, decoded.get(1).getContent());
    }

    @Test
    void streamsAndStoresDeltaResults() throws Exception {
        GitObject base = blob("stored streaming base");
        String targetText = "stored streaming base with a changed tail";
        ObjectStore store = new ObjectStore(tempDir);
        store.store(base);

        PackBuilder pack = new PackBuilder();
        pack.addRefDelta(base.getHash(), insertOnly(base.getContent(), bytes(targetText)));

        GitObject expected = blob(targetText);
        PackfileParser.readPack(new java.io.ByteArrayInputStream(pack.finish()),
                store::store, store::retrieve);

        GitObject stored = store.retrieve(expected.getHash());
        assertEquals(expected, stored);
        assertArrayEquals(bytes(targetText), stored.getContent());
    }

    @Test
    void rejectsCopyOutsideBase() {
        byte[] base = bytes("abc");
        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        writeVarint(delta, base.length);
        writeVarint(delta, 3);
        delta.write(0x91); // copy offset 2, size 2
        delta.write(2);
        delta.write(2);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DeltaDecoder.apply(base, delta.toByteArray()));
        assertTrue(error.getMessage().contains("out of bounds"), error.getMessage());
    }

    @Test
    void rejectsTargetSizeMismatch() {
        byte[] base = bytes("abc");
        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        writeVarint(delta, base.length);
        writeVarint(delta, base.length + 1); // claims four bytes
        delta.write(3);
        delta.writeBytes(bytes("xyz")); // produces only three

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DeltaDecoder.apply(base, delta.toByteArray()));
        assertTrue(error.getMessage().contains("target size mismatch"), error.getMessage());
    }

    @Test
    void rejectsBaseSizeMismatch() {
        byte[] base = bytes("abc");
        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        writeVarint(delta, base.length + 1);
        writeVarint(delta, base.length);
        delta.write(3);
        delta.writeBytes(base);

        assertThrows(IllegalArgumentException.class,
                () -> DeltaDecoder.apply(base, delta.toByteArray()));
    }

    @Test
    void rejectsMissingRefDeltaBase() {
        PackBuilder pack = new PackBuilder();
        pack.addRefDelta("0000000000000000000000000000000000000000",
                insertOnly(bytes("missing"), bytes("missing target")));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> PackfileParser.readPack(pack.finish()));
        assertTrue(error.getMessage().contains("Missing REF_DELTA base"), error.getMessage());
    }

    @Test
    void rejectsOfsDeltaWithoutBase() {
        PackBuilder pack = new PackBuilder();
        pack.addOfsDelta(0, insertOnly(bytes("x"), bytes("target")));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> PackfileParser.readPack(pack.finish()));
        assertTrue(error.getMessage().contains("OFS_DELTA"), error.getMessage());
    }

    private static GitObject blob(String text) {
        return new GitObject(ObjectType.BLOB, bytes(text));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** Header + inserts only; valid for any target length and useful for OFS/REF tests. */
    private static byte[] insertOnly(byte[] base, byte[] target) {
        ByteArrayOutputStream delta = new ByteArrayOutputStream();
        writeVarint(delta, base.length);
        writeVarint(delta, target.length);
        int offset = 0;
        while (offset < target.length) {
            int length = Math.min(127, target.length - offset);
            delta.write(length);
            delta.write(target, offset, length);
            offset += length;
        }
        return delta.toByteArray();
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        do {
            int b = (int) (value & 0x7F);
            value >>>= 7;
            if (value != 0) {
                b |= 0x80;
            }
            out.write(b);
        } while (value != 0);
    }

    /** Builds a v2 pack while tracking the exact byte offset of every entry. */
    private static final class PackBuilder {

        private final ByteArrayOutputStream entries = new ByteArrayOutputStream();
        private int count;

        private long addFull(int typeCode, byte[] content) {
            long offset = currentOffset();
            PackfileParser.writeEntryHeader(entries, typeCode, content.length);
            deflate(entries, content);
            count++;
            return offset;
        }

        private long addOfsDelta(long baseOffset, byte[] delta) {
            long offset = currentOffset();
            if (baseOffset >= offset) {
                throw new IllegalArgumentException("OFS base must precede delta");
            }
            PackfileParser.writeEntryHeader(entries, PackfileParser.OBJ_OFS_DELTA, delta.length);
            writeOfsDistance(entries, offset - baseOffset);
            deflate(entries, delta);
            count++;
            return offset;
        }

        private long addRefDelta(String baseHash, byte[] delta) {
            long offset = currentOffset();
            PackfileParser.writeEntryHeader(entries, PackfileParser.OBJ_REF_DELTA, delta.length);
            entries.writeBytes(Sha1Hasher.hexToBytes(baseHash));
            deflate(entries, delta);
            count++;
            return offset;
        }

        private long currentOffset() {
            return 12L + entries.size();
        }

        private byte[] finish() {
            ByteArrayOutputStream pack = new ByteArrayOutputStream();
            pack.write('P');
            pack.write('A');
            pack.write('C');
            pack.write('K');
            writeUInt32(pack, 2);
            writeUInt32(pack, count);
            pack.writeBytes(entries.toByteArray());
            byte[] trailer = Sha1Hasher.hexToBytes(Sha1Hasher.hash(pack.toByteArray()));
            pack.writeBytes(trailer);
            return pack.toByteArray();
        }

        private static void writeUInt32(ByteArrayOutputStream out, int value) {
            out.write((value >>> 24) & 0xFF);
            out.write((value >>> 16) & 0xFF);
            out.write((value >>> 8) & 0xFF);
            out.write(value & 0xFF);
        }

        private static void writeOfsDistance(ByteArrayOutputStream out, long distance) {
            if (distance <= 0) {
                throw new IllegalArgumentException("OFS distance must be positive");
            }
            byte[] buffer = new byte[10];
            int pos = buffer.length;
            buffer[--pos] = (byte) (distance & 0x7F);
            while ((distance >>>= 7) != 0) {
                distance--;
                buffer[--pos] = (byte) (0x80 | (distance & 0x7F));
            }
            out.write(buffer, pos, buffer.length - pos);
        }

        private static void deflate(ByteArrayOutputStream out, byte[] content) {
            Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
            try {
                deflater.setInput(content);
                deflater.finish();
                byte[] buffer = new byte[8192];
                while (!deflater.finished()) {
                    int n = deflater.deflate(buffer);
                    if (n == 0 && !deflater.finished()) {
                        throw new IllegalStateException("Deflater made no progress");
                    }
                    if (n > 0) {
                        out.write(buffer, 0, n);
                    }
                }
            } finally {
                deflater.end();
            }
        }
    }
}
