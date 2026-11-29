package com.qingfeng.preview;

import com.qingfeng.music.cover.api.CoverApi;
import com.qingfeng.music.generation.api.GenerationApi;
import com.qingfeng.music.media.api.MediaApi;
import com.qingfeng.music.server.payment.DistributionLocalAcceptance;
import com.qingfeng.music.work.api.WorkApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration(proxyBeanMethods = false)
public class DistributionLocalAcceptanceConfiguration {
    @Bean
    @Lazy
    DistributionLocalAcceptance distributionAcceptance(WorkApi works, GenerationApi generations, MediaApi media, CoverApi covers) {
        return new DistributionLocalAcceptance(works, generations, media, covers);
    }

    @Bean
    @Lazy
    DistributionLocalAcceptanceController distributionAcceptanceController(DistributionLocalAcceptance acceptance) {
        return new DistributionLocalAcceptanceController(acceptance);
    }
}
