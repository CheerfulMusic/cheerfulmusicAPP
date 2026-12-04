package com.qingfeng.music.server.web.app;

import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.server.sharing.YoutubePublisher;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("(mysql | test) & !sg-reader")
@ConditionalOnProperty(name = "qingfeng.sharing.youtube.enabled", havingValue = "true")
@RequestMapping("/api/app/youtube")
public final class YoutubeAccountController {
    private final YoutubePublisher youtube;

    public YoutubeAccountController(YoutubePublisher youtube) {
        this.youtube = youtube;
    }

    public record Authorization(@NotNull UUID work, @NotNull UUID asset) {}

    @GetMapping("/account")
    public ResponseEntity<YoutubePublisher.Account> account(@AuthenticationPrincipal CreatorPrincipal creator) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(youtube.account(creator.id()));
    }

    @PostMapping("/authorize")
    public ResponseEntity<Map<String, String>> authorize(@AuthenticationPrincipal CreatorPrincipal creator,
            @Valid @RequestBody Authorization input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                "url", youtube.authorize(creator.id(), input.work().toString(), input.asset().toString())));
    }

    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(required = false) String state, @RequestParam(required = false) String code,
            @RequestParam(required = false) String error) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .location(youtube.callback(creator.id(), state, code, error != null)).build();
    }

    @PostMapping("/disconnect")
    public ResponseEntity<Map<String, Boolean>> disconnect(@AuthenticationPrincipal CreatorPrincipal creator) {
        youtube.disconnect(creator.id());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("disconnected", true));
    }
}
