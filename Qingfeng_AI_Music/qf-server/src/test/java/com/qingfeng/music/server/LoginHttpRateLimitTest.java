package com.qingfeng.music.server;

import com.qingfeng.music.server.security.*;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;

class LoginHttpRateLimitTest {
    private static final LoginTrafficPolicy SUMMIT=new LoginTrafficPolicy(12000,6000,3000,1200,2400,1800,3000);
    private static int request(ApiRateLimitFilter filter,String method,String path)throws Exception {
        var request=new MockHttpServletRequest(method,path);request.setRemoteAddr("203.0.113.1");
        var response=new MockHttpServletResponse();
        filter.doFilter(request,response,(q,s)->((jakarta.servlet.http.HttpServletResponse)s).setStatus(204));
        return response.getStatus();
    }
    @Test void sameVenueCanBootstrapAndCompleteAThousandLoginsWithoutExemptingOtherWrites()throws Exception {
        var filter=new ApiRateLimitFilter(Clock.systemUTC(),null,600,SUMMIT);
        for(int i=0;i<1000;i++) {
            assertEquals(204,request(filter,"GET","/api/public/invite/status"));
            assertEquals(204,request(filter,"GET","/api/public/hot-songs"));
            assertEquals(204,request(filter,"GET","/api/public/discover"));
            assertEquals(204,request(filter,"GET","/api/public/auth/native/status"));
            assertEquals(204,request(filter,"POST","/api/public/session"));
            assertEquals(204,request(filter,"POST","/api/public/auth/native/code"));
            assertEquals(204,request(filter,"POST","/api/public/auth/native/email/sign-in"));
        }
        for(int i=0;i<60;i++)assertEquals(204,request(filter,"POST","/api/other"));
        assertEquals(429,request(filter,"POST","/api/other"));
    }
    @Test void smsCallbackHasItsOwnBoundedBucketAndCannotExhaustBrowserLogin()throws Exception {
        var policy=new LoginTrafficPolicy(2,2,2,20,60,200,200);
        var filter=new ApiRateLimitFilter(Clock.systemUTC(),null,600,policy);
        for(int i=0;i<2;i++)assertEquals(204,request(filter,"POST","/api/public/auth/sms/deliver"));
        assertEquals(429,request(filter,"POST","/api/public/auth/sms/deliver"));
        for(int i=0;i<2;i++)assertEquals(204,request(filter,"POST","/api/public/auth/native/code"));
        assertEquals(429,request(filter,"POST","/api/public/auth/native/code"));
        assertEquals(204,request(filter,"GET","/api/public/auth/native/status"));
    }
    @Test void sharedStoreFailuresStillFailClosedForNewLoginBuckets()throws Exception {
        var filter=new ApiRateLimitFilter(Clock.systemUTC(),(key,limit)->{throw new IllegalStateException("offline");},600,SUMMIT);
        assertEquals(503,request(filter,"POST","/api/public/session"));
        assertEquals(503,request(filter,"POST","/api/public/auth/sms/deliver"));
    }
}
