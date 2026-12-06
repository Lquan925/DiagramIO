package com.diagramio.api.http;

import com.diagramio.api.dto.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/** Instantiated only in SecurityFilterChain, never registered as a servlet Filter bean. */
public final class HttpBodyLimitFilter extends OncePerRequestFilter {
    public static final String LIMITED_BODY = HttpBodyLimitFilter.class.getName() + ".limited";
    private final long limit;
    private final ObjectMapper mapper;

    public HttpBodyLimitFilter(long limit, ObjectMapper mapper) {
        if (limit <= 0) throw new IllegalArgumentException("Body limit must be positive");
        this.limit = limit;
        this.mapper = mapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path.isEmpty()) path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request.getContentLengthLong() > limit) {
            reject(request, response);
            return;
        }
        request.setAttribute(LIMITED_BODY, Boolean.TRUE);
        HttpServletRequest wrapped = new HttpServletRequestWrapper(request) {
            private ServletInputStream stream;
            private BufferedReader reader;
            @Override public ServletInputStream getInputStream() throws IOException {
                if (reader != null) throw new IllegalStateException("Reader already requested");
                return bodyStream();
            }
            private ServletInputStream bodyStream() throws IOException {
                if (stream == null) stream = new LimitedServletInputStream(super.getInputStream(), limit);
                return stream;
            }
            @Override public BufferedReader getReader() throws IOException {
                if (stream != null && reader == null) throw new IllegalStateException("Input stream already requested");
                if (reader == null) reader = new BufferedReader(new InputStreamReader(bodyStream(),
                        getCharacterEncoding() == null ? StandardCharsets.ISO_8859_1.name() : getCharacterEncoding()));
                return reader;
            }
        };
        try {
            chain.doFilter(wrapped, response);
        } catch (IOException | ServletException exception) {
            if (!BodyLimitExceededException.causedBy(exception)) throw exception;
            if (response.isCommitted()) throw exception;
            reject(request, response);
        }
    }

    private void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        HttpStatus status = HttpStatus.PAYLOAD_TOO_LARGE;
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        mapper.writeValue(response.getOutputStream(), new ErrorResponse(Instant.now(), status.value(),
                status.getReasonPhrase(), BodyLimitExceededException.MESSAGE, request.getRequestURI()));
    }
}
