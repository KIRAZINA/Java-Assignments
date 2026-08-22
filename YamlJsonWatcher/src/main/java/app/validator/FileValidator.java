package app.validator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Validates JSON and YAML files before conversion, producing {@link ValidationError}s with
 * exact line/column coordinates (Task 3).
 *
 * <h2>Where the coordinates come from</h2>
 * <ul>
 *   <li><b>Jackson</b> — {@link JsonProcessingException#getLocation()} exposes
 *       {@code lineNr}/{@code columnNr} directly.</li>
 *   <li><b>SnakeYAML</b> — {@link MarkedYAMLException#getProblemMark()} returns a {@code Mark}
 *       whose line/column are 0-BASED, so we add 1 before reporting (parsers index from zero,
 *       editors and humans from one).</li>
 * </ul>
 */
public class FileValidator {

    private static final Logger log = LoggerFactory.getLogger(FileValidator.class);

    private final ObjectMapper jsonMapper = new ObjectMapper();

    /**
     * Validates a JSON file.
     *
     * @return empty Optional on success, or a structured error with source coordinates
     */
    public Optional<ValidationError> validateJson(Path path) {
        if (!fileExistsAndNonEmpty(path)) {
            return Optional.of(ValidationError.withoutPosition(
                    name(path), "File does not exist or is empty"));
        }

        try (InputStream is = Files.newInputStream(path)) {
            jsonMapper.readTree(is);
            return Optional.empty();
        } catch (JsonProcessingException e) {
            ValidationError error = new ValidationError(
                    name(path),
                    e.getLocation() != null ? e.getLocation().getLineNr() : 0,
                    e.getLocation() != null ? e.getLocation().getColumnNr() : 0,
                    e.getOriginalMessage());
            log.warn("Invalid JSON in '{}': {} (line {}, col {})",
                    error.file(), error.message(), error.line(), error.column());
            return Optional.of(error);
        } catch (IOException e) {
            return Optional.of(ValidationError.withoutPosition(
                    name(path), "Could not read JSON file: " + e.getMessage()));
        }
    }

    /**
     * Validates a YAML file.
     *
     * @return empty Optional on success, or a structured error with source coordinates
     */
    public Optional<ValidationError> validateYaml(Path path) {
        if (!fileExistsAndNonEmpty(path)) {
            return Optional.of(ValidationError.withoutPosition(
                    name(path), "File does not exist or is empty"));
        }

        Yaml yaml = new Yaml();
        try (InputStream is = Files.newInputStream(path)) {
            yaml.load(is);   // throws YAMLException on bad syntax
            return Optional.empty();
        } catch (MarkedYAMLException e) {
            // SnakeYAML's Mark is 0-based; convert to the 1-based numbers humans see in editors.
            int line = e.getProblemMark() != null ? e.getProblemMark().getLine() + 1 : 0;
            int column = e.getProblemMark() != null ? e.getProblemMark().getColumn() + 1 : 0;
            String message = e.getProblem() != null ? e.getProblem() : e.getMessage();
            ValidationError error = new ValidationError(name(path), line, column, message);
            log.warn("Invalid YAML in '{}': {} (line {}, col {})",
                    error.file(), error.message(), error.line(), error.column());
            return Optional.of(error);
        } catch (YAMLException e) {
            // Rare: YAML failures without a problem mark.
            ValidationError error = ValidationError.withoutPosition(name(path), e.getMessage());
            log.warn("Invalid YAML in '{}': {}", error.file(), error.message());
            return Optional.of(error);
        } catch (IOException e) {
            return Optional.of(ValidationError.withoutPosition(
                    name(path), "Could not read YAML file: " + e.getMessage()));
        }
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    private boolean fileExistsAndNonEmpty(Path path) {
        try {
            return Files.exists(path) && Files.size(path) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static String name(Path path) {
        return path != null && path.getFileName() != null ? path.getFileName().toString() : "";
    }
}
