package minigit.util;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * pkt-line framing — the wire format of the Git smart HTTP protocol.
 *
 * <p>Every logical line in {@code info/refs}, {@code git-upload-pack} and
 * {@code git-receive-pack} traffic is prefixed with a 4-character lowercase-hex length. The
 * length counts <em>itself</em>, so a payload of 5 bytes is framed as {@code "0009"} followed by
 * those 5 bytes. Two special frames exist:</p>
 * <ul>
 *   <li><b>flush-pkt</b> {@code "0000"} — end-of-section marker,</li>
 *   <li><b>delim-pkt</b> {@code "0001"} — section separator (protocol v2 only).</li>
 * </ul>
 *
 * <p>Example advertisement from a server:</p>
 * <pre>
 * 001e# service=git-upload-pack\n0000000e{40-hex} HEAD\n0000...
 * </pre>
 */
public final class PktLine {

    private PktLine() {
    }

    /**
     * Frames one payload string (a trailing '\n' is NOT added automatically).
     *
     * @param payload raw payload bytes
     * @return 4-byte hex length prefix + payload
     */
    public static byte[] encode(byte[] payload) {
        int total = payload.length + 4;
        String prefix = String.format("%04x", total);
        byte[] out = new byte[total];
        System.arraycopy(prefix.getBytes(StandardCharsets.US_ASCII), 0, out, 0, 4);
        System.arraycopy(payload, 0, out, 4, payload.length);
        return out;
    }

    /** Convenience overload for UTF-8 payloads. */
    public static byte[] encode(String payload) {
        return encode(payload.getBytes(StandardCharsets.UTF_8));
    }

    /** flush-pkt: {@code 0000}. */
    public static byte[] flush() {
        return "0000".getBytes(StandardCharsets.US_ASCII);
    }

    /** Longest diagnostic text carried inside one ERR pkt-line. */
    public static final int MAX_ERROR_MESSAGE_LENGTH = 512;

    /**
     * Builds the Git smart-protocol error packet: {@code ERR <message>\n}.
     *
     * <p>Git clients turn this packet into {@code fatal: remote error: <message>}.
     * Messages are flattened to one printable line and capped so a stack trace or an
     * oversized internal detail cannot break the pkt-line framing or leak internals.</p>
     *
     * @param message human-readable failure reason (may be null)
     * @return encoded ERR pkt-line
     */
    public static byte[] error(String message) {
        return encode("ERR " + sanitizeErrorMessage(message) + "\n");
    }

    /**
     * Sanitizes a server-side diagnostic for display by a native Git client.
     *
     * <p>The result is a single line with no NUL/control characters, no leading Java
     * exception class name, and no stack-trace frames. Actionable causes such as lock
     * timeouts or corrupt payloads survive; raw internals do not.</p>
     *
     * @param message raw exception message or diagnostic
     * @return safe, non-empty single-line message
     */
    public static String sanitizeErrorMessage(String message) {
        if (message == null || message.isBlank()) {
            return "internal protocol error";
        }

        StringBuilder useful = new StringBuilder();
        for (String line : message.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("at ") || trimmed.startsWith("... ")) {
                continue; // stack-trace frame
            }
            if (useful.length() > 0) {
                useful.append(' ');
            }
            useful.append(trimmed);
        }

        String clean = useful.toString()
                .replaceAll("\\p{Cntrl}", " ")
                .replaceAll("\\s+", " ")
                .trim();
        // Remove the Java class names that Throwable.toString() and stack traces add,
        // including the ones after "Caused by:"/"Suppressed:".
        clean = clean.replaceAll(
                "(?i)(Caused by|Suppressed):\\s*(?:[A-Za-z_$][\\w$]*\\.)*"
                        + "[A-Za-z_$][\\w$]*(?:Exception|Error):\\s*",
                "$1: ");
        clean = clean.replaceFirst(
                "^(?:[A-Za-z_$][\\w$]*\\.)*[A-Za-z_$][\\w$]*(?:Exception|Error):\\s*",
                "");
        if (clean.regionMatches(true, 0, "ERR ", 0, 4)) {
            clean = clean.substring(4).trim();
        }
        if (clean.isEmpty()) {
            return "internal protocol error";
        }
        if (clean.length() > MAX_ERROR_MESSAGE_LENGTH) {
            clean = clean.substring(0, MAX_ERROR_MESSAGE_LENGTH - 3) + "...";
        }
        return clean;
    }

    // ==================== Decoding ====================

    /**
     * Decoded result of scanning a pkt-line stream.
     *
     * @param lines  payloads in order (without length prefixes)
     * @param packOffset index into the source array just past the terminating flush-pkt,
     *                   or -1 if no flush-pkt was seen (payload continues to EOF)
     */
    public record PktLines(List<String> lines, int packOffset) {
    }

    /**
     * Scans pkt-lines from {@code data[offset..]} until a flush-pkt or end of input.
     *
     * @param data   raw bytes
     * @param offset start offset
     * @return decoded payloads plus the offset where non-pkt data begins
     */
    public static PktLines decode(byte[] data, int offset) {
        List<String> lines = new ArrayList<>();
        int pos = offset;
        while (pos + 4 <= data.length) {
            String lenHex = new String(data, pos, 4, StandardCharsets.US_ASCII);
            int len;
            try {
                len = Integer.parseInt(lenHex, 16);
            } catch (NumberFormatException e) {
                break; // not pkt-line data anymore
            }
            if (len == 0) {                 // flush-pkt
                return new PktLines(lines, pos + 4);
            }
            if (len == 1 || len < 4 || pos + len > data.length) {
                break;                      // delim-pkt / malformed / truncated
            }
            lines.add(new String(data, pos + 4, len - 4, StandardCharsets.UTF_8));
            pos += len;
        }
        return new PktLines(lines, -1);
    }

    /** Maximum legal Git pkt-line length, including the 4-byte prefix. */
    public static final int MAX_PACKET_LENGTH = 65520;

    /** One pkt-line frame; {@code length == 0} is a flush-pkt and {@code payload} is null. */
    public record Packet(int length, String payload) {
    }

    /**
     * Reads one pkt-line frame without reading ahead into whatever follows it.
     * This is important for receive-pack, where the raw packfile starts immediately
     * after the flush-pkt: any buffered read-ahead would consume pack bytes.
     *
     * @param in source stream
     * @return packet, or null at EOF
     * @throws IOException if the frame is truncated or malformed
     */
    public static Packet readPacket(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 == -1) {
            return null;
        }
        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        if (b1 == -1 || b2 == -1 || b3 == -1) {
            throw new EOFException("Truncated pkt-line length");
        }
        int length = hexValue(b0, b1, b2, b3);
        if (length == 0) {
            return new Packet(0, null);
        }
        if (length == 1 || length == 2) {
            return new Packet(length, null);
        }
        if (length < 4 || length > MAX_PACKET_LENGTH) {
            throw new IOException("Invalid pkt-line length: " + length);
        }
        byte[] payload = new byte[length - 4];
        int offset = 0;
        while (offset < payload.length) {
            int n = in.read(payload, offset, payload.length - offset);
            if (n == -1) {
                throw new EOFException("Truncated pkt-line payload");
            }
            offset += n;
        }
        return new Packet(length, new String(payload, StandardCharsets.UTF_8));
    }

    private static int hexValue(int b0, int b1, int b2, int b3) throws IOException {
        int value = 0;
        for (int b : new int[]{b0, b1, b2, b3}) {
            int digit = Character.digit((char) b, 16);
            if (digit < 0) {
                throw new IOException("Invalid pkt-line length prefix");
            }
            value = (value << 4) | digit;
        }
        return value;
    }

    /**
     * Reads pkt-lines from a stream until the flush-pkt, leaving the stream positioned
     * exactly after the flush. Control packets other than flush are ignored.
     */
    public static List<String> decodeUntilFlush(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        while (true) {
            Packet packet = readPacket(in);
            if (packet == null || packet.length() == 0) {
                return lines;
            }
            if (packet.payload() != null) {
                lines.add(packet.payload());
            }
        }
    }

    /**
     * Reads pkt-lines until a {@code done} payload or EOF. Used by upload-pack, whose
     * request continues past the want-list flush with the client's done packet.
     */
    public static List<String> decodeUntilDone(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        while (true) {
            Packet packet = readPacket(in);
            if (packet == null) {
                return lines;
            }
            if (packet.payload() == null) {
                continue;
            }
            String payload = packet.payload();
            lines.add(payload);
            if (payload.trim().equals("done")) {
                return lines;
            }
        }
    }

    /** Splits a command/want payload at the NUL capability separator, if present. */
    public static String stripCapabilities(String line) {
        int nul = line.indexOf('\0');
        return nul >= 0 ? line.substring(0, nul) : line;
    }

    /** Small helper used by handlers to assemble multi-line bodies. */
    public static byte[] concat(byte[]... parts) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (byte[] p : parts) {
                out.write(p);
            }
            return out.toByteArray();
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }
}