package com.qingfeng.music.server.config;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionChannels;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionChannels;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionRepository;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.work.api.WorkApi;
import java.net.URI;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@Profile({"mysql", "test"})
@ConditionalOnProperty(name = "qingfeng.distribution.enabled", havingValue = "true")
class DistributionConfiguration {
    private static final Set<String> PLATFORMS = Set.of("spotify", "apple", "youtube", "amazon", "tiktok", "qq", "netease");

    @Bean
    DistributionService distributionService(JdbcTemplate jdbc, TransactionTemplate transactions,
                                            WorkApi works, MediaApi media, CoverApi covers, Environment environment,
                                            @Value("${qingfeng.distribution.prices:}") String prices,
                                            @Value("${qingfeng.distribution.payment-terms-version:}") String terms,
                                            @Value("${qingfeng.distribution.authorization-version:}") String authorization,
                                            @Value("${qingfeng.distribution.payment-terms-url:}") String termsUrl,
                                            @Value("${qingfeng.distribution.authorization-url:}") String authorizationUrl,
                                            @Value("${qingfeng.distribution.preview-enabled:false}") boolean preview) {
        if (preview) throw new IllegalStateException("Choose either formal distribution or distribution preview.");
        if (!terms.matches("[a-zA-Z0-9._-]{1,40}") || !authorization.matches("[a-zA-Z0-9._-]{1,40}")
                || terms.startsWith("preview-") || authorization.startsWith("preview-"))
            throw new IllegalStateException("Configure the formal distribution agreement versions.");
        var seen = new HashSet<String>();
        var offers = Arrays.stream(prices.split(",", -1)).map(entry -> {
            var parts = entry.strip().split("=", -1);
            if (parts.length != 2 || !PLATFORMS.contains(parts[0]) || !seen.add(parts[0])
                    || !parts[1].matches("[1-9][0-9]{0,5}"))
                throw new IllegalStateException("Configure each formal distribution price in CNY minor units.");
            return new DistributionService.Offer(parts[0], Integer.parseInt(parts[1]));
        }).toList();
        var catalog = new DistributionService.Catalog("CNY", offers, terms, authorization,
                agreementUrl(termsUrl), agreementUrl(authorizationUrl), 0);
        return new DistributionService(new JdbcDistributionRepository(jdbc, transactions), works, media, covers,
                Clock.systemUTC(), catalog, channels(jdbc, transactions, environment, catalog), false);
    }

    static DistributionChannels channels(JdbcTemplate jdbc, TransactionTemplate transactions, Environment environment,
                                         DistributionService.Catalog catalog) {
        var defaults = catalog.platforms().stream().map(offer -> new DistributionChannels.Channel(offer.id(), true,
                offer.priceMinor(), environment.getProperty("qingfeng.distribution.delivery." + offer.id() + ".recipient", "").strip()))
                .toList();
        return new DistributionChannels(new JdbcDistributionChannels(jdbc, transactions), Clock.systemUTC(), defaults);
    }

    private static String agreementUrl(String value) {
        var url = URI.create(value);
        if (!"https".equals(url.getScheme()) || url.getHost() == null || url.getUserInfo() != null)
            throw new IllegalStateException("Configure the formal distribution agreement HTTPS URLs.");
        return url.toString();
    }
}
