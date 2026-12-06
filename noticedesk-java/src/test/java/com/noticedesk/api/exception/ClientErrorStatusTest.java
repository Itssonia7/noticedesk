package com.noticedesk.api.exception;

import com.noticedesk.api.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpMethod;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Client errors keep a 4xx status. On a real run every route with a {@code {id}} answered 500 "internal_error" for an
 * id that is not a UUID, because the catch-all handler turned Spring's own client errors into server errors.
 */
class ClientErrorStatusTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(new AppProperties());

    @Test
    void anIdThatIsNotAUuidIs400() {
        var ex = new MethodArgumentTypeMismatchException("not-a-uuid", UUID.class, "id", mock(MethodParameter.class),
                new IllegalArgumentException("Invalid UUID string: not-a-uuid"));
        var r = handler.handleTypeMismatch(ex);
        assertEquals(400, r.getStatusCode().value());
        assertEquals("invalid value for parameter 'id'", error(r.getBody()).get("message"));
    }

    @Test
    void anUnreadableBodyIs400() {
        var r = handler.handleUnreadable(new HttpMessageNotReadableException("bad json", mock(HttpInputMessage.class)));
        assertEquals(400, r.getStatusCode().value());
    }

    @Test
    void springClientErrorsKeepTheirStatus() {
        assertEquals(404, handler.handleSpringError(new NoResourceFoundException(HttpMethod.GET, "v1/nothing")).getStatusCode().value());
        assertEquals(405, handler.handleSpringError(new HttpRequestMethodNotSupportedException("PUT")).getStatusCode().value());
        assertEquals(400, handler.handleSpringError(new MissingServletRequestParameterException("q", "String")).getStatusCode().value());
    }

    @Test
    void anythingElseIsStill500() {
        assertEquals(500, handler.handleUnknown(new IllegalStateException("synthetic")).getStatusCode().value());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> error(Map<String, Object> body) {
        return (Map<String, Object>) body.get("error");
    }
}
