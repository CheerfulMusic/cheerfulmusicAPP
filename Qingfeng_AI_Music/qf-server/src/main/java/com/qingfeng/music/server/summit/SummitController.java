package com.qingfeng.music.server.summit;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.security.CreatorSessionFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile({"mysql", "test"})
public class SummitController {
    private static final String COOKIE = "QF_SUMMIT_SCAN";
    private final SummitParticipation summit;
    private final IdentityApi identity;

    public SummitController(SummitParticipation summit, IdentityApi identity) {
        this.summit = summit;
        this.identity = identity;
    }

    public record Scan(@NotBlank @Size(max=96) String key) {}
    public record Start(@NotBlank @Pattern(regexp="[0-9a-fA-F-]{36}") String requestId, boolean chinese) {}

    @PostMapping("/api/public/summit/scan")
    public ResponseEntity<Map<String, Boolean>> scan(@Valid @RequestBody Scan input, HttpServletRequest request) {
        var ticket = summit.scan(input.key());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie(ticket, SummitParticipation.LOGIN_WINDOW, request))
                .body(Map.of("accepted", true));
    }

    @GetMapping("/api/public/summit/status")
    public ResponseEntity<SummitParticipation.Status> status(HttpServletRequest request) {
        String owner = identity.resolve(CreatorSessionFilter.token(request)).orElse(null);
        return noStore(summit.status(owner, ticket(request)));
    }

    @PostMapping("/api/app/summit/check-in")
    public ResponseEntity<SummitParticipation.Status> checkIn(@AuthenticationPrincipal CreatorPrincipal creator,
                                                               HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO, request))
                .body(summit.checkIn(creator.id(), ticket(request)));
    }

    @PostMapping("/api/app/summit/work")
    public ResponseEntity<?> start(@AuthenticationPrincipal CreatorPrincipal creator, @Valid @RequestBody Start input) {
        return noStore(summit.startWork(creator.id(), input.requestId(), input.chinese()));
    }

    public static boolean hasPendingScan(HttpServletRequest request) {
        return ticket(request) != null;
    }

    private static String ticket(HttpServletRequest request) {
        if (request.getCookies() == null) return null;
        return Arrays.stream(request.getCookies()).filter(cookie -> COOKIE.equals(cookie.getName()))
                .map(jakarta.servlet.http.Cookie::getValue).findFirst().orElse(null);
    }

    private static String cookie(String value, Duration age, HttpServletRequest request) {
        return ResponseCookie.from(COOKIE, value).httpOnly(true).secure(request.isSecure())
                .sameSite("Lax").path("/api").maxAge(age).build().toString();
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
