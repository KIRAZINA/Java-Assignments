package minigit.core;

import minigit.util.PathUtils;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Strict parser for the append-only transaction log.
 *
 * <p>The grammar is deliberately small and line-oriented. A record is complete only after its
 * terminating newline has been observed:</p>
 *
 * <pre>
 * BEGIN        &lt;txid&gt;
 * WRITE_OBJECT &lt;txid&gt; &lt;object-hash&gt;
 * UPDATE_REF   &lt;txid&gt; &lt;ref&gt; &lt;old-hash|-&gt; &lt;new-hash&gt;
 * COMMIT       &lt;txid&gt;
 * ABORT        &lt;txid&gt;
 * </pre>
 *
 * <h2>Tail repair versus fatal corruption</h2>
 * <p>A crash can leave an unterminated final line, a partially written token, or NUL bytes
 * used as preallocation padding. Those bytes never form a durable record, so startup recovery
 * may discard everything from the first byte of the damaged final record. The valid prefix is
 * preserved byte-for-byte and the file is truncated and forced before rollback continues.</p>
 *
 * <p>An invalid record that is followed by another non-blank record is different: truncating
 * it would discard durable history, and skipping it could hide a COMMIT or an undo. The parser
 * therefore throws {@link WALCorruptedException} for any structural problem in the middle of
 * the log. Checkpoints use {@code repairTail=false} and refuse even a repairable tail, leaving
 * the file untouched so the next recovery can perform the repair.</p>
 */
final class WalParser {

    private WalParser() {
    }

    /** Record shapes and their exact whitespace-separated field counts. */
    enum Command {
        BEGIN(2),
        WRITE_OBJECT(3),
        UPDATE_REF(5),
        COMMIT(2),
        ABORT(2);

        final int arity;

        Command(int arity) {
            this.arity = arity;
        }

        static Command fromToken(String token) {
            return switch (token) {
                case "BEGIN" -> BEGIN;
                case "WRITE_OBJECT" -> WRITE_OBJECT;
                case "UPDATE_REF" -> UPDATE_REF;
                case "COMMIT" -> COMMIT;
                case "ABORT" -> ABORT;
                default -> null;
            };
        }
    }

    /** An operation that may have to be undone if its transaction never commits. */
    record Record(Command command, String txid, List<String> args,
                  long lineNumber, long byteOffset) {
        Record {
            args = List.copyOf(args);
        }
    }

    /** Parsed state of one transaction, including records needed for rollback. */
    static final class TransactionState {
        private final String txid;
        private final long beginLine;
        private final List<Record> rollbackRecords = new ArrayList<>();
        private boolean open = true;
        private boolean committed;
        private boolean aborted;

        TransactionState(String txid, long beginLine) {
            this.txid = txid;
            this.beginLine = beginLine;
        }

        String txid() {
            return txid;
        }

        long beginLine() {
            return beginLine;
        }

        boolean open() {
            return open;
        }

        boolean committed() {
            return committed;
        }

        boolean aborted() {
            return aborted;
        }

        List<Record> rollbackRecords() {
            return rollbackRecords;
        }
    }

    /** Description of a discarded final record, for diagnostics and metadata. */
    record TailCorruption(long byteOffset, long discardedBytes, long lineNumber, String reason) {
    }

    /** Immutable result of a successful parse (which may have repaired the tail). */
    record ParsedWal(long originalBytes, long validBytes, long validRecords,
                     Map<String, TransactionState> transactions,
                     TailCorruption tailCorruption) {

        ParsedWal {
            transactions = Collections.unmodifiableMap(new LinkedHashMap<>(transactions));
        }

        boolean hasTailCorruption() {
            return tailCorruption != null;
        }

        List<TransactionState> pendingTransactions() {
            List<TransactionState> pending = new ArrayList<>();
            for (TransactionState state : transactions.values()) {
                if (!state.committed()) {
                    pending.add(state);
                }
            }
            return pending;
        }

        Set<String> retainedTransactionIds() {
            Set<String> retained = new LinkedHashSet<>();
            for (TransactionState state : transactions.values()) {
                if (!state.committed()) {
                    retained.add(state.txid());
                }
            }
            return retained;
        }

        int committedTransactions() {
            int count = 0;
            for (TransactionState state : transactions.values()) {
                if (state.committed()) {
                    count++;
                }
            }
            return count;
        }
    }

    /**
     * Parses the complete prefix of a WAL and, when requested, truncates a damaged tail.
     *
     * @param walPath     log to inspect
     * @param repairTail  true for startup recovery; false for checkpoint preflight
     * @return parsed transactions and, if repaired, details of the discarded tail
     * @throws WALCorruptedException if a structural error is not confined to the final record
     * @throws WALStorageException   if the file cannot be read, truncated, or forced
     */
    static ParsedWal parse(Path walPath, boolean repairTail) {
        byte[] data;
        try {
            data = Files.readAllBytes(walPath);
        } catch (IOException e) {
            throw new WALStorageException("Failed to read WAL " + walPath, e);
        }
        if (data.length == 0) {
            return new ParsedWal(0, 0, 0, Map.of(), null);
        }

        // NUL bytes are legal UTF-8 but never legal in a record. They are common EOF padding
        // after a preallocated write; exclude them from line splitting first.
        int eof = data.length;
        int trailingNuls = 0;
        while (eof > 0 && data[eof - 1] == 0) {
            eof--;
            trailingNuls++;
        }

        int lastNewline = lastIndexOf(data, (byte) '\n', eof);
        int completeEnd = lastNewline + 1;
        int partialBytes = eof - completeEnd;

        int tailStart = completeEnd;
        String tailReason = null;
        if (tailStart < data.length) {
            if (partialBytes > 0) {
                tailReason = "unterminated final record (" + partialBytes + " non-terminated byte(s))";
                if (trailingNuls > 0) {
                    tailReason += " followed by " + trailingNuls + " NUL byte(s)";
                }
            } else {
                tailReason = "trailing NUL padding (" + trailingNuls + " byte(s))";
            }
        }

        Map<String, TransactionState> states = new LinkedHashMap<>();
        long validRecords = 0;
        long lineNumber = 0;
        long invalidFinalLine = 0;
        boolean tailDueToInvalidFinalLine = false;
        int lineStart = 0;

        while (lineStart < completeEnd) {
            int newline = indexOf(data, (byte) '\n', lineStart, completeEnd);
            if (newline < 0) {
                break; // completeEnd is derived from a newline, so this is defensive only
            }
            lineNumber++;
            int lineEnd = newline;
            if (lineEnd > lineStart && data[lineEnd - 1] == '\r') {
                lineEnd--;
            }

            String raw;
            try {
                raw = decodeLine(data, lineStart, lineEnd - lineStart);
            } catch (LineError e) {
                if (!hasNonBlankAfter(data, newline + 1, completeEnd)) {
                    tailStart = lineStart;
                    tailReason = "invalid final record at line " + lineNumber + ": " + e.getMessage();
                    invalidFinalLine = lineNumber;
                    tailDueToInvalidFinalLine = true;
                    break;
                }
                throw new WALCorruptedException(walPath, lineNumber, e.getMessage(),
                        preview(data, lineStart, lineEnd - lineStart));
            }

            String trimmed = raw.trim();
            if (!trimmed.isEmpty()) {
                try {
                    applyRecord(trimmed, lineNumber, lineStart, states);
                    validRecords++;
                } catch (LineError e) {
                    if (!hasNonBlankAfter(data, newline + 1, completeEnd)) {
                        tailStart = lineStart;
                        tailReason = "invalid final record at line " + lineNumber + ": " + e.getMessage();
                        invalidFinalLine = lineNumber;
                        tailDueToInvalidFinalLine = true;
                        break;
                    }
                    throw new WALCorruptedException(walPath, lineNumber, e.getMessage(),
                            preview(data, lineStart, lineEnd - lineStart));
                }
            }
            lineStart = newline + 1;
        }

        boolean tailPresent = tailStart < data.length;
        if (tailPresent) {
            if (tailReason == null) {
                // Defensive fallback; all tail paths set a reason.
                tailReason = "corrupt final record";
            }
            long tailLine = tailDueToInvalidFinalLine ? invalidFinalLine : lineNumber + 1;
            if (!repairTail) {
                throw new WALCorruptedException(walPath, tailLine,
                        "checkpoint refused because the log ends with a partial record: " + tailReason,
                        preview(data, tailStart, data.length - tailStart));
            }
            truncateTail(walPath, tailStart);
        }

        long validBytes = tailPresent ? tailStart : data.length;
        TailCorruption tail = tailPresent
                ? new TailCorruption(validBytes, data.length - validBytes,
                        tailDueToInvalidFinalLine ? invalidFinalLine : lineNumber + 1,
                        tailReason)
                : null;
        return new ParsedWal(data.length, validBytes, validRecords, states, tail);
    }

    private static void applyRecord(String line, long lineNumber, long byteOffset,
                                    Map<String, TransactionState> states) throws LineError {
        String[] parts = line.split("\\s+");
        Command command = Command.fromToken(parts[0]);
        if (command == null) {
            throw new LineError("unknown command '" + parts[0] + "'");
        }
        if (parts.length != command.arity) {
            throw new LineError(command.name() + " expects " + command.arity
                    + " fields, got " + parts.length);
        }

        String txid = parts[1];
        validateTxid(txid);
        TransactionState state = states.get(txid);

        switch (command) {
            case BEGIN -> {
                if (state != null) {
                    throw new LineError("duplicate BEGIN for transaction " + txid);
                }
                states.put(txid, new TransactionState(txid, lineNumber));
            }
            case WRITE_OBJECT -> {
                requireOpen(state, txid, command);
                validateHash(parts[2], "object hash");
                state.rollbackRecords().add(new Record(command, txid,
                        List.of(parts[2]), lineNumber, byteOffset));
            }
            case UPDATE_REF -> {
                requireOpen(state, txid, command);
                validateRefName(parts[2]);
                validateOldHash(parts[3]);
                validateHash(parts[4], "new ref target");
                state.rollbackRecords().add(new Record(command, txid,
                        List.of(parts[2], parts[3], parts[4]), lineNumber, byteOffset));
            }
            case COMMIT -> {
                requireOpen(state, txid, command);
                state.open = false;
                state.committed = true;
                state.rollbackRecords().clear();
            }
            case ABORT -> {
                requireOpen(state, txid, command);
                state.open = false;
                state.aborted = true;
            }
        }
    }

    private static void requireOpen(TransactionState state, String txid, Command command)
            throws LineError {
        if (state == null) {
            throw new LineError(command.name() + " for unknown transaction " + txid);
        }
        if (!state.open()) {
            throw new LineError(command.name() + " for closed transaction " + txid);
        }
    }

    private static void validateTxid(String txid) throws LineError {
        if (txid.isEmpty() || txid.length() > 128) {
            throw new LineError("invalid transaction id length");
        }
    }

    private static void validateRefName(String refName) throws LineError {
        if (!PathUtils.isValidRefName(refName)) {
            throw new LineError("invalid ref name '" + refName + "'");
        }
    }

    private static void validateOldHash(String hash) throws LineError {
        if (!"-".equals(hash) && !isHash(hash)) {
            throw new LineError("invalid old ref target '" + hash
                    + "' (expected 40 hex characters or '-')");
        }
    }

    private static void validateHash(String hash, String description) throws LineError {
        if (!isHash(hash)) {
            throw new LineError("invalid " + description + " '" + hash
                    + "' (expected 40 hex characters)");
        }
    }

    private static boolean isHash(String value) {
        if (value.length() != 40) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private static String decodeLine(byte[] data, int offset, int length) throws LineError {
        for (int i = offset; i < offset + length; i++) {
            if (data[i] == 0) {
                throw new LineError("NUL byte in record");
            }
        }

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String decoded;
        try {
            decoded = decoder.decode(ByteBuffer.wrap(data, offset, length)).toString();
        } catch (CharacterCodingException e) {
            throw new LineError("invalid UTF-8");
        }

        for (int i = 0; i < decoded.length(); i++) {
            char c = decoded.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) {
                throw new LineError("control character U+"
                        + String.format("%04X", (int) c) + " in record");
            }
        }
        return decoded;
    }

    private static String preview(byte[] data, int offset, int length) {
        if (length <= 0) {
            return "";
        }
        int limit = Math.min(length, 120);
        StringBuilder preview = new StringBuilder(limit);
        for (int i = 0; i < limit; i++) {
            int b = data[offset + i] & 0xff;
            if (b >= 0x20 && b < 0x7f) {
                preview.append((char) b);
            } else if (b == '\t') {
                preview.append(' ');
            } else {
                preview.append('.');
            }
        }
        if (length > limit) {
            preview.append("...");
        }
        return preview.toString();
    }

    private static boolean hasNonBlankAfter(byte[] data, int from, int to) {
        for (int i = from; i < to; i++) {
            byte b = data[i];
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return true;
            }
        }
        return false;
    }

    private static int indexOf(byte[] data, byte needle, int from, int to) {
        for (int i = from; i < to; i++) {
            if (data[i] == needle) {
                return i;
            }
        }
        return -1;
    }

    private static int lastIndexOf(byte[] data, byte needle, int to) {
        for (int i = to - 1; i >= 0; i--) {
            if (data[i] == needle) {
                return i;
            }
        }
        return -1;
    }

    private static void truncateTail(Path walPath, long offset) {
        try (FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE)) {
            if (channel.size() < offset) {
                throw new IOException("WAL shrank while it was being parsed");
            }
            channel.truncate(offset);
            channel.force(true);
        } catch (IOException e) {
            throw new WALStorageException("Failed to truncate corrupt WAL tail in " + walPath, e);
        }
    }

    /** Internal parse failure tied to a line; converted to a tail repair or fatal exception. */
    private static final class LineError extends Exception {
        LineError(String message) {
            super(message);
        }
    }
}
