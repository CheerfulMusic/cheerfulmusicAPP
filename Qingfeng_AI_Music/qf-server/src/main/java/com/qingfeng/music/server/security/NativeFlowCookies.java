package com.qingfeng.music.server.security;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.util.*;

/** Only an interaction's upstream issuer cookies are kept, with their original expiration times. */
final class NativeFlowCookies extends CookieManager {
    record Stored(String name,String value,String domain,String path,String ports,boolean secure,boolean httpOnly,
                  boolean discard,int version,long expiresAt) {
        @Override public String toString() { return "Stored issuer cookie"; }
    }
    private final URI origin;
    private final IdentityHashMap<HttpCookie,Long> expiry=new IdentityHashMap<>();

    NativeFlowCookies(URI origin) { super(null,CookiePolicy.ACCEPT_ORIGINAL_SERVER); this.origin=origin; }

    @Override public void put(URI uri,Map<String,List<String>> headers) throws IOException {
        if (!origin.getScheme().equals(uri.getScheme()) || !origin.getRawAuthority().equals(uri.getRawAuthority()))
            throw new IOException("Unexpected identity issuer");
        super.put(uri,headers);
        var current=getCookieStore().getCookies();
        var live=Collections.newSetFromMap(new IdentityHashMap<HttpCookie,Boolean>());
        live.addAll(current);
        expiry.keySet().removeIf(cookie -> !live.contains(cookie));
        long now=System.currentTimeMillis();
        for (var cookie:current) {
            long age=cookie.getMaxAge();
            expiry.putIfAbsent(cookie,age<0 ? -1 : now+1000L*Math.min(age,600L));
        }
    }
    List<Stored> snapshot() {
        var result=new ArrayList<Stored>();
        for (var c:getCookieStore().getCookies()) {
            Long until=expiry.get(c);
            if (until==null || (until>=0 && until<=System.currentTimeMillis())) continue;
            result.add(new Stored(c.getName(),c.getValue(),c.getDomain(),c.getPath(),c.getPortlist(),c.getSecure(),
                    c.isHttpOnly(),c.getDiscard(),c.getVersion(),until));
        }
        return List.copyOf(result);
    }
    void restore(List<Stored> stored) {
        long now=System.currentTimeMillis();
        for (var s:stored) {
            long remaining=s.expiresAt()-now;
            if (s.expiresAt()!=-1 && remaining<1000) continue;
            var c=new HttpCookie(s.name(),s.value());
            c.setDomain(s.domain());c.setPath(s.path());c.setPortlist(s.ports());c.setSecure(s.secure());
            c.setHttpOnly(s.httpOnly());c.setDiscard(s.discard());c.setVersion(s.version());
            c.setMaxAge(s.expiresAt()<0 ? -1 : remaining/1000);
            getCookieStore().add(origin,c);
            expiry.put(c,s.expiresAt());
        }
    }
    URI origin(){return origin;}
}
