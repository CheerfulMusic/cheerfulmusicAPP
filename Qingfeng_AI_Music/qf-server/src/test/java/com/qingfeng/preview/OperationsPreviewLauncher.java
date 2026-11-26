package com.qingfeng.preview;

import com.qingfeng.music.server.MusicApplication;
import com.qingfeng.music.server.operations.OperationsPreviewFixture;
import java.nio.file.Path;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;

/** Shared employee and creator preview. All writes go to the same isolated H2 database. */
public final class OperationsPreviewLauncher {
    private OperationsPreviewLauncher() {}

    public static void main(String[] args) {
        if (args.length < 1 || args.length > 2)
            throw new IllegalArgumentException("Pass the public/media directory and optionally a loopback server port.");
        int port = args.length == 2 ? Integer.parseInt(args[1]) : 18082;
        var context = new SpringApplicationBuilder(MusicApplication.class, DistributionPreviewLauncher.Fixture.class,
                OperationsPreviewFixture.class).run(
                "--spring.config.location=classpath:/", "--spring.profiles.active=test",
                "--spring.datasource.url=jdbc:h2:mem:operations_preview;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "--spring.datasource.username=sa", "--spring.datasource.password=",
                "--server.address=127.0.0.1", "--server.port=" + port,
                "--spring.servlet.multipart.max-request-size=26MB",
                "--qingfeng.invite-gate.enabled=false", "--qingfeng.distribution.preview-enabled=true",
                "--qingfeng.operations.enabled=true",
                "--qingfeng.distribution.preview-media-directory=" + Path.of(args[0]).toAbsolutePath());
        OperationsPreviewFixture.grantChannelManagement(context.getBean(JdbcTemplate.class));
    }
}
