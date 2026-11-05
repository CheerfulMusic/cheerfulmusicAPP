package com.qingfeng.music.server.invite;

import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/public/invite")
public class InviteGateController {
    private final InviteGateService gate;
    public InviteGateController(InviteGateService gate) { this.gate = gate; }
    public record Status(boolean enabled, boolean admitted, String csrfToken, String expiresAt) {}
    public record Invitation(@NotBlank @Size(max = 128) String code) {}
    @GetMapping("/status") public ResponseEntity<Status> status(HttpServletRequest request, CsrfToken csrf) {
        long expiry = gate.expiresAt(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Status(gate.settings().enabled(), !gate.settings().enabled() || expiry > 0,
            gate.settings().enabled() ? csrf.getToken() : "", expiry > 0 ? Instant.ofEpochSecond(expiry).toString() : ""));
    }
    @PostMapping("/enter") public ResponseEntity<?> enter(HttpServletRequest request, @Valid @RequestBody Invitation body) {
        if (!gate.settings().enabled()) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("admitted", true));
        if (!gate.allowAttempt(request.getRemoteAddr())) return ResponseEntity.status(429).cacheControl(CacheControl.noStore()).header("Retry-After", "60").body(Map.of("code", "INVITE_RATE_LIMITED", "message", "尝试次数较多，请一分钟后再试。"));
        String token = gate.admit(body.code());
        if (token == null) return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).body(Map.of("code", "INVITE_INVALID", "message", "邀请码不正确，请检查后重试。"));
        var cookie = ResponseCookie.from(InviteGateService.COOKIE, token).httpOnly(true).secure(gate.settings().secureCookie() || request.isSecure())
            .sameSite("Lax").path("/").maxAge(gate.settings().sessionTtl()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE, cookie.toString()).body(Map.of("admitted", true));
    }
}
