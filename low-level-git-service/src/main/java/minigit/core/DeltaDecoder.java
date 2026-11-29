package minigit.core;

import java.io.ByteArrayOutputStream;

/**
 * Decoder for Git's binary delta format, used by {@code OBJ_OFS_DELTA} and
 * {@code OBJ_REF_DELTA} pack entries.
 *
 * <p>A delta starts with two base-128 varints: the expected size of the base
 * object and the size of the reconstructed target. The instruction stream then
 * alternates between two opcode forms:</p>
 * <ul>
 *   <li><b>Copy</b> ({@code 1xxxxxxx}): copy a range from the base. Bits 0-3
 *       select which offset bytes follow and bits 4-6 select which size bytes
 *       follow. A decoded size of zero means 65536 bytes, matching Git.</li>
 *   <li><b>Insert</b> ({@code 0xxxxxxx}): the low seven bits are the number of
 *       literal bytes that follow. Zero is not a valid insert length.</li>
 * </ul>
 *
 * <p>The decoder is deliberately strict: source-size mismatches, copy ranges
 * outside the base, target-size overruns, truncated instructions, and trailing
 * instruction bytes are all rejected with {@link IllegalArgumentException}.</p>
 */
public final class DeltaDecoder {

    /** Maximum number of bytes a copy instruction can request when its size is encoded as zero. */
    public static final int MAX_COPY_SIZE = 0x10000;

    private DeltaDecoder() {
    }

    /**
     * Applies {@code delta} to {@code base} and returns the reconstructed target bytes.
     * The returned array is a fresh copy owned by the caller.
     *
     * @param base  fully inflated base object content
     * @param delta fully inflated delta instruction stream
     * @return reconstructed target content
     * @throws IllegalArgumentException if the delta is malformed or does not describe
     *                                  exactly the declared target size
     */
    public static byte[] apply(byte[] base, byte[] delta) {
        if (base == null || delta == null) {
            throw new IllegalArgumentException("Delta base and instructions must not be null");
        }

        int[] position = {0};
        long baseSize = readVarint(delta, position, "base size");
        long targetSize = readVarint(delta, position, "target size");

        if (baseSize < 0 || targetSize < 0) {
            throw new IllegalArgumentException("Delta size overflow");
        }
        if (baseSize != base.length) {
            throw new IllegalArgumentException("Delta base size mismatch: expected "
                    + baseSize + ", actual " + base.length);
        }
        if (targetSize > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Delta target too large: " + targetSize);
        }

        int initialCapacity = (int) Math.min(targetSize, PackfileParser.BUFFER_SIZE);
        ByteArrayOutputStream target = new ByteArrayOutputStream(initialCapacity);

        while (position[0] < delta.length) {
            int opcode = delta[position[0]++] & 0xFF;
            if ((opcode & 0x80) != 0) {
                applyCopy(base, delta, position, opcode, target, targetSize);
            } else {
                applyInsert(delta, position, opcode, target, targetSize);
            }
        }

        if (target.size() != targetSize) {
            throw new IllegalArgumentException("Delta target size mismatch: expected "
                    + targetSize + ", produced " + target.size());
        }
        return target.toByteArray();
    }

    private static void applyCopy(byte[] base, byte[] delta, int[] position, int opcode,
                                  ByteArrayOutputStream target, long targetSize) {
        long offset = 0;
        int shift = 0;
        for (int i = 0; i < 4; i++) {
            if ((opcode & (1 << i)) != 0) {
                offset |= (long) readInstructionByte(delta, position, "copy offset") << shift;
            }
            shift += 8;
        }

        long size = 0;
        shift = 0;
        for (int i = 0; i < 3; i++) {
            if ((opcode & (1 << (4 + i))) != 0) {
                size |= (long) readInstructionByte(delta, position, "copy size") << shift;
            }
            shift += 8;
        }
        if (size == 0) {
            size = MAX_COPY_SIZE;
        }

        if (offset > base.length || size > base.length - offset) {
            throw new IllegalArgumentException("Delta copy out of bounds: offset "
                    + offset + ", size " + size + ", base " + base.length);
        }
        if (size > targetSize - target.size()) {
            throw new IllegalArgumentException("Delta copy exceeds target size: " + targetSize);
        }
        target.write(base, (int) offset, (int) size);
    }

    private static void applyInsert(byte[] delta, int[] position, int opcode,
                                    ByteArrayOutputStream target, long targetSize) {
        int length = opcode & 0x7F;
        if (length == 0) {
            throw new IllegalArgumentException("Invalid delta insert opcode: zero length");
        }
        if (length > delta.length - position[0]) {
            throw new IllegalArgumentException("Truncated delta insert: expected "
                    + length + " bytes, only " + (delta.length - position[0]) + " available");
        }
        if (length > targetSize - target.size()) {
            throw new IllegalArgumentException("Delta insert exceeds target size: " + targetSize);
        }
        target.write(delta, position[0], length);
        position[0] += length;
    }

    private static int readInstructionByte(byte[] delta, int[] position, String field) {
        if (position[0] >= delta.length) {
            throw new IllegalArgumentException("Truncated delta " + field);
        }
        return delta[position[0]++] & 0xFF;
    }

    private static long readVarint(byte[] delta, int[] position, String field) {
        long value = 0;
        int shift = 0;
        while (true) {
            if (position[0] >= delta.length) {
                throw new IllegalArgumentException("Truncated delta " + field);
            }
            int b = delta[position[0]++] & 0xFF;
            if (shift >= 63) {
                if (shift > 63 || (b & 0x7E) != 0) {
                    throw new IllegalArgumentException("Delta " + field + " overflow");
                }
            }
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
            shift += 7;
            if (shift > 63) {
                throw new IllegalArgumentException("Delta " + field + " overflow");
            }
        }
    }
}
