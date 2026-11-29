package app.exception;

/** Signals a syntactically invalid or missing request parameter (HTTP 400). */
public class InvalidRequestException extends RuntimeException {

    public InvalidRequestException(String message) {
        super(message);
    }
}
