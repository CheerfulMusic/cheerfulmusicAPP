package com.qingfeng.music.server.web;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MusicEventPageTest {
    @Test void forwardsThePublicSummitUrlToTheSpa() throws Exception {
        MockMvcBuilders.standaloneSetup(new WebPageController(Optional.empty())).build()
                .perform(get("/newyork?from=qr"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("/index.html"));
    }
}
