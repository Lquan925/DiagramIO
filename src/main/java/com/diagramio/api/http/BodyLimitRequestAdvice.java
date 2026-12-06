package com.diagramio.api.http;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Type;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/** Consume only the unread tail before controller invocation (including trailing JSON whitespace). */
@ControllerAdvice
public class BodyLimitRequestAdvice extends RequestBodyAdviceAdapter {
    @Override
    public boolean supports(MethodParameter parameter, Type type,
                            Class<? extends HttpMessageConverter<?>> converter) {
        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        return attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
                && Boolean.TRUE.equals(servlet.getRequest().getAttribute(HttpBodyLimitFilter.LIMITED_BODY));
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage message, MethodParameter parameter,
                                Type type, Class<? extends HttpMessageConverter<?>> converter) {
        try {
            message.getBody().transferTo(OutputStream.nullOutputStream());
        } catch (IOException exception) {
            throw new HttpMessageNotReadableException("Cannot read request body", exception, message);
        }
        return body;
    }
}
