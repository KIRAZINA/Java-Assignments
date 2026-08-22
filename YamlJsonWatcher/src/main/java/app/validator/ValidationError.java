package app.validator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Structured, actionable validation failure (Task 3).
 *
 * <p>"YAML is invalid" tells a user nothing. "Line 14, Column 5: expected a scalar value"
 * lets them fix the file in seconds. Both Jackson's {@code JsonParseException} and SnakeYAML's
 * {@code MarkedYAMLException} carry exact source coordinates — we extract and surface them here
 * instead of burying them in a stack trace.</p>
 *
 * @param file    simple name of the offending file
 * @param line    1-based line number (0 when unknown, e.g. I/O errors)
 * @param column  1-based column number (0 when unknown)
 * @param message short parser message
 */
public record ValidationError(String file, int line, int column, String message) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Unknown-position placeholder for non-parse failures (I/O, empty file, ...). */
    public static ValidationError withoutPosition(String file, String message) {
        return new ValidationError(file, 0, 0, message);
    }

    /** Compact JSON representation used for the companion {@code .error.json} file. */
    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            // Serialising our own four plain fields cannot realistically fail; keep a safe fallback.
            return "{\"file\":\"" + file + "\",\"line\":" + line + ",\"column\":" + column
                    + ",\"message\":\"" + message.replace("\"", "'") + "\"}";
        }
    }
}
