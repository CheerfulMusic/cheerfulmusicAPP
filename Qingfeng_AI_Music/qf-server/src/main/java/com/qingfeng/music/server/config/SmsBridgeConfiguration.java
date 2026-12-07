package com.qingfeng.music.server.config;

import com.qingfeng.music.server.security.*;
import com.aliyuncs.DefaultAcsClient;
import java.time.Clock;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods=false) @Profile({"mysql","test"})
public class SmsBridgeConfiguration {
    @Bean SmsDestinationPolicy smsDestinationPolicy(Environment env){
        String prefix="qingfeng.auth.sms-bridge.";
        boolean phone = env.getProperty("qingfeng.auth.logto.phone-enabled", Boolean.class, false);
        boolean mainlandMas = env.getProperty("qingfeng.auth.logto.phone-mainland-mas-enabled", Boolean.class, false);
        boolean internationalLogin = env.getProperty("qingfeng.auth.logto.phone-international-enabled", Boolean.class, false);
        boolean bridge = env.getProperty(prefix + "enabled", Boolean.class, false);
        boolean mainland = env.getProperty(prefix + "cn.enabled", Boolean.class, false);
        boolean international = env.getProperty(prefix + "international.enabled", Boolean.class, false);
        String regions = value(env, prefix + "international.allowed-regions");
        if (env.getProperty("qingfeng.auth.logto.routing.enabled", Boolean.class, false)) {
            regions = java.util.Arrays.stream(regions.split(",")).map(String::trim)
                .filter("GB"::equals).findFirst().orElse("");
        }
        SmsDestinationPolicy policy = new SmsDestinationPolicy(phone, internationalLogin, bridge, mainland, international, regions, mainlandMas);
        if (phone && policy.availableRegions(phone, internationalLogin).isEmpty()) {
            org.slf4j.LoggerFactory.getLogger(SmsBridgeConfiguration.class).warn(
                "SMS sign-in has no available destinations: sms-bridge.enabled={}, cn.enabled={}, "
                    + "international.enabled={}, international.allowed-regions={}, logto.phone-international-enabled={}",
                bridge, mainland, international, regions, internationalLogin);
        }
        return policy;
    }
    @Bean(destroyMethod="close") SmsOtpSender smsOtpSender(Environment env,SmsDestinationPolicy destinations){
        String prefix="qingfeng.auth.sms-bridge.";
        if(!env.getProperty(prefix+"enabled",Boolean.class,false))return (phone,code)->{throw new IllegalStateException("SMS delivery unavailable");};
        boolean overseas=env.getProperty(prefix+"international.enabled",Boolean.class,false),cn=env.getProperty(prefix+"cn.enabled",Boolean.class,false);
        if(!overseas&&!cn)throw new IllegalStateException("No SMS delivery provider configured");
        DefaultAcsClient international=overseas?AliyunSmsOtpSender.client("ap-southeast-1",value(env,prefix+"international.access-key-id"),value(env,prefix+"international.access-key-secret")):null;
        DefaultAcsClient mainland=cn?AliyunSmsOtpSender.client("cn-hangzhou",value(env,prefix+"cn.access-key-id"),value(env,prefix+"cn.access-key-secret")):null;
        return new AliyunSmsOtpSender(international,mainland,value(env,prefix+"international.sender-id"),env.getProperty(prefix+"international.channel-id",""),value(env,prefix+"cn.sign-name"),value(env,prefix+"cn.template-code"),destinations,
            new AliyunSmsOtpSender.UsRoute(value(env,prefix+"international.sender-id-us"),value(env,prefix+"international.channel-id-us")));
    }
    @Bean SmsBridgeService smsBridgeService(Environment env,SmsOtpSender sender,SmsDestinationPolicy destinations,
            org.springframework.beans.factory.ObjectProvider<RedisLoginAdmission> shared){
        String p="qingfeng.auth.sms-bridge.";
        return new SmsBridgeService(env.getProperty(p+"enabled",Boolean.class,false),value(env,p+"bearer-secret"),sender,
            env.getProperty(p+"hourly-limit",Integer.class,200),env.getProperty(p+"ip-hourly-limit",Integer.class,50),Clock.systemUTC(),destinations,shared.getIfAvailable());
    }
    private static String value(Environment env,String key){return env.getProperty(key,"");}
}
