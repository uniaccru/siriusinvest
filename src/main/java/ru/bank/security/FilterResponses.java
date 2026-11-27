package ru.bank.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Ответы об ошибках из servlet-фильтров (до MVC) в формате problem+json. */
final class FilterResponses {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FilterResponses() {}

    static void write(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(MAPPER.writeValueAsString(
                Map.of("status", status, "code", code, "detail", message)));
    }
}
