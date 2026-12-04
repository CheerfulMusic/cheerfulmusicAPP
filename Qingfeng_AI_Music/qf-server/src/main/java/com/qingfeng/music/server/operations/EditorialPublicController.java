package com.qingfeng.music.server.operations;

import com.qingfeng.music.operations.EditorialService;
import com.qingfeng.music.server.invite.InviteGateService;
import com.qingfeng.music.server.web.AudioResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class EditorialPublicController {
    private final ObjectProvider<EditorialService> editorial;
    private final InviteGateService inviteGate;
    private final ObjectProvider<EditorialUploads> uploads;
    private final ObjectProvider<SongMetricAdjustments> metrics;

    public EditorialPublicController(ObjectProvider<EditorialService> editorial, InviteGateService inviteGate,
                                     ObjectProvider<EditorialUploads> uploads, ObjectProvider<SongMetricAdjustments> metrics) {
        this.editorial = editorial;
        this.inviteGate = inviteGate;
        this.uploads = uploads;
        this.metrics = metrics;
    }

    @GetMapping("/api/public/editorial/uploads/{id}/audio")
    public ResponseEntity<?> uploadedAudio(@PathVariable UUID id, HttpServletRequest request) throws java.io.IOException {
        var editorialService = editorial.getIfAvailable();
        var uploadService = uploads.getIfAvailable();
        if (editorialService == null || uploadService == null || !editorialService.uploadedTrackVisible(id, publicVisitor(request)))
            return ResponseEntity.notFound().build();
        if (com.qingfeng.music.server.web.GuestListeningFilter.current(request) != null)
            return AudioResponse.from(com.qingfeng.music.server.web.GuestListeningFilter.current(request).service()
                .storedAudio(uploadService.require(id).storageKey()), false, request.getHeader("Range"));
        return uploadService.playback(id).map(AudioResponse::redirect)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/api/public/editorial/uploads/{id}/cover")
    public ResponseEntity<?> uploadedCover(@PathVariable UUID id, HttpServletRequest request) {
        var service = editorial.getIfAvailable();
        if (service == null || !service.uploadedTrackVisible(id, publicVisitor(request))) return ResponseEntity.notFound().build();
        var uploadService = uploads.getIfAvailable();
        if (uploadService == null) return ResponseEntity.notFound().build();
        return uploadService.cover(id).map(AudioResponse::redirect).orElseGet(() -> ResponseEntity.notFound().build());
    }

    @GetMapping("/api/public/editorial/banner-images/{id}")
    public ResponseEntity<byte[]> image(@PathVariable UUID id, HttpServletRequest request) {
        var service = editorial.getIfAvailable();
        if (service == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return imageResponse(service.banner(id, true, publicVisitor(request))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)));
    }

    static ResponseEntity<byte[]> imageResponse(byte[] data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.IMAGE_JPEG)
                .header("X-Content-Type-Options", "nosniff").body(data);
    }

    @GetMapping("/api/public/editorial")
    public ResponseEntity<Map<String, EditorialService.Slot>> list(@RequestParam String surface,
            @RequestParam(defaultValue = "false") boolean publicAudience, HttpServletRequest request) {
        if (!EditorialService.supportsSurface(surface))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var service = editorial.getIfAvailable();
        var published = service == null ? Map.<String, EditorialService.Slot>of()
                : service.published(surface, publicAudience || publicVisitor(request));
        var adjusted = metrics.getIfAvailable();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(adjusted == null ? published : adjusted.withEditorialCounts(published));
    }

    private boolean publicVisitor(HttpServletRequest request) {
        return inviteGate.settings().enabled() && inviteGate.expiresAt(request) == 0;
    }
}
