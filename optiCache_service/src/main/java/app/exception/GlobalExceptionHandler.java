package app.exception;

import app.config.ResilienceProperties;
import app.service.DataService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

import java.util.concurrent.TimeoutException;

/**
 * Central HTTP mapping for failures raised by the controller/service boundary.
 *
 * <p>Without this advice Spring Boot would represent uncaught upstream and
 * circuit-breaker failures as generic HTTP 500 responses, incorrectly implying
 * that this service is broken. The mappings here distinguish:</p>
 *
 * <ul>
 *   <li>400 — invalid or missing request parameters;</li>
 *   <li>503 — upstream unavailable without stale data, or circuit OPEN;</li>
 *   <li>500 — genuinely unexpected internal failure, with a sanitized body.</li>
 * </ul>
 *
 * <p>Happy-path and stale-while-revalidate responses never pass through this
 * advice: they remain HTTP 200 with {@code X-Cache-Status} intact.</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    static final String UPSTREAM_UNAVAILABLE_MESSAGE =
            "Upstream service is temporarily unavailable and no cached data is available.";
    static final String CIRCUIT_OPEN_MESSAGE =
            "Downstream service is temporarily unavailable. Please retry shortly.";
    static final String INVALID_REQUEST_MESSAGE = "Invalid request parameter.";
    static final String INTERNAL_ERROR_MESSAGE = "An unexpected internal error occurred.";

    private final long retryAfterSeconds;

    public GlobalExceptionHandler(ResilienceProperties resilienceProperties) {
        long cooldownMs = resilienceProperties.getCooldownMs();
        // Retry-After is expressed in whole seconds; round up so we never advertise
        // a shorter cooldown than the breaker actually enforces.
        this.retryAfterSeconds = Math.max(1L, (cooldownMs + 999L) / 1000L);
    }

    @ExceptionHandler(DataService.UpstreamUnavailableException.class)
    public ResponseEntity<ErrorResponse> handleUpstreamUnavailable(
            DataService.UpstreamUnavailableException exception,
            HttpServletRequest request) {
        LOGGER.warn("Upstream unavailable for {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());
        return error(HttpStatus.SERVICE_UNAVAILABLE, UPSTREAM_UNAVAILABLE_MESSAGE, request);
    }

    @ExceptionHandler(TimeoutException.class)
    public ResponseEntity<ErrorResponse> handleUpstreamTimeout(
            TimeoutException exception,
            HttpServletRequest request) {
        LOGGER.warn("Upstream timeout for {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());
        return error(HttpStatus.SERVICE_UNAVAILABLE, UPSTREAM_UNAVAILABLE_MESSAGE, request);
    }

    @ExceptionHandler(DataService.CircuitOpenException.class)
    public ResponseEntity<ErrorResponse> handleCircuitOpen(
            DataService.CircuitOpenException exception,
            HttpServletRequest request) {
        LOGGER.warn("Circuit breaker rejected {} {}: {}", request.getMethod(),
                request.getRequestURI(), exception.getMessage());
        return circuitOpenResponse(request);
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRequest(
            InvalidRequestException exception,
            HttpServletRequest request) {
        String message = hasText(exception.getMessage())
                ? exception.getMessage() : INVALID_REQUEST_MESSAGE;
        return error(HttpStatus.BAD_REQUEST, message, request);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParameter(
            MissingServletRequestParameterException exception,
            HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST,
                "Required request parameter '" + exception.getParameterName() + "' is missing.",
                request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ErrorResponse> handleConstraintViolation(
            ConstraintViolationException exception,
            HttpServletRequest request) {
        String message = exception.getConstraintViolations().stream()
                .findFirst()
                .map(violation -> {
                    String propertyPath = violation.getPropertyPath().toString();
                    String parameter = propertyPath.substring(propertyPath.lastIndexOf('.') + 1);
                    return "Request parameter '" + parameter + "' "
                            + violation.getMessage() + ".";
                })
                .orElse(INVALID_REQUEST_MESSAGE);
        return error(HttpStatus.BAD_REQUEST, message, request);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ErrorResponse> handleMethodValidation(
            HandlerMethodValidationException exception,
            HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, INVALID_REQUEST_MESSAGE, request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleBodyValidation(
            MethodArgumentNotValidException exception,
            HttpServletRequest request) {
        String message = exception.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(fieldError -> "Request field '" + fieldError.getField() + "' "
                        + fieldError.getDefaultMessage() + ".")
                .orElse(INVALID_REQUEST_MESSAGE);
        return error(HttpStatus.BAD_REQUEST, message, request);
    }

    /**
     * Fallback for exceptions not mapped above. Framework exceptions that already
     * carry a meaningful HTTP status keep it; everything else becomes a sanitized 500.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnexpected(
            Exception exception,
            HttpServletRequest request) {
        // A checked exception invoked through a servlet layer may arrive wrapped in a
        // ServletException/NestedServletException. Preserve the semantic upstream mapping.
        if (hasCause(exception, TimeoutException.class)) {
            LOGGER.warn("Upstream timeout for {} {}: {}", request.getMethod(),
                    request.getRequestURI(), exception.getMessage());
            return error(HttpStatus.SERVICE_UNAVAILABLE, UPSTREAM_UNAVAILABLE_MESSAGE, request);
        }
        if (hasCause(exception, DataService.CircuitOpenException.class)) {
            return circuitOpenResponse(request);
        }
        if (hasCause(exception, DataService.UpstreamUnavailableException.class)) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, UPSTREAM_UNAVAILABLE_MESSAGE, request);
        }

        if (exception instanceof org.springframework.web.ErrorResponse frameworkError) {
            HttpStatus status = HttpStatus.resolve(frameworkError.getStatusCode().value());
            if (status != null && status.is4xxClientError()) {
                LOGGER.warn("Framework request error for {} {}: {}", request.getMethod(),
                        request.getRequestURI(), exception.getClass().getSimpleName());
                return error(status, "Request could not be completed.", request);
            }
        }

        // Log server-side with the full cause; return only a generic message.
        LOGGER.error("Unhandled exception for {} {}", request.getMethod(),
                request.getRequestURI(), exception);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, INTERNAL_ERROR_MESSAGE, request);
    }

    private static ResponseEntity<ErrorResponse> error(HttpStatus status, String message,
                                                        HttpServletRequest request) {
        return ResponseEntity.status(status)
                .body(ErrorResponse.of(status, message, request.getRequestURI()));
    }

    private ResponseEntity<ErrorResponse> circuitOpenResponse(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds))
                .body(ErrorResponse.of(HttpStatus.SERVICE_UNAVAILABLE,
                        CIRCUIT_OPEN_MESSAGE, request.getRequestURI()));
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        Throwable cause = throwable;
        while (cause != null) {
            if (type.isInstance(cause)) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
