package com.qingfeng.music.infrastructure.storage;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;

/** 仅供已认证的供应商查询适配器登记结果；不向Web层提供登记入口。 */
public final class ProviderAudioUrls {
    public static boolean isAceDownload(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && "api.acemusic.ai".equalsIgnoreCase(uri.getRawAuthority())
            && uri.getRawPath().matches("/v1/dl/[A-Za-z0-9._~-]+") && uri.getRawQuery()==null && uri.getFragment()==null;
    }
    private final LinkedHashMap<String,Instant> approved=new LinkedHashMap<>();
    public synchronized void approve(String value) {
        URI uri=URI.create(value);
        if(!"https".equalsIgnoreCase(uri.getScheme())||uri.getHost()==null||uri.getUserInfo()!=null
            ||uri.getFragment()!=null||(uri.getPort()!=-1&&uri.getPort()!=443)||value.length()>4096)
            throw new IllegalArgumentException("供应商音频地址无效");
        approved.remove(value);
        if(approved.size()>=4096) approved.remove(approved.keySet().iterator().next());
        approved.put(value,Instant.now().plusSeconds(43200));
    }
    public synchronized boolean contains(URI uri) {var expiry=approved.get(uri.toString());return expiry!=null&&expiry.isAfter(Instant.now());}
}
