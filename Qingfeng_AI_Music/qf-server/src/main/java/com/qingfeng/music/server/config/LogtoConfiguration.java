package com.qingfeng.music.server.config;

import com.qingfeng.music.identity.api.IdentityApi;
import com.qingfeng.music.server.security.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.Set;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;

@Configuration(proxyBeanMethods=false)
@Profile({"mysql","test"})
@ConditionalOnProperty(prefix="qingfeng.auth.logto",name="enabled",havingValue="true")
public class LogtoConfiguration {
    @Bean LogtoNativeClient logtoNativeClient(LogtoOAuthFlow flow, JwtDecoderFactory<ClientRegistration> decoders){
        return new LogtoNativeClient(flow,decoders);
    }
    /** Logto signs ID tokens with ES384; legacy Google sign-in still uses RS256. */
    @Bean JwtDecoderFactory<ClientRegistration> idTokenDecoderFactory(){
        var factory=new OidcIdTokenDecoderFactory();
        factory.setJwsAlgorithmResolver(client->Set.of("logto","logto-local").contains(client.getRegistrationId())
            ?SignatureAlgorithm.ES384:SignatureAlgorithm.RS256);
        return factory;
    }
    @Bean LogtoOAuthFlow logtoOAuthFlow(IdentityApi identity,LogtoIdentityService identities,LogtoSubjectBridge bridge,
        @Value("${qingfeng.auth.logto.issuer:}")String issuer,
        @Value("${qingfeng.auth.logto.client-id:}")String clientId,
        @Value("${qingfeng.auth.logto.client-secret:}")String clientSecret,
        @Value("${qingfeng.auth.logto.redirect-uri:https://cheerfulmusic.com/api/public/auth/logto/callback}")String redirectUri,
        @Value("${qingfeng.auth.logto.apple-idp-name:}")String appleIdpName,Environment env,
        ObjectProvider<LogtoAccountRouter> routers){
        LogtoOAuthFlow.HostedCloudSignIn hosted = env.getProperty(ROUTING+"registration-rollout-enabled",Boolean.class,false)
            ? (token,browser,source,subject,email,phone,name) ->
                routers.getObject().signInHostedCloud(token,browser,source,subject,email,phone,name)
            : null;
        return new LogtoOAuthFlow(identity,identities,issuer,clientId,clientSecret,redirectUri,appleIdpName,bridge,
            env.getProperty(ROUTING+"enabled",Boolean.class,false),hosted);
    }

    private static final String ROUTING="qingfeng.auth.logto.routing.";

    @Bean @ConditionalOnProperty(prefix="qingfeng.auth.logto.routing",name="registration-rollout-enabled",havingValue="true")
    NewRegistrationRollout newRegistrationRollout(Environment env,StringRedisTemplate redis) {
        if(!env.getProperty(ROUTING+"enabled",Boolean.class,false)
            || env.getProperty(ROUTING+"canary-mode",Boolean.class,false)
            || !env.getProperty("qingfeng.auth.shared-state-enabled",Boolean.class,false))
            throw new IllegalStateException("Registration rollout requires routed login and shared login state");
        return NewRegistrationRollout.connect(redis,env.getRequiredProperty(ROUTING+"registration-rollout-redis-username"),
            env.getRequiredProperty(ROUTING+"registration-rollout-redis-password"));
    }

    @Bean @ConditionalOnProperty(prefix="qingfeng.auth.logto.routing",name="canary-mode",havingValue="true")
    LogtoCanary logtoCanary(Environment env,ObjectProvider<StringRedisTemplate> redis) {
        if (env.getProperty(ROUTING+"enabled",Boolean.class,false))
            throw new IllegalStateException("Logto canary and full routing are mutually exclusive");
        String emails = env.getRequiredProperty(ROUTING+"canary-emails");
        if (!env.getProperty(ROUTING+"canary-active",Boolean.class,false)) return new LogtoCanary(emails,null,null);
        var backend = redis.getObject();
        var state = new SharedLoginState(backend,env.getRequiredProperty(ROUTING+"canary-state-key"));
        var lease = LogtoCanaryLease.connect(backend,env.getRequiredProperty(ROUTING+"canary-lease-id"),
            env.getRequiredProperty(ROUTING+"canary-lease-redis-username"),
            env.getRequiredProperty(ROUTING+"canary-lease-redis-password"));
        try {
            return new LogtoCanary(emails,state,lease);
        } catch (RuntimeException failure) {
            lease.close();
            throw failure;
        }
    }

    @Bean @Lazy
    @ConditionalOnExpression("${qingfeng.auth.logto.routing.enabled:false} || "
        + "(${qingfeng.auth.logto.routing.canary-mode:false} && ${qingfeng.auth.logto.routing.canary-active:false})")
    LogtoAccountRouter logtoAccountRouter(Environment env,JdbcTemplate db,TransactionTemplate tx,
            LogtoIdentityService identities,LogtoSubjectBridge bridge,JwtDecoderFactory<ClientRegistration> decoders,
            ObjectProvider<StringRedisTemplate> redis,ObjectProvider<LogtoCanary> canary,
            ObjectProvider<NewRegistrationRollout> enrollment) {
        String cloud=env.getRequiredProperty("qingfeng.auth.logto.issuer");
        String local=env.getRequiredProperty(ROUTING+"local-issuer");
        if(cloud.equals(local))throw new IllegalStateException("Logto routing requires distinct issuers");
        String redirect=env.getProperty("qingfeng.auth.logto.redirect-uri","https://cheerfulmusic.com/api/public/auth/logto/callback");
        var localClient=LogtoNativeClient.forLocal(local,env.getRequiredProperty(ROUTING+"local-client-id"),
            env.getRequiredProperty(ROUTING+"local-client-secret"),redirect,bridge,decoders);
        var rollout=enrollment.getIfAvailable();
        return new LogtoAccountRouter(cloud,local,directory(env,"cloud",cloud,true,cloudPolicy(env,redis)),
            directory(env,"local",local,false,null),
            db,tx,identities,bridge,localClient,
            env.getRequiredProperty(ROUTING+"contact-hmac-key"),
            env.getProperty(ROUTING+"historical-phone-coverage-confirmed",Boolean.class,false),
            env.getProperty(ROUTING+"registration-enabled",Boolean.class,false),
            env.getProperty(ROUTING+"canary-recovery-pin",""),canary.getIfAvailable(),
            rollout==null?hash->"":rollout::allowedRevision);
    }

    private static LogtoDirectory.CloudPolicy cloudPolicy(Environment env,ObjectProvider<StringRedisTemplate> redis) {
        boolean canary=env.getProperty(ROUTING+"canary-mode",Boolean.class,false);
        if(!canary&&!env.getProperty(ROUTING+"registration-rollout-enabled",Boolean.class,false)
            &&!env.getProperty(ROUTING+"cloud-management-shared",Boolean.class,false))return null;
        var template=redis.getObject();
        return new LogtoDirectory.CloudPolicy(template,new SharedLoginState(template,
            env.getRequiredProperty(ROUTING+"cloud-management-state-key")),
            env.getProperty(ROUTING+"cloud-management-requests-per-second",Integer.class,12),
            env.getProperty(ROUTING+"cloud-management-burst",Integer.class,80),
            env.getProperty(ROUTING+"cloud-management-max-wait-ms",Integer.class,750),
            env.getProperty(ROUTING+"cloud-management-batch-email-lookups",Boolean.class,false));
    }

    private LogtoAccountRouter.Directory directory(Environment env,String source,String issuer,boolean cloud,
                                                   LogtoDirectory.CloudPolicy policy) {
        String prefix=ROUTING+source+"-management-";
        return LogtoDirectory.configured(issuer,env.getRequiredProperty(prefix+"client-id"),
            env.getRequiredProperty(prefix+"client-secret"),cloud,policy);
    }
}
