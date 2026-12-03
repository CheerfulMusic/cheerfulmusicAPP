package com.qingfeng.music.server.summit;

import com.qingfeng.music.server.security.CreatorPrincipal;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@Validated
@Profile({"mysql", "test"})
@RequestMapping("/api/app/summit/reward")
public class SummitRewardController {
    private final SummitRewards rewards;
    private final SummitCertificates certificates;
    public SummitRewardController(SummitRewards rewards, SummitCertificates certificates) { this.rewards = rewards; this.certificates = certificates; }

    public record CertificateStatus(SummitCertificates.Certificate certificate) {}
    @GetMapping("/certificate")
    public ResponseEntity<CertificateStatus> certificate(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(required=false) @Size(max=36) String work) {
        return noStore(new CertificateStatus(certificates.status(creator.id(), work)));
    }

    @PostMapping("/certificate-acknowledge")
    public ResponseEntity<Acknowledgment> acknowledgeCertificate(@AuthenticationPrincipal CreatorPrincipal creator) {
        return noStore(new Acknowledgment(certificates.acknowledge(creator.id())));
    }

    @GetMapping
    public ResponseEntity<SummitRewards.Reward> status(@AuthenticationPrincipal CreatorPrincipal creator,
            @RequestParam(required=false) @Size(max=36) String work) {
        return noStore(rewards.status(creator.id(), work));
    }

    public record Acknowledgment(boolean show) {}

    @PostMapping("/acknowledge")
    public ResponseEntity<Acknowledgment> acknowledge(@AuthenticationPrincipal CreatorPrincipal creator) {
        return noStore(new Acknowledgment(rewards.acknowledge(creator.id())));
    }

    @PostMapping("/code")
    public ResponseEntity<SummitRewards.PickupCode> issueCode(@AuthenticationPrincipal CreatorPrincipal creator) {
        return noStore(rewards.issueCode(creator.id()));
    }

    private static <T> ResponseEntity<T> noStore(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
