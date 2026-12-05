package com.qingfeng.music.server.web.publicapi;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.config.SmsBridgeConfiguration;
import com.qingfeng.music.server.security.*;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Tests the configured website challenge path separately from the authenticated HTTP delivery connector. */
class MainlandMasLoginRoutingTest {
    private static final String CN = "+8613800123456";
    private static final String GB = "+447400123131";
    private static final String HK = "+85291234567";
    private static final String US = "+12025550123";
    private static final String SECRET = "fixture_bridge_secret_with_at_least_43_safe_characters";

    @ParameterizedTest(name="{0}")
    @CsvSource(delimiter='|',value={
        // case | MAS | website phone | Logto supports phone | legacy CN | legacy GB | international login | advertised regions
        "default off                 | false | true  | true  | false | false | true  | '-'",
        "direct MAS mainland only    | true  | true  | true  | false | false | true  | CN",
        "international switch off    | true  | true  | true  | false | false | false | CN",
        "website phone switch off    | true  | false | true  | false | false | true  | '-'",
        "upstream phone unavailable  | true  | true  | false | false | false | true  | '-'",
        "MAS with old overseas bridge| true  | true  | true  | false | true  | true  | CN",
        "old mainland bridge only    | false | true  | true  | true  | false | true  | CN",
        "old overseas bridge only    | false | true  | true  | false | true  | true  | GB",
        "old bridge with both routes | false | true  | true  | true  | true  | true  | CN,GB",
        "old overseas switch closed  | false | true  | true  | true  | true  | false | CN"
    })
    void advertisesOnlyRoutableRegionsAndEnforcesThemOnBothEntryPoints(String scenario, boolean mas,
            boolean phone, boolean providerPhone, boolean bridgeCn, boolean bridgeGb, boolean international,
            String expected) throws Exception {
        var logto=mock(LogtoNativeClient.class);
        var flow=mock(LogtoNativeClient.Interaction.class);
        when(logto.capabilities()).thenReturn(new LogtoNativeClient.Capabilities(true,true,providerPhone,true,true,providerPhone));
        when(logto.begin("SignIn")).thenReturn(flow);
        when(logto.sendCode(eq(flow),eq("phone"),anyString(),eq("SignIn"))).thenReturn("fixture-verification");
        var identity=mock(IdentityApi.class);
        when(identity.resolve(nullable(String.class))).thenReturn(Optional.of("fixture-guest"));
        var delivery=mock(SmsOtpSender.class);
        boolean bridge=bridgeCn || bridgeGb;
        try (var app=new AnnotationConfigApplicationContext()) {
            app.getEnvironment().setActiveProfiles("test");
            TestPropertyValues.of(
                "qingfeng.auth.logto.phone-enabled="+phone,
                "qingfeng.auth.logto.phone-international-enabled="+international,
                "qingfeng.auth.sms-bridge.enabled="+bridge,
                "qingfeng.auth.sms-bridge.bearer-secret="+SECRET,
                "qingfeng.auth.sms-bridge.cn.enabled="+bridgeCn,
                "qingfeng.auth.sms-bridge.international.enabled="+bridgeGb,
                "qingfeng.auth.sms-bridge.international.allowed-regions=GB"
            ).applyTo(app);
            // Omit the opt-in in legacy cases to exercise old deployment files.
            if (mas) TestPropertyValues.of("qingfeng.auth.logto.phone-mainland-mas-enabled=true").applyTo(app);
            app.register(SmsBridgeConfiguration.class,NativeAuthController.class,SmsDeliveryController.class);
            app.addBeanFactoryPostProcessor(factory -> {
                app.removeBeanDefinition("smsOtpSender");
                factory.registerSingleton("smsOtpSender",delivery);
            });
            var beans=app.getBeanFactory();
            beans.registerSingleton("nativeClient",logto);
            beans.registerSingleton("identity",identity);
            beans.registerSingleton("logtoIdentities",mock(LogtoIdentityService.class));
            beans.registerSingleton("loginLimiter",new NativeLoginRateLimiter(LoginTrafficPolicy.defaults(),Clock.systemUTC()));
            app.refresh();
            var mvc=MockMvcBuilders.standaloneSetup(app.getBean(NativeAuthController.class),app.getBean(SmsDeliveryController.class)).build();
            List<String> regions=expected.equals("-")?List.of():List.of(expected.split(","));
            mvc.perform(get("/api/public/auth/native/status"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.phoneAllowedRegions",equalTo(regions)))
                .andExpect(jsonPath("$.phoneEnabled").value(!regions.isEmpty()))
                .andExpect(jsonPath("$.phoneInternationalEnabled").value(regions.contains("GB")));
            boolean unavailable=mas && phone && !providerPhone;
            assertWebsiteSend(mvc,logto,flow,CN,regions.contains("CN"),unavailable);
            assertWebsiteSend(mvc,logto,flow,GB,regions.contains("GB"),false);
            assertWebsiteSend(mvc,logto,flow,HK,false,false);
            assertWebsiteSend(mvc,logto,flow,US,false,false);
            verifyNoInteractions(delivery);
            assertCallback(mvc,delivery,CN,bridge,phone && bridgeCn);
            assertCallback(mvc,delivery,GB,bridge,phone && bridgeGb && international);
        }
    }

    private void assertWebsiteSend(MockMvc mvc, LogtoNativeClient logto, LogtoNativeClient.Interaction flow,
            String number, boolean allowed, boolean providerUnavailable) throws Exception {
        var result=mvc.perform(post("/api/public/auth/native/code").contentType("application/json")
            .content("{\"channel\":\"phone\",\"identifier\":\""+number+"\",\"purpose\":\"sign-in\"}"));
        if (allowed) result.andExpect(status().isOk()).andExpect(jsonPath("$.sent").value(true));
        else if (providerUnavailable) result.andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("LOGIN_UNAVAILABLE"));
        else result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("LOGIN_REGION_UNAVAILABLE"));
        verify(logto,times(allowed?1:0)).sendCode(flow,"phone",number,"SignIn");
    }

    private void assertCallback(MockMvc mvc,SmsOtpSender delivery,String number,boolean bridge,boolean allowed) throws Exception {
        var result=mvc.perform(post("/api/public/auth/sms/deliver").contentType("application/json").header("Authorization","Bearer "+SECRET)
            .content("{\"to\":\""+number+"\",\"type\":\"SignIn\",\"payload\":{\"code\":\"123456\"}}"));
        if (!bridge) result.andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("SMS_DELIVERY_UNAVAILABLE"));
        else if (!allowed) result.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SMS_REGION_UNAVAILABLE"));
        else result.andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        verify(delivery,times(allowed?1:0)).send(number.substring(1),"123456");
    }
}
