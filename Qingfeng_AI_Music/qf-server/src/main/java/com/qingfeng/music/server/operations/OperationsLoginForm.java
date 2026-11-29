package com.qingfeng.music.server.operations;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.util.HtmlUtils;

final class OperationsLoginForm {
    private final String template;

    OperationsLoginForm() throws IOException {
        try (var resource = getClass().getResourceAsStream("local-login.html")) {
            if (resource == null) throw new IllegalStateException("Operations login page is missing");
            template = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    ResponseEntity<String> render(String path, String intro, CsrfToken csrf, boolean error) {
        String body = template.replace("{{loginPath}}", path)
                .replace("{{intro}}", HtmlUtils.htmlEscape(intro))
                .replace("{{error}}", error ? "<p class=\"error\" role=\"alert\">账号或密码错误，请重试。</p>" : "")
                .replace("{{csrfName}}", HtmlUtils.htmlEscape(csrf.getParameterName()))
                .replace("{{csrfValue}}", HtmlUtils.htmlEscape(csrf.getToken()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8")).body(body);
    }
}
