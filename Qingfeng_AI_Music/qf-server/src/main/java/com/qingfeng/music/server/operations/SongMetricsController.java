package com.qingfeng.music.server.operations;

import com.qingfeng.music.server.operations.OperationsSongMetrics.Unavailable;
import com.qingfeng.music.server.operations.SongMetricAdjustments.Conflict;
import com.qingfeng.music.server.operations.SongMetricAdjustments.Source;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Validated
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.operations.enabled", havingValue = "true")
@RequestMapping("/api/admin/song-metrics")
public class SongMetricsController {
    private static final long MAX_COUNT = 1_000_000_000_000L;
    private final OpsStaff staff;
    private final SongMetricAdjustments metrics;
    private final OperationsSongMetrics catalog;

    SongMetricsController(OpsStaff staff, SongMetricAdjustments metrics, OperationsSongMetrics catalog) {
        this.staff = staff;
        this.metrics = metrics;
        this.catalog = catalog;
    }

    record Edit(@NotNull @Min(0) Long revision, @Min(0) @Max(MAX_COUNT) Long plays,
                @Min(0) @Max(MAX_COUNT) Long likes, Boolean reset, @NotBlank @Size(max = 240) String reason) {}
    record Problem(String message) {}

    @GetMapping
    OperationsSongMetrics.Page search(Authentication auth, @RequestParam(defaultValue = "RELEASE") Source source,
            @RequestParam(defaultValue = "") @Size(max = 100) String q,
            @RequestParam(defaultValue = "") @Size(max = 100) String owner,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        requireEditor(auth);
        return catalog.search(source, q, owner, page);
    }

    @PutMapping("/{source}/{id}")
    OperationsSongMetrics.Song change(Authentication auth, @PathVariable Source source,
            @PathVariable @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String id, @Valid @RequestBody Edit edit) {
        var employee = requireEditor(auth);
        boolean reset = Boolean.TRUE.equals(edit.reset());
        if (reset == (edit.plays() != null || edit.likes() != null))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提交新的显示数值或恢复真实计数");
        return catalog.change(source, id, edit.revision(), edit.plays(), edit.likes(), reset, employee.id(), edit.reason().strip());
    }

    @GetMapping("/{source}/{id}/history")
    List<SongMetricAdjustments.Change> history(Authentication auth, @PathVariable Source source,
            @PathVariable @Pattern(regexp = "[A-Za-z0-9_-]{1,64}") String id,
            @RequestParam(defaultValue = "0") @Min(0) @Max(1000) int page) {
        requireEditor(auth);
        return catalog.history(source, id, page);
    }

    private OpsStaff.Profile requireEditor(Authentication auth) {
        var employee = staff.require(auth);
        if (!employee.canEdit() || !employee.canPublish()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!metrics.enabled()) throw new Unavailable("当前环境尚未启用歌曲数据调整");
        return employee;
    }

    @ExceptionHandler(Unavailable.class)
    ResponseEntity<Problem> unavailable(Unavailable error) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(new Problem(error.getMessage()));
    }

    @ExceptionHandler(Conflict.class)
    ResponseEntity<Problem> conflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new Problem("歌曲计数已被其他操作更新，请重新查询"));
    }
}
