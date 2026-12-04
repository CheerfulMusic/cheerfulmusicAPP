package com.qingfeng.music.server.web.publicapi;

import com.qingfeng.music.server.web.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** /api retains the existing HttpOnly session cookie; legacy /media links redirect here. */
@RestController
@Profile({"mysql", "test"})
@RequestMapping("/api/public/listening")
public class ListeningController {
    private final ListeningIdentity identity;
    private final RecommendationOssRedirect samples;
    private final MediaCdnSigner cdn;

    public ListeningController(ListeningIdentity identity, RecommendationOssRedirect samples, MediaCdnSigner cdn) {
        this.identity = identity; this.samples = samples; this.cdn = cdn;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).varyBy("Cookie")
            .body(Map.of("authenticated", identity.signedIn(request), "previewSeconds", 30,
                "cdnOrigin", cdn.enabled() ? cdn.base() : ""));
    }

    @GetMapping({"/samples/{name}", "/samples/recommendations/{name}"})
    public ResponseEntity<Resource> sample(@PathVariable String name, HttpServletRequest request) throws IOException {
        String path = samplePath(request.getServletPath());
        if (!RecommendationOssRedirect.isSamplePath(path) || !path.endsWith(".mp3"))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (GuestListeningFilter.current(request) != null)
            return AudioResponse.from(samples.source(path), false, request.getHeader(HttpHeaders.RANGE));
        var target = samples.destination(path, request.getMethod(), false);
        if (target.isPresent()) return AudioResponse.redirect(target.get());
        return AudioResponse.from(samples.source(path), false, request.getHeader(HttpHeaders.RANGE));
    }

    public static String samplePath(String path) {
        return path != null && path.startsWith("/api/public/listening/samples/")
            ? "/media/" + path.substring("/api/public/listening/samples/".length()) : path;
    }
}
