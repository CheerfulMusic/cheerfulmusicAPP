package com.qingfeng.music.server.invite;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;

class InviteVenueAdmissionTest {
    @Test void validAttendeesSharingWifiDoNotConsumeTheFailedGuessAllowance() {
        var settings=new InviteGateSettings(true,List.of("SUMMIT-FIXTURE-INVITATION"),"fixture-signing-key-with-more-than-32-characters",Duration.ofDays(7),3,false);
        var controller=new InviteGateController(new InviteGateService(settings));
        var request=new MockHttpServletRequest();request.setRemoteAddr("203.0.113.1");
        for(int i=0;i<1000;i++)assertEquals(200,controller.enter(request,new InviteGateController.Invitation("SUMMIT-FIXTURE-INVITATION")).getStatusCode().value());
        for(int i=0;i<3;i++)assertEquals(403,controller.enter(request,new InviteGateController.Invitation("wrong")).getStatusCode().value());
        assertEquals(429,controller.enter(request,new InviteGateController.Invitation("wrong")).getStatusCode().value());
        assertEquals(429,controller.enter(request,new InviteGateController.Invitation("SUMMIT-FIXTURE-INVITATION")).getStatusCode().value());
        assertEquals(429,controller.enter(request,new InviteGateController.Invitation("wrong")).getStatusCode().value());
    }
}
