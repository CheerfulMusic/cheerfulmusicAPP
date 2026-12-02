package com.qingfeng.music.server.operations;

import com.qingfeng.music.common.exception.DomainException;
import com.qingfeng.music.server.summit.SummitRewards;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile({"mysql", "test"})
@ConditionalOnProperty(name="qingfeng.operations.enabled", havingValue="true")
@RequestMapping("/api/admin/summit-rewards")
public class SummitRewardOperationsController {
    private final OpsStaff staff;
    private final SummitRewards rewards;

    SummitRewardOperationsController(OpsStaff staff, SummitRewards rewards) {
        this.staff = staff;
        this.rewards = rewards;
    }

    public record Lookup(@NotNull @Pattern(regexp="[0-9]{6}") String code) {}
    public record Redeem(@NotNull UUID rewardId, @NotNull @Pattern(regexp="[0-9]{6}") String code,
                         @NotNull UUID requestId) {}
    public record Problem(String code, String message) {}

    @GetMapping
    public ResponseEntity<SummitRewards.Overview> overview(Authentication auth) {
        requireStaff(auth);
        return noStore(rewards.overview());
    }

    @PostMapping("/lookup")
    public ResponseEntity<SummitRewards.Reward> lookup(Authentication auth, @Valid @RequestBody Lookup input) {
        return noStore(rewards.inspect(requireStaff(auth).id(), input.code()));
    }

    @PostMapping("/redeem")
    public ResponseEntity<SummitRewards.Reward> redeem(Authentication auth, @Valid @RequestBody Redeem input) {
        return noStore(rewards.redeem(requireStaff(auth).id(), input.rewardId().toString(), input.code(), input.requestId().toString()));
    }

    private OpsStaff.Profile requireStaff(Authentication auth) {
        var employee = staff.require(auth);
        if (!employee.canRedeemSummitRewards()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return employee;
    }

    @ExceptionHandler(DomainException.class)
    ResponseEntity<Problem> problem(DomainException error) {
        int status = switch (error.code()) {
            case "SUMMIT_REWARD_RATE_LIMITED" -> 429;
            case "SUMMIT_REWARD_DISABLED", "SUMMIT_CODE_UNAVAILABLE" -> 503;
            case "SUMMIT_REWARD_CLAIMED", "SUMMIT_REQUEST_CONFLICT" -> 409;
            default -> 400;
        };
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new Problem(error.code(), error.getMessage()));
    }

    private static <T> ResponseEntity<T> noStore(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }
}
