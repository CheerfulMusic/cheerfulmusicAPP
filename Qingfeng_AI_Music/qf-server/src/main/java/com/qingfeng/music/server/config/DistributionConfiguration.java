package com.qingfeng.music.server.config;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.distribution.DistributionChannels;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionChannels;
import com.qingfeng.music.infrastructure.persistence.distribution.JdbcDistributionRepository;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.work.api.WorkApi;
import java.net.URI;
import java.time.Clock;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@Profile({"mysql", "test"})
@ConditionalOnExpression("${qingfeng.distribution.enabled:false} or "
        + "(${qingfeng.operations.enabled:false} and ${qingfeng.distribution.review-enabled:false})")
class DistributionConfiguration {

    @Bean
    DistributionService distributionService(JdbcTemplate jdbc, TransactionTemplate transactions,
                                            WorkApi works, GenerationApi generations, MediaApi media, CoverApi covers, Environment environment,
                                            @Value("${qingfeng.distribution.prices:}") String prices,
                                            @Value("${qingfeng.distribution.multichannel.usd-prices:}") String usdPrices,
                                            @Value("${qingfeng.distribution.payment-terms-version:" + DistributionService.SERVICE_AGREEMENT + "}") String terms,
                                            @Value("${qingfeng.distribution.authorization-version:" + DistributionService.SERVICE_AUTHORIZATION + "}") String authorization,
                                            @Value("${qingfeng.distribution.payment-terms-url:}") String termsUrl,
                                            @Value("${qingfeng.distribution.authorization-url:}") String authorizationUrl,
                                            @Value("${qingfeng.distribution.preview-enabled:false}") boolean preview) {
        if (preview) throw new IllegalStateException("Choose either formal distribution or distribution preview.");
        if (!terms.matches("[a-zA-Z0-9._-]{1,40}") || !authorization.matches("[a-zA-Z0-9._-]{1,40}")
                || terms.startsWith("preview-") || authorization.startsWith("preview-"))
            throw new IllegalStateException("Configure the formal distribution agreement versions.");
        var cnyOverrides = parsePrices(prices);
        var usdOverrides = parsePrices(usdPrices);
        var offers = DistributionService.standardOffers().stream()
                .filter(offer -> cnyOverrides.isEmpty() || cnyOverrides.containsKey(offer.id()))
                .map(offer -> new DistributionService.Offer(offer.id(),
                        cnyOverrides.getOrDefault(offer.id(), offer.priceMinor()),
                        usdOverrides.getOrDefault(offer.id(), offer.usdPriceMinor()))).toList();
        var catalog = new DistributionService.Catalog("CNY", offers, terms, authorization,
                DistributionService.SERVICE_AGREEMENT.equals(terms) ? null : agreementUrl(termsUrl),
                DistributionService.SERVICE_AUTHORIZATION.equals(authorization) ? null : agreementUrl(authorizationUrl), 0);
        return new DistributionService(new JdbcDistributionRepository(jdbc, transactions), works, generations, media, covers,
                Clock.systemUTC(), catalog, channels(jdbc, transactions, environment, catalog), false);
    }

    static DistributionChannels channels(JdbcTemplate jdbc, TransactionTemplate transactions, Environment environment,
                                         DistributionService.Catalog catalog) {
        var defaults = catalog.platforms().stream().map(offer -> new DistributionChannels.Channel(offer.id(), true,
                offer.priceMinor(), environment.getProperty("qingfeng.distribution.delivery." + offer.id() + ".recipient", "").strip(), offer.usdPriceMinor()))
                .toList();
        return new DistributionChannels(new JdbcDistributionChannels(jdbc, transactions), Clock.systemUTC(), defaults);
    }

    private static Map<String, Integer> parsePrices(String configured) {
        var prices = new LinkedHashMap<String, Integer>();
        if (configured.isBlank()) return prices;
        Arrays.stream(configured.split(",", -1)).map(entry -> entry.strip().split("=", -1)).forEach(parts -> {
            if (parts.length != 2 || !DistributionService.PLATFORM_IDS.contains(parts[0])
                    || !parts[1].matches("[1-9][0-9]{0,5}") || prices.putIfAbsent(parts[0], Integer.parseInt(parts[1])) != null)
                throw new IllegalStateException("Configure unique distribution prices in minor units.");
        });
        return prices;
    }

    private static String agreementUrl(String value) {
        var url = URI.create(value);
        if (!"https".equals(url.getScheme()) || url.getHost() == null || url.getUserInfo() != null)
            throw new IllegalStateException("Configure the formal distribution agreement HTTPS URLs.");
        return url.toString();
    }
}
