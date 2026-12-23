package com.hmdp.internal.api;

import com.hmdp.internal.audit.AuditAttributes;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * 把内部响应的 code 同时写到 X-Internal-Code 响应头与 request attribute，
 * 便于审计拦截器在不解析响应体的情况下记录结果码。
 */
@ControllerAdvice(assignableTypes = InternalAgentController.class)
public class InternalCodeHeaderAdvice implements ResponseBodyAdvice<Object> {

    public static final String HEADER = "X-Internal-Code";

    @Override
    public boolean supports(MethodParameter returnType, Class converterType) {
        return true;
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType selectedContentType,
                                  Class selectedConverterType, ServerHttpRequest request,
                                  ServerHttpResponse response) {
        if (body instanceof InternalApiResponse) {
            String code = ((InternalApiResponse<?>) body).getCode();
            response.getHeaders().set(HEADER, code);
            if (request instanceof ServletServerHttpRequest) {
                ((ServletServerHttpRequest) request).getServletRequest()
                        .setAttribute(AuditAttributes.RESULT_CODE, code);
            }
        }
        return body;
    }
}
