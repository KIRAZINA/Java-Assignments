package com.example.store;

/**
 * Custom exception to handle errors related to store persistence operations.
 *
 * <p>This exception is thrown when operations such as saving to or loading from
 * a file fail due to I/O errors, invalid JSON format, or other persistence-related issues.
 *
 * <p>Example scenarios that trigger this exception:
 * <ul>
 *   <li>File cannot be written to (permission denied, disk full)</li>
 *   <li>File cannot be read (file not found, permission denied)</li>
 *   <li>JSON parsing fails due to corrupted or malformed data</li>
 *   <li>Loaded data contains invalid entries (e.g., null keys)</li>
 *   <li>After load, a deserialized value's runtime type does not match the expected
 *       generic type V (type-erasure mismatch &mdash; see
 *       {@link #StorePersistenceException(String, Class, Object, Class)})</li>
 * </ul>
 *
 * <h2>Type-erasure validation</h2>
 * <p>Because of Java type erasure, Gson may silently deserialize a {@code List<User>} as a
 * {@code List<LinkedTreeMap>}. When {@link InMemoryKeyValueStore} validates the loaded types,
 * a {@link StorePersistenceException} with a descriptive message is thrown so the failure is
 * obvious rather than surfacing later as a cryptic {@link ClassCastException}.</p>
 *
 * @author Java Assignments Team
 * @version 4.0
 */
public class StorePersistenceException extends Exception {

    /**
     * Constructs a new exception with the specified detail message.
     *
     * @param message the detail message (which is saved for later retrieval by {@link #getMessage()})
     */
    public StorePersistenceException(String message) {
        super(message);
    }

    /**
     * Constructs a new exception with the specified detail message and cause.
     *
     * @param message the detail message (which is saved for later retrieval by {@link #getMessage()})
     * @param cause   the cause (which is saved for later retrieval by {@link #getCause()})
     */
    public StorePersistenceException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Constructs a new exception with the specified cause.
     *
     * @param cause the cause (which is saved for later retrieval by {@link #getCause()})
     */
    public StorePersistenceException(Throwable cause) {
        super(cause);
    }

    /**
     * Constructs a new exception describing a type-erasure / deserialization mismatch.
     * This is thrown by {@link InMemoryKeyValueStore} after loading a file when a value's
     * runtime type does not match the expected generic type {@code V}.
     *
     * @param key            the key whose value failed validation (may be null)
     * @param expectedType   the type {@code V} (or element type) the store expected
     * @param actualValue    the deserialized value whose type was wrong (may be null)
     * @param actualType     the runtime class of {@code actualValue} (may be null)
     */
    public StorePersistenceException(String key, Class<?> expectedType, Object actualValue, Class<?> actualType) {
        super(String.format(
                "Type mismatch after deserialization for key '%s'. Expected type '%s' but got value of runtime type '%s'%s. "
                + "When storing complex generic types (e.g. List<User>), a TypeToken MUST be supplied to the constructor.",
                key,
                expectedType == null ? "unknown" : expectedType.getName(),
                actualType == null ? "null" : actualType.getName(),
                actualValue == null ? "" : " (value=" + actualValue + ")"));
    }
}
