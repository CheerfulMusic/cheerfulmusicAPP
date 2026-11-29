package com.qingfeng.music.server.operations;

import java.io.IOException;
import java.net.URI;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
final class OperationsLoginEntry {
    static final String PATH = "/api/admin/auth/entry";
    private final boolean password;
    private final boolean local;
    private final OperationsLoginForm loginPage;

    OperationsLoginEntry(ObjectProvider<StaffPasswords> passwords, ObjectProvider<LocalOperationsLogin> localLogins)
            throws IOException {
        password = passwords.getIfAvailable() != null;
        local = localLogins.getIfAvailable() != null;
        loginPage = new OperationsLoginForm();
    }

    @GetMapping(PATH)
    ResponseEntity<Void> start() {
        String path = password ? StaffPasswords.PATH : local ? LocalOperationsLogin.PATH : "/api/admin/auth/start/operations";
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(path)).cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping(StaffPasswords.PATH)
    ResponseEntity<String> form(CsrfToken csrf, @RequestParam(defaultValue = "false") boolean error) {
        if (!password) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return loginPage.render(StaffPasswords.PATH, "使用员工账号和密码进入运营后台", csrf, error);
    }
}
