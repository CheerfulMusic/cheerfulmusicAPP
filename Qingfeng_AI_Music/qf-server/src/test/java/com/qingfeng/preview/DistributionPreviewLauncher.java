package com.qingfeng.preview;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionOrder;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.MusicApplication;
import com.qingfeng.music.server.security.CreatorPrincipal;
import com.qingfeng.music.work.api.WorkApi;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.List;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** Local browser preview. This class and its sample endpoint are absent from the server JAR. */
public final class DistributionPreviewLauncher {
    private DistributionPreviewLauncher() {}

    public static void main(String[] args) {
        if (args.length < 1 || args.length > 2)
            throw new IllegalArgumentException("Pass the repository's public/media directory and optionally the preview port.");
        int port = args.length == 2 ? Integer.parseInt(args[1]) : 18080;
        new SpringApplicationBuilder(MusicApplication.class, Fixture.class).run(
                "--spring.config.location=classpath:/", "--spring.profiles.active=test",
                "--spring.datasource.url=jdbc:h2:mem:distribution_preview;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--server.address=127.0.0.1", "--server.port=" + port,
                "--spring.servlet.multipart.max-request-size=26MB",
                "--qingfeng.invite-gate.enabled=false", "--qingfeng.distribution.preview-enabled=true",
                "--qingfeng.distribution.preview-media-directory=" + Path.of(args[0]).toAbsolutePath());
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Fixture {
        @Bean
        SampleRecordings sampleRecordings(WorkApi works, MediaApi media, CoverApi covers, JdbcTemplate jdbc,
                                          DistributionService distribution,
                                          @Value("${qingfeng.distribution.preview-media-directory}") Path sampleDirectory) {
            return new SampleRecordings(works, media, covers, jdbc, distribution, sampleDirectory);
        }
    }

    @RestController
    record SampleRecordings(WorkApi works, MediaApi media, CoverApi covers, JdbcTemplate jdbc,
                            DistributionService distribution, Path sampleDirectory) {
        record OwnedOrder(@NotBlank @Size(max = 64) String workId, @NotBlank @Size(max = 64) String assetId,
                          @NotBlank @Size(max = 200) String title, @Positive Integer version,
                          @Size(max = 64) String coverId, @NotEmpty @Size(max = DistributionService.MAX_PLATFORMS) List<@NotBlank String> platforms,
                          @NotNull @Pattern(regexp = "[0-9a-fA-F-]{36}") String requestKey,
                          @NotBlank @Size(max = 40) String termsVersion, @PositiveOrZero Long catalogRevision) {}

        @PostMapping(path = "/api/app/distribution/preview-owned-orders", consumes = "multipart/form-data")
        DistributionOrder createOwned(@AuthenticationPrincipal CreatorPrincipal creator,
                                      @Valid @RequestPart("order") OwnedOrder order,
                                      @RequestPart("audio") MultipartFile audio,
                                      @RequestPart(value = "cover", required = false) MultipartFile cover) throws IOException {
            var recording = new DistributionOrder.Recording(order.workId(), order.assetId(), order.title(),
                    order.version(), order.coverId());
            try (var recordingStream = audio.getInputStream(); var coverStream = cover == null ? null : cover.getInputStream()) {
                return distribution.createPreviewCopy(creator.id(), order.requestKey(), recording, order.platforms(),
                        order.termsVersion(), order.catalogRevision(), recordingStream, coverStream);
            }
        }

        @PostMapping("/api/app/distribution/preview-songs")
        synchronized DistributionService.Songs seed(@AuthenticationPrincipal CreatorPrincipal creator) throws IOException {
            String owner = creator.id();
            sample(owner, "凌晨的花园", "sample-love-v2-preview-128.mp3", "explore-instrumental-v1.jpg");
            sample(owner, "沿海公路", "sample-ocean-travel-v2-preview-128.mp3", "explore-rock-v1.jpg");
            return distribution.songs(owner, null, 0);
        }

        private void sample(String owner, String title, String song, String artwork) throws IOException {
            String key = UUID.nameUUIDFromBytes(("distribution-preview:" + owner + ":" + title).getBytes(StandardCharsets.UTF_8)).toString();
            var work = works.create(owner, new WorkApi.Draft("", "", "发行流程的本地预览作品", "", "", title), key);
            if (media.list(owner, work.id()).isEmpty()) {
                try (var audio = Files.newInputStream(sampleDirectory.resolve(song))) {
                    var asset = media.importAudio(owner, work.id(), audio);
                    jdbc.update("UPDATE media_asset SET origin='GENERATED' WHERE id=?", asset.id());
                }
            }
            var state = covers.state(owner, work.id());
            if (state.currentCoverId() == null) {
                try (var image = Files.newInputStream(sampleDirectory.resolve(artwork))) {
                    var cover = covers.upload(owner, work.id(), image);
                    covers.select(owner, work.id(), cover.id(), state.version());
                }
            }
        }
    }
}
