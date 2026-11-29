package com.qingfeng.music.server.web.app;

import com.qingfeng.music.lyrics.api.LyricLanguage;
import com.qingfeng.music.lyrics.application.InspirationRewriteService;
import com.qingfeng.music.server.security.CreatorPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController @Profile({"mysql", "test"})
@RequestMapping("/api/app/inspiration")
public class InspirationController {
 private final CreationQuotes quotes;
    private final InspirationRewriteService service;
    public InspirationController(InspirationRewriteService service, CreationQuotes quotes) {this.quotes=quotes; this.service = service; }
    public record RewriteRequest(@NotBlank @Size(max=4000) String text, @NotBlank @Size(max=LyricLanguage.MAX_LENGTH) @Pattern(regexp=LyricLanguage.REGEX) String language, @NotBlank @Pattern(regexp="[0-9a-fA-F-]{36}") String requestKey) {}
    public record RewriteResponse(String text) {}
    @PostMapping({"/rewrite","/rewrite/submit"})
    public RewriteResponse rewrite(@AuthenticationPrincipal CreatorPrincipal creator, @Valid @RequestBody RewriteRequest request) {
        return quotes.execute(CreationQuotes.Action.INSPIRATION,creator.id(),null,request.requestKey(),request,
                () -> new RewriteResponse(service.rewrite(creator.id(),request.text(),request.language(),request.requestKey())));
    }
}
