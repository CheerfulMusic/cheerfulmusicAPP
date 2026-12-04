package com.qingfeng.music.infrastructure.provider;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class AiModelUsageProviderTest {
    @Test void bytePlusOfficialHostDoesNotShareTheDomesticArkGroup() {
        var reserved = new ArrayList<String>();
        try (var usage=AiModelUsage.open((provider,endpoint,estimate)->{
            reserved.add(provider);
            return ignored->{};
        })) {
            String body="{\"model\":\"offline\",\"max_tokens\":8}";
            AiModelUsage.before(URI.create("https://ark.ap-southeast.bytepluses.com/api/v3/chat/completions"),body);
            AiModelUsage.before(URI.create("https://ark.cn-beijing.volces.com/api/v3/chat/completions"),body);
            AiModelUsage.before(URI.create("https://ark.ap-southeast.bytepluses.com.example.test"),body);
        }
        assertEquals(List.of("byteplus","ark","ark"),reserved);
    }
}
