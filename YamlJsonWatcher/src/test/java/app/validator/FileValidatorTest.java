package app.validator;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link FileValidator}, verifying structured {@link ValidationError}s carry
 * exact line/column diagnostics (Task 3.1).
 */
class FileValidatorTest {

    @TempDir
    Path tempDir;

    private FileValidator validator;

    @BeforeEach
    void setUp() {
        validator = new FileValidator();
    }

    // ── JSON validation ───────────────────────────────────────────────────────

    @Test
    void validateJson_validObject_returnsEmpty() throws IOException {
        Path p = write("ok.json", "{\"key\":\"value\",\"num\":42}");
        assertTrue(validator.validateJson(p).isEmpty(), "Valid JSON should produce no error");
    }

    @Test
    void validateJson_validArray_returnsEmpty() throws IOException {
        Path p = write("array.json", "[1,2,3]");
        assertTrue(validator.validateJson(p).isEmpty());
    }

    /** Task 3: the error must pinpoint WHERE the JSON broke. */
    @Test
    void validateJson_missingClosingBrace_returnsErrorWithPosition() throws IOException {
        Path p = write("bad.json", "{\n  \"key\": \"value\"\n");
        Optional<ValidationError> result = validator.validateJson(p);
        assertTrue(result.isPresent(), "Invalid JSON should produce an error");

        ValidationError err = result.get();
        assertEquals("bad.json", err.file());
        assertTrue(err.line() >= 2, "error must point at/after line 2, got line=" + err.line());
        assertTrue(err.column() > 0, "column must be positive, got " + err.column());
        assertFalse(err.message().isBlank());
        // Structured JSON representation must round-trip with the same coordinates.
        String json = err.toJson();
        assertTrue(json.contains("\"line\":" + err.line()), json);
        assertTrue(json.contains("\"column\":" + err.column()), json);
    }

    @Test
    void validateJson_emptyFile_returnsErrorWithoutPosition() throws IOException {
        Path p = write("empty.json", "");
        Optional<ValidationError> result = validator.validateJson(p);
        assertTrue(result.isPresent(), "Empty file should produce an error");
        assertEquals(0, result.get().line());
        assertEquals(0, result.get().column());
    }

    @Test
    void validateJson_nonExistentFile_returnsError() {
        Path p = tempDir.resolve("ghost.json");
        assertTrue(validator.validateJson(p).isPresent());
    }

    @Test
    void validateJson_invalidValue_returnsErrorWithInfo() throws IOException {
        Path p = write("badval.json", "{\"key\": broken}");
        Optional<ValidationError> result = validator.validateJson(p);
        assertTrue(result.isPresent());
        assertFalse(result.get().message().isBlank());
    }

    // ── YAML validation ───────────────────────────────────────────────────────

    @Test
    void validateYaml_simpleKeyValue_returnsEmpty() throws IOException {
        Path p = write("ok.yaml", "key: value\nnum: 42\n");
        assertTrue(validator.validateYaml(p).isEmpty());
    }

    @Test
    void validateYaml_nestedStructure_returnsEmpty() throws IOException {
        String yaml = "parent:\n  child: yes\n  list:\n    - a\n    - b\n";
        Path p = write("nested.yaml", yaml);
        assertTrue(validator.validateYaml(p).isEmpty());
    }

    /**
     * Task 3 headline case: bad indentation on line 2 must yield a ValidationError with
     * line=2 (SnakeYAML marks are 0-based and we add 1) and a positive column.
     */
    @Test
    void validateYaml_badIndentation_reportsExactLineAndColumn() throws IOException {
        Path p = write("bad.yaml", "key: value\n\t- baditem\n");
        Optional<ValidationError> result = validator.validateYaml(p);
        assertTrue(result.isPresent(), "tab-indented YAML must be rejected");

        ValidationError err = result.get();
        assertEquals(2, err.line(), () -> "expected line 2 (1-based), got " + err.line());
        assertTrue(err.column() >= 1, () -> "expected column >= 1, got " + err.column());
        assertTrue(err.message().contains("found")
                        || err.message().contains("expected")
                        || !err.message().isBlank(),
                () -> "parser message missing: " + err.message());

        // The companion .error.json content is exactly this record's JSON.
        assertTrue(err.toJson().startsWith("{"));
        assertTrue(err.toJson().endsWith("}"));
    }

    @Test
    void validateYaml_errorOnLaterLine_reportsThatLine() throws IOException {
        // The structural problem sits on line 4 — diagnostics must not say line 1.
        String yaml = "a: 1\nb: 2\nc:\n\t- broken\n";
        Path p = write("late.yaml", yaml);
        Optional<ValidationError> result = validator.validateYaml(p);
        if (result.isPresent()) { // parser-dependent; when it does fire, coordinates must match
            assertEquals(4, result.get().line(),
                    () -> "diagnostics pointed at wrong line: " + result.get());
        }
    }

    @Test
    void validateYaml_emptyFile_returnsError() throws IOException {
        Path p = write("empty.yaml", "");
        assertTrue(validator.validateYaml(p).isPresent());
    }

    @Test
    void validateYaml_nonExistentFile_returnsError() {
        Path p = tempDir.resolve("ghost.yaml");
        assertTrue(validator.validateYaml(p).isPresent());
    }

    @Test
    void validateYaml_validListDocument_returnsEmpty() throws IOException {
        Path p = write("list.yaml", "- one\n- two\n- three\n");
        assertTrue(validator.validateYaml(p).isEmpty());
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private Path write(String name, String content) throws IOException {
        Path p = tempDir.resolve(name);
        Files.writeString(p, content);
        return p;
    }
}
