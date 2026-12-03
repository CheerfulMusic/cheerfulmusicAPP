package com.qingfeng.music.server.config;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionRepository;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.work.api.WorkApi;
import java.sql.SQLException;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
@Profile("test & !mysql")
@ConditionalOnProperty(name = "qingfeng.distribution.preview-enabled", havingValue = "true")
public class DistributionPreviewConfiguration {
    @Bean
    DistributionService distributionService(DataSource dataSource, JdbcTemplate jdbc, TransactionTemplate transactions,
                                            WorkApi works, GenerationApi generations, MediaApi media, CoverApi covers,
                                            Environment environment) throws SQLException {
        try (var connection = dataSource.getConnection()) {
            if (!connection.getMetaData().getURL().startsWith("jdbc:h2:mem:"))
                throw new IllegalStateException("Distribution simulation requires an isolated H2 memory database.");
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/distribution/V1__orders_and_payments.sql"),
                new ClassPathResource("db/distribution/V2__operations_workbench.sql"),
                new ClassPathResource("db/distribution/V3__channel_management.sql"),
                new ClassPathResource("db/distribution/V4__checkout_attempts.sql"),
                new ClassPathResource("db/distribution/V5__review_and_delivery_details.sql"),
                new ClassPathResource("db/distribution/V6__channel_refunds_and_payment_checks.sql"),
                new ClassPathResource("db/distribution/V7__cover_sources.sql"),
                new ClassPathResource("db/distribution/V8__wechat_qr_checkout.sql"),
                        new ClassPathResource("db/distribution/V9__payment_financial_events.sql")).execute(dataSource);
        var testPlatform = environment.getProperty("qingfeng.distribution.preview-usd-test-platform", "");
        var catalog = testPlatform.isBlank() ? DistributionService.previewCatalog() : DistributionService.usdPreviewCatalog(testPlatform);
        return new DistributionService(new JdbcDistributionRepository(jdbc, transactions), works, generations, media, covers, Clock.systemUTC(),
                catalog, DistributionConfiguration.channels(jdbc, transactions, environment, catalog), true);
    }
}
