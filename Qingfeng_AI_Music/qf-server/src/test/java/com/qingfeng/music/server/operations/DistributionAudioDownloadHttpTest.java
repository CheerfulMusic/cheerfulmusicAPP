package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionOrder.Attachment;
import com.qingfeng.music.distribution.DistributionOrder.FileKind;
import com.qingfeng.music.distribution.DistributionRepository.Binary;
import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.server.exception.GlobalExceptionHandler;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DistributionAudioDownloadHttpTest {
    @TempDir Path temp;

    @Test void missingEncoderReturnsAUsefulJsonErrorWhileOriginalMp3StillDownloads() throws Exception {
        var auth=UsernamePasswordAuthenticationToken.authenticated("reviewer","",List.of());
        var staff=mock(OpsStaff.class);
        when(staff.require(auth)).thenReturn(new OpsStaff.Profile("reviewer","reviewer",false,false,false,true));
        var service=mock(DistributionService.class);
        byte[] mp3={'I','D','3',0,0,0};
        when(service.previewReviewFile("order",1,FileKind.AUDIO)).thenReturn(new Binary(new Attachment("song","audio/mpeg"),mp3));
        var env=new MockEnvironment().withProperty("qingfeng.media.staging-directory",temp.toString())
                .withProperty("qingfeng.video.ffmpeg",temp.resolve("missing-ffmpeg").toString());
        var controller=new DistributionReviewController(staff,Optional.of(service),Optional.empty(),env,new ObjectMapper(),null,null);
        var advice=new GlobalExceptionHandler(new DefaultListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
        var mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advice).build();
        String url="/api/admin/distribution/orders/order/files/AUDIO?submission=1&download=true&format=";
        mvc.perform(get(url+"wav").principal(auth))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("AUDIO_ENCODER_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("服务器音频转换服务尚未就绪，请联系管理员。原格式下载仍可使用。"))
                .andExpect(header().doesNotExist("Content-Disposition"));
        mvc.perform(get(url+"mp3").principal(auth))
                .andExpect(status().isOk()).andExpect(content().contentType("audio/mpeg"))
                .andExpect(content().bytes(mp3))
                .andExpect(header().string("Content-Disposition",org.hamcrest.Matchers.containsString("release-audio.mp3")));
    }
}
