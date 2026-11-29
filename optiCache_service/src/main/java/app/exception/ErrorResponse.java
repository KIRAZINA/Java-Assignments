package app.exception;

import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.Objects;

/**
 * Immutable, client-facing error body returned by {@link GlobalExceptionHandler}.
 *
 * <p>The same shape is used for every mapped error so clients can rely on one
 * contract. Messages are deliberately safe for end users: internal exception
 * details and stack traces are never placed in this record.</p>
 *
 * @param timestamp instant the error was produced
 * @param status HTTP status code
 * @param error standard HTTP reason phrase
 * @param message sanitized human-readable explanation
 * @param path request URI that failed
 */
public record ErrorResponse(
        Instant timestamp,
        int status,
        String error,
        String message,
        String path) {

    public ErrorResponse {
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(error, "error");
        Objects.requireNonNull(message, "message");
        path = path == null ? "" : path;
    }

    /** Creates a payload for the supplied status with a current timestamp. */
    public static ErrorResponse of(HttpStatus status, String message, String path) {
        Objects.requireNonNull(status, "status");
        return new ErrorResponse(Instant.now(), status.value(),
                status.getReasonPhrase(), message, path);
    }
}
