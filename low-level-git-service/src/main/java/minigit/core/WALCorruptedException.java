package minigit.core;

import java.nio.file.Path;

/**
 * Raised when the write-ahead log is structurally corrupt in a way that cannot be safely
 * repaired. Recovery and checkpointing both refuse to continue rather than guessing at the
 * missing state: a skipped record could hide a COMMIT or lose an undo instruction.
 *
 * <p>Damage confined to the final record boundary (an unterminated tail, a partial token, or
 * trailing NUL padding) is not reported through this exception during startup recovery; that
 * tail is truncated and the valid prefix is replayed. This exception means the corruption is
 * in the durable middle of the log, where no safe truncation point exists.</p>
 *
 * <p>Extends {@link IllegalStateException} so callers that treated any malformed WAL as a
 * state error continue to work, while new callers can catch the precise type.</p>
 */
public class WALCorruptedException extends IllegalStateException {

    private final Path walPath;
    private final long lineNumber;
    private final String recordPreview;

    public WALCorruptedException(Path walPath, long lineNumber, String detail,
                                 String recordPreview) {
        super(buildMessage(walPath, lineNumber, detail, recordPreview));
        this.walPath = walPath;
        this.lineNumber = lineNumber;
        this.recordPreview = recordPreview == null ? "" : recordPreview;
    }

    /** @return WAL file that failed validation */
    public Path getWalPath() {
        return walPath;
    }

    /** @return 1-based physical line number, or 0 when no complete line is involved */
    public long getLineNumber() {
        return lineNumber;
    }

    /** @return a printable preview of the offending record, possibly empty */
    public String getRecordPreview() {
        return recordPreview;
    }

    private static String buildMessage(Path walPath, long lineNumber, String detail,
                                       String recordPreview) {
        StringBuilder message = new StringBuilder("Corrupt WAL at ").append(walPath);
        if (lineNumber > 0) {
            message.append(" (line ").append(lineNumber).append(')');
        }
        message.append(": ").append(detail);
        if (recordPreview != null && !recordPreview.isBlank()) {
            message.append(" [record: ").append(recordPreview).append(']');
        }
        return message.toString();
    }
}
