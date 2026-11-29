package com.example.store;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Append-only write-ahead log for {@link InMemoryKeyValueStore}.
 *
 * <h2>Format</h2>
 * <p>The log is newline-delimited JSON. Each line is a self-contained record:
 *</p>
 * <pre>{@code
 * {"op":"PUT","seq":12,"key":"alice","data":{"alice":[{...entry...}]}}
 * {"op":"DELETE","seq":13,"key":"alice","data":{"alice":[]}}
 * {"op":"RESOLVE","seq":14,"key":"alice","data":{"alice":[{...entry...}]}}
 * {"op":"CLEAR","seq":15}
 * }</pre>
 *
 * <p>The {@code data} object is a one-key {@code Map<K, List<Entry<V>>>} so the store can
 * reuse its existing Gson {@code Entry} adapter. Keeping the complete version list (rather
 * than only the newest value) is what lets recovery restore conflicts, vector clocks,
 * optimistic-lock versions, TTL metadata and weak-reference entries exactly.</p>
 *
 * <h2>Durability</h2>
 * <p>Every record is written with a single append and followed by
 * {@link FileChannel#force(boolean) force(false)} before {@link #append} returns. A process
 * crash can therefore lose only a record whose append had not completed; a partial final
 * line is ignored on replay because records are independently newline-delimited.</p>
 *
 * <h2>Partial tails</h2>
 * <p>{@link #readAll()} skips malformed lines and keeps all valid records. On open, a
 * missing trailing newline is repaired before any new record is appended, so a future
 * record can never be concatenated onto a truncated tail.</p>
 *
 * @author Java Assignments Team
 * @version 1.0
 */
public final class StoreWAL implements Closeable {

    private static final Logger LOGGER = Logger.getLogger(StoreWAL.class.getName());

    /** Logical operation recorded in a WAL line. */
    public enum Operation {
        /** Insert or replace a key's complete version list. */
        PUT,
        /** Remove a key. */
        DELETE,
        /** Replace a key's complete version list after conflict resolution. */
        RESOLVE,
        /** Remove every key. */
        CLEAR
    }

    /**
     * One JSON WAL line. Gson populates the fields; the accessors are intentionally small
     * and side-effect free so recovery code can validate a record before applying it.
     */
    public static final class Record {
        private String op;
        private long seq;
        private JsonElement key;
        private JsonObject data;

        /** Required by Gson. */
        public Record() {
        }

        public String getOp() {
            return op;
        }

        public long getSeq() {
            return seq;
        }

        public JsonElement getKey() {
            return key;
        }

        public JsonObject getData() {
            return data;
        }

        /** @return the parsed operation, or {@code null} for an unknown opcode */
        public Operation operation() {
            if (op == null) {
                return null;
            }
            try {
                return Operation.valueOf(op);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    private final Path path;
    /** Used to decode lines; parsing is insensitive to pretty-printing settings. */
    private final Gson gson;
    /** Framing Gson is deliberately compact; a caller's pretty-printing Gson is unsuitable. */
    private final Gson recordGson = new GsonBuilder().disableHtmlEscaping().create();
    private final FileChannel channel;
    private final boolean forceOnAppend;
    private final Object lock = new Object();
    private volatile boolean closed;

    /**
     * Opens (creating if necessary) a WAL and repairs a missing trailing newline.
     *
     * @param path       WAL file path
     * @param gson       Gson instance used to decode records (encoding is compact)
     * @throws IOException if the file cannot be opened or inspected
     */
    public StoreWAL(Path path, Gson gson) throws IOException {
        this(path, gson, true);
    }

    /**
     * String-path convenience overload.
     *
     * @param path WAL file path
     * @param gson Gson instance used to decode records (encoding is compact)
     * @throws IOException if the file cannot be opened or inspected
     */
    public StoreWAL(String path, Gson gson) throws IOException {
        this(Path.of(path), gson, true);
    }

    /**
     * String-path convenience overload with explicit fsync policy.
     *
     * @param path          WAL file path
     * @param gson          Gson instance used to decode records
     * @param forceOnAppend whether to force after every record
     * @throws IOException if the file cannot be opened or inspected
     */
    public StoreWAL(String path, Gson gson, boolean forceOnAppend) throws IOException {
        this(Path.of(path), gson, forceOnAppend);
    }

    /**
     * Opens a WAL with control over per-record fsync.
     *
     * @param path          WAL file path
     * @param gson          Gson instance used to decode records (encoding is compact)
     * @param forceOnAppend whether to call {@code force(false)} after every record
     * @throws IOException if the file cannot be opened or inspected
     */
    public StoreWAL(Path path, Gson gson, boolean forceOnAppend) throws IOException {
        this.path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        this.gson = Objects.requireNonNull(gson, "gson");
        this.forceOnAppend = forceOnAppend;
        Path parent = this.path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        // Windows rejects READ + APPEND on the same channel. We keep READ for tail repair
        // and seek to the end explicitly under the append lock instead of using APPEND.
        this.channel = FileChannel.open(this.path,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE);
        try {
            ensureTrailingNewline();
        } catch (IOException e) {
            this.channel.close();
            throw e;
        }
    }

    /** @return the normalized absolute path of this log */
    public Path getPath() {
        return path;
    }

    /** @return whether each record is forced to stable storage before returning */
    public boolean isForceOnAppend() {
        return forceOnAppend;
    }

    /**
     * Appends one framed record and (by default) forces it to the storage device.
     *
     * @param operation operation type
     * @param seq       store-assigned mutation sequence used to restore operation order
     * @param key       JSON representation of the key (may be {@code null} for CLEAR)
     * @param data      one-key map payload; {@code null} for CLEAR
     * @throws IOException if the append fails
     */
    public void append(Operation operation, long seq, JsonElement key, JsonElement data)
            throws IOException {
        Objects.requireNonNull(operation, "operation");
        JsonObject record = new JsonObject();
        record.addProperty("op", operation.name());
        record.addProperty("seq", seq);
        if (key != null) {
            record.add("key", key);
        }
        if (data != null) {
            record.add("data", data);
        }
        appendJson(recordGson.toJson(record));
    }

    /** Convenience wrapper for a {@link Operation#PUT} record. */
    public void appendPut(long seq, JsonElement key, JsonElement data) throws IOException {
        append(Operation.PUT, seq, key, data);
    }

    /** Convenience wrapper for a {@link Operation#DELETE} record. */
    public void appendDelete(long seq, JsonElement key, JsonElement data) throws IOException {
        append(Operation.DELETE, seq, key, data);
    }

    /** Convenience wrapper for a {@link Operation#RESOLVE} record. */
    public void appendResolve(long seq, JsonElement key, JsonElement data) throws IOException {
        append(Operation.RESOLVE, seq, key, data);
    }

    /** Convenience wrapper for a {@link Operation#CLEAR} record. */
    public void appendClear(long seq) throws IOException {
        append(Operation.CLEAR, seq, null, null);
    }

    /**
     * Reads every valid record. Malformed lines (including a truncated final line) are
     * skipped; valid records before and after them are retained.
     *
     * @return records in physical file order
     * @throws IOException if the file cannot be read
     */
    public List<Record> readAll() throws IOException {
        List<Record> records = new ArrayList<>();
        int lineNumber = 0;
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                final int currentLine = lineNumber;
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    Record record = gson.fromJson(trimmed, Record.class);
                    if (record == null || record.operation() == null) {
                        LOGGER.warning(() -> "Skipping malformed WAL record at line " + currentLine + " in " + path);
                        continue;
                    }
                    records.add(record);
                } catch (RuntimeException e) {
                    // A partial tail or interrupted write must never discard the valid prefix.
                    LOGGER.warning(() -> "Skipping malformed WAL record at line " + currentLine + " in " + path);
                }
            }
        }
        return records;
    }

    /**
     * Atomically resets the log to zero bytes and forces the truncation. Called only after
     * a full snapshot has been successfully written and moved into place.
     *
     * @throws IOException if the truncation fails
     */
    public void truncate() throws IOException {
        synchronized (lock) {
            ensureOpen();
            channel.truncate(0L);
            channel.position(0L);
            channel.force(true);
        }
    }

    /** @return current log size in bytes */
    public long size() throws IOException {
        synchronized (lock) {
            ensureOpen();
            return channel.size();
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            try {
                channel.close();
            } catch (IOException e) {
                LOGGER.warning(() -> "Failed to close WAL " + path + ": " + e.getMessage());
            }
        }
    }

    private void appendJson(String json) throws IOException {
        byte[] bytes = (json + '\n').getBytes(StandardCharsets.UTF_8);
        synchronized (lock) {
            ensureOpen();
            channel.position(channel.size());
            writeFully(ByteBuffer.wrap(bytes));
            if (forceOnAppend) {
                channel.force(false);
            }
        }
    }

    private void ensureTrailingNewline() throws IOException {
        long size = channel.size();
        if (size == 0L) {
            return;
        }
        ByteBuffer last = ByteBuffer.allocate(1);
        int read = channel.read(last, size - 1L);
        if (read == 1 && last.get(0) != (byte) '\n') {
            channel.position(size);
            writeFully(ByteBuffer.wrap(new byte[] {'\n'}));
            if (forceOnAppend) {
                channel.force(false);
            }
        }
    }

    private void writeFully(ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("WAL is closed: " + path);
        }
    }
}