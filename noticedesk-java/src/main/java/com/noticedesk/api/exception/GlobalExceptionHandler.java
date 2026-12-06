package com.noticedesk.api.exception;

import com.noticedesk.api.config.AppProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@RestControllerAdvice
@RequiredArgsConstructor
public class GlobalExceptionHandler {

    private final AppProperties properties;

    @ExceptionHandler(AppException.class)
    public ResponseEntity<Map<String, Object>> handleApp(AppException ex) {
        log.info("app_error code={} message={}", ex.getCode(), ex.getMessage());
        return ResponseEntity
                .status(ex.getHttpStatus())
                .body(envelope(ex.getCode(), ex.getMessage(), ex.getDetails()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex) {
        List<Map<String, Object>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> Map.<String, Object>of(
                        "field", fe.getField(),
                        "message", String.valueOf(fe.getDefaultMessage())))
                .collect(Collectors.toList());
        return ResponseEntity
                .status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(envelope("validation_error", "request validation failed", Map.of("errors", errors)));
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSize(org.springframework.web.multipart.MaxUploadSizeExceededException ex) {
        log.warn("max_upload_size_exceeded: {}", ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(envelope("payload_too_large", "File size exceeds the maximum allowed upload size of 50 MB", Map.of()));
    }

    /** A path or query value of the wrong type (e.g. an id that is not a UUID) is the caller's error: 400, not 500. */
    @ExceptionHandler(org.springframework.beans.TypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(org.springframework.beans.TypeMismatchException ex) {
        String name = ex instanceof org.springframework.web.method.annotation.MethodArgumentTypeMismatchException m
                ? m.getName() : ex.getPropertyName();
        log.info("bad_request type_mismatch parameter={}", name);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(envelope("validation_error", "invalid value for parameter '" + name + "'", Map.of()));
    }

    /** A request body that is not valid JSON for the route: 400. */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadable(org.springframework.http.converter.HttpMessageNotReadableException ex) {
        log.info("bad_request unreadable_body: {}", ex.getMostSpecificCause().getClass().getSimpleName());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(envelope("validation_error", "request body could not be read", Map.of()));
    }

    /**
     * Spring's own client errors (unknown path 404, wrong method 405, missing parameter 400, unsupported media type
     * 415) keep their status instead of falling into the 500 handler below.
     */
    @ExceptionHandler({
            org.springframework.web.ErrorResponseException.class,
            org.springframework.web.HttpRequestMethodNotSupportedException.class,
            org.springframework.web.HttpMediaTypeException.class,
            org.springframework.web.bind.ServletRequestBindingException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class,
            org.springframework.web.servlet.NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleSpringError(Exception ex) {
        if (!(ex instanceof org.springframework.web.ErrorResponse er)) return handleUnknown(ex);
        int status = er.getStatusCode().value();
        if (status >= 500) return handleUnknown(ex);
        log.info("client_error status={} type={}", status, ex.getClass().getSimpleName());
        String message = er.getBody().getDetail() != null ? er.getBody().getDetail() : "request refused";
        return ResponseEntity.status(status).body(envelope(status == 404 ? "not_found" : "bad_request", message, Map.of()));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, Object>> handleDb(DataAccessException ex) {
        log.error("db_error: {}", ex.getMessage());
        Map<String, Object> details = isDev()
                ? Map.of("error", String.valueOf(ex.getCause() != null ? ex.getCause().getMessage() : ex.getMessage()))
                : Map.of();
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(envelope("database_error", "database error", details));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnknown(Exception ex) {
        log.error("unhandled_exception: {}", ex.getMessage(), ex);
        Map<String, Object> details = isDev()
                ? Map.of("error", String.valueOf(ex.getMessage()), "type", ex.getClass().getSimpleName())
                : Map.of();
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(envelope("internal_error", "internal server error", details));
    }

    private boolean isDev() {
        return "development".equals(properties.getEnvironment());
    }

    private Map<String, Object> envelope(String code, String message, Map<String, Object> details) {
        return Map.of("error", Map.of("code", code, "message", message, "details", details));
    }
}
