package com.qingfeng.music.server.web.publicapi;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class NativeAuthAvailabilityTest {
    @SuppressWarnings("unchecked")
    @Test void providerOutageReturnsRetryableFailureInsteadOfDisabledChannels()throws Exception {
        ObjectProvider<LogtoNativeClient> clients=mock(ObjectProvider.class);
        var client=mock(LogtoNativeClient.class);
        when(clients.getIfAvailable()).thenReturn(client);
        when(client.capabilities()).thenThrow(new IllegalStateException("provider unavailable"));
        var controller=new NativeAuthController(clients,mock(IdentityApi.class),mock(LogtoIdentityService.class),new SmsDestinationPolicy(false,false,false,false,false,""),new NativeLoginRateLimiter(LoginTrafficPolicy.defaults(),java.time.Clock.systemUTC()),true,true,true,"issuer");
        MockMvcBuilders.standaloneSetup(controller).build().perform(get("/api/public/auth/native/status"))
            .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("LOGIN_UNAVAILABLE"));
    }
    @SuppressWarnings("unchecked")
    @Test void missingPhoneRegistrationCapabilityDoesNotBlockExistingPhoneLogin()throws Exception {
        ObjectProvider<LogtoNativeClient> clients=mock(ObjectProvider.class);
        ObjectProvider<LogtoAccountRouter> routers=mock(ObjectProvider.class);
        var cloud=mock(LogtoNativeClient.class);var local=mock(LogtoNativeClient.class);
        var router=mock(LogtoAccountRouter.class);var identity=mock(IdentityApi.class);
        var fresh=new LogtoAccountRouter.Choice(LogtoAccountRouter.Kind.NEW,"local",null,null,null);
        var existing=new LogtoAccountRouter.Choice(LogtoAccountRouter.Kind.CLOUD,"cloud","subject","owner","subject");
        when(clients.getIfAvailable()).thenReturn(cloud);
        when(routers.getIfAvailable()).thenReturn(router);
        when(identity.resolve(nullable(String.class))).thenReturn(Optional.of("guest"));
        when(router.resolveForCode(any(),eq(false))).thenReturn(fresh,existing);
        when(router.client(fresh,cloud)).thenReturn(local);
        when(router.client(existing,cloud)).thenReturn(cloud);
        when(local.capabilities()).thenReturn(new LogtoNativeClient.Capabilities(true,true,false,true,true,false));
        when(cloud.capabilities()).thenReturn(new LogtoNativeClient.Capabilities(true,true,true,true,true,true));
        when(cloud.begin("SignIn")).thenReturn(mock(LogtoNativeClient.Interaction.class));
        when(cloud.sendCode(any(),eq("phone"),anyString(),eq("SignIn"))).thenReturn("verification");
        var controller=new NativeAuthController(clients,identity,mock(LogtoIdentityService.class),
            new SmsDestinationPolicy(true,false,false,false,false,"",true),
            new NativeLoginRateLimiter(LoginTrafficPolicy.defaults(),java.time.Clock.systemUTC()),true,true,false,"cloud");
        controller.useAccountRouting(routers,mock(ObjectProvider.class));
        var mvc=MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(post("/api/public/auth/native/code").contentType("application/json")
            .content("""
                {"channel":"phone","identifier":"+8613800123456","purpose":"sign-in"}
                """))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("LOGIN_PHONE_REGISTRATION_UNAVAILABLE"));
        verify(local,never()).begin(anyString());
        mvc.perform(post("/api/public/auth/native/code").contentType("application/json")
            .content("""
                {"channel":"phone","identifier":"+8613900123456","purpose":"sign-in"}
                """))
            .andExpect(status().isOk()).andExpect(jsonPath("$.sent").value(true));
    }

    @SuppressWarnings("unchecked")
    @Test void hourlyThrottleReportsRemainingHourInsteadOfOneMinute()throws Exception {
        ObjectProvider<LogtoNativeClient> clients=mock(ObjectProvider.class);
        var client=mock(LogtoNativeClient.class);var identity=mock(IdentityApi.class);
        when(clients.getIfAvailable()).thenReturn(client);
        when(identity.resolve(nullable(String.class))).thenReturn(Optional.of("guest"));
        when(client.capabilities()).thenReturn(new LogtoNativeClient.Capabilities(true,true,true,true,true,true));
        when(client.begin(anyString())).thenReturn(mock(LogtoNativeClient.Interaction.class));
        when(client.sendCode(any(),anyString(),anyString(),anyString())).thenReturn("verification");
        var clock=mock(java.time.Clock.class);
        var now=new java.util.concurrent.atomic.AtomicLong(1_000_000L);
        when(clock.millis()).thenAnswer(ignored->now.get());
        var limiter=new NativeLoginRateLimiter(LoginTrafficPolicy.defaults(),clock);
        var controller=new NativeAuthController(clients,identity,mock(LogtoIdentityService.class),new SmsDestinationPolicy(false,false,false,false,false,""),limiter,true,true,true,"issuer");
        var mvc=MockMvcBuilders.standaloneSetup(controller).build();
        for(int i=0;i<5;i++) {
            mvc.perform(post("/api/public/auth/native/code").contentType("application/json").content("{\"channel\":\"email\",\"identifier\":\"test@example.test\",\"purpose\":\"register\"}"))
                .andExpect(status().isOk());
            now.addAndGet(61_000);
        }
        var result=mvc.perform(post("/api/public/auth/native/code").contentType("application/json").content("{\"channel\":\"email\",\"identifier\":\"test@example.test\",\"purpose\":\"register\"}"))
            .andExpect(status().isTooManyRequests()).andReturn();
        long retry=Long.parseLong(result.getResponse().getHeader("Retry-After"));
        assertTrue(retry>=3295&&retry<=3300,"Expected remaining hourly window, got "+retry);
    }
}
