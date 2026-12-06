package com.noticedesk.api.security;

import com.noticedesk.api.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * CSRF protection for the cookie session.
 *
 * <p>The session cookie is SameSite=Strict, so a browser does not send it on a request started by another site.
 * On top of that every state-changing request (anything but GET / HEAD / OPTIONS / TRACE) must
 * <ul>
 *   <li>carry {@code X-Requested-With: NoticeDesk}: a custom header that a cross-site form cannot set and a
 *       cross-site script can set only after a CORS preflight, which only the configured origins pass;</li>
 *   <li>if it has an {@code Origin} header, come from one of {@code ALLOWED_ORIGINS};</li>
 *   <li>not be marked {@code Sec-Fetch-Site: cross-site} by the browser.</li>
 * </ul>
 * The website's server-side proxy sets the header and forwards the browser's Origin.
 */
@Component
public class CsrfGuardFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Requested-With";
    public static final String HEADER_VALUE = "NoticeDesk";

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final Set<String> allowedOrigins;

    public CsrfGuardFilter(AppProperties properties) {
        this.allowedOrigins = properties.getAllowedOrigins().stream()
                .flatMap(o -> Arrays.stream(o.split(",")))
                .map(String::trim)
                .filter(o -> !o.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        if (SAFE_METHODS.contains(request.getMethod().toUpperCase())) {
            chain.doFilter(request, response);
            return;
        }
        String origin = request.getHeader("Origin");
        if (origin != null && !allowedOrigins.contains(origin)) {
            reject(response, "request origin is not allowed");
            return;
        }
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) {
            reject(response, "cross-site request refused");
            return;
        }
        if (!HEADER_VALUE.equalsIgnoreCase(request.getHeader(HEADER))) {
            reject(response, "missing " + HEADER + " header");
            return;
        }
        chain.doFilter(request, response);
    }

    private static void reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"error\":{\"code\":\"csrf_rejected\",\"message\":\"" + message
                + "\",\"details\":{}}}");
    }
}
