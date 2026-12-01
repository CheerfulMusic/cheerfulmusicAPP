package com.qingfeng.music.server.summit;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.CreatorSessionFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile({"mysql", "test"})
public class SummitGateAccess {
    private final SummitParticipation summit;
    private final IdentityApi identity;

    public SummitGateAccess(SummitParticipation summit, IdentityApi identity) {
        this.summit = summit;
        this.identity = identity;
    }

    public boolean hasPendingScan(HttpServletRequest request) {
        return summit.hasPendingScan(SummitController.ticket(request));
    }

    public boolean hasSignedInParticipant(HttpServletRequest request) {
        String token = CreatorSessionFilter.token(request);
        return token != null && identity.resolve(token).filter(summit::hasParticipant).isPresent();
    }
}
