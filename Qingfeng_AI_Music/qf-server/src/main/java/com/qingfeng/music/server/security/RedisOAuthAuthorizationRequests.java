package com.qingfeng.music.server.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import tools.jackson.databind.ObjectMapper;

/** One expiring authorization per browser and provider. Only the matching callback can consume it. */
final class RedisOAuthAuthorizationRequests implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {
    private static final ObjectMapper JSON=new ObjectMapper();
    private final SharedLoginState store;
    private final String provider;
    private final String startedAttribute;

    RedisOAuthAuthorizationRequests(SharedLoginState store,String issuer,String clientId,String startedAttribute) {
        this.store=store;
        this.provider=issuer+"\n"+clientId+"\n";
        this.startedAttribute=startedAttribute;
    }
    private record Saved(String uri,String client,String redirect,Set<String> scopes,String state,
                         Map<String,String> additional,Map<String,String> attributes,long started,String resolvedUri) {
        @Override public String toString(){return "Authorization request";}
    }
    private static Map<String,String> strings(Map<String,Object> values,String except) {
        var copied=new LinkedHashMap<String,String>();
        values.forEach((key,value)->{
            if(key.equals(except))return;
            if(!(value instanceof String text))throw new IllegalArgumentException("Unsupported authorization parameter");
            copied.put(key,text);
        });
        return copied;
    }
    @Override public void saveAuthorizationRequest(OAuth2AuthorizationRequest auth,HttpServletRequest request,HttpServletResponse response) {
        String token=CreatorSessionFilter.token(request);
        if(auth==null){removeAuthorizationRequest(request,response);return;}
        if(token==null || token.isBlank() || !(auth.getAttribute(startedAttribute) instanceof Long started))
            throw new IllegalStateException("Browser login context unavailable");
        var saved=new Saved(auth.getAuthorizationUri(),auth.getClientId(),auth.getRedirectUri(),auth.getScopes(),auth.getState(),
                strings(auth.getAdditionalParameters(),null),strings(auth.getAttributes(),startedAttribute),started,auth.getAuthorizationRequestUri());
        store.save(SharedLoginState.Purpose.OAUTH_CALLBACK,provider+token,auth.getState(),JSON.writeValueAsBytes(saved),(started+600)*1000);
    }
    @Override public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request){return read(request,false);}
    @Override public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,HttpServletResponse response){return read(request,true);}
    private OAuth2AuthorizationRequest read(HttpServletRequest request,boolean consume) {
        String token=CreatorSessionFilter.token(request);
        if(token==null || token.isBlank())return null;
        String state=request.getParameter("state");
        byte[] bytes=store.find(SharedLoginState.Purpose.OAUTH_CALLBACK,provider+token,state,consume);
        if(bytes==null)return null;
        var saved=JSON.readValue(bytes,Saved.class);
        if(!saved.state().equals(state) || (saved.started()+600)*1000<=System.currentTimeMillis())return null;
        return OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri(saved.uri()).clientId(saved.client()).redirectUri(saved.redirect())
                .scopes(saved.scopes()).state(saved.state()).authorizationRequestUri(saved.resolvedUri())
                .additionalParameters(params->params.putAll(saved.additional()))
                .attributes(attrs->{attrs.putAll(saved.attributes());attrs.put(startedAttribute,saved.started());}).build();
    }
}
