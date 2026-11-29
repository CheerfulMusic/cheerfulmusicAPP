package com.qingfeng.music.server.security;

import jakarta.servlet.http.HttpServletRequest;

/** Server-confirmed guest association survives the login redirect; never trust creator IDs in URL parameters. */
public final class GuestDraftAssociation {
    private static final String KEY=GuestDraftAssociation.class.getName();
    private record Association(String source,String target,long created) {}
    private static final tools.jackson.databind.ObjectMapper JSON=new tools.jackson.databind.ObjectMapper();
    private GuestDraftAssociation() {}
    public static void prepare(HttpServletRequest request,String source,String target,String newToken,SharedLoginState shared) {
        if(source==null||target==null||source.equals(target))return;
        if(shared!=null && newToken!=null){
            var association=new Association(source,target,System.currentTimeMillis());
            try {
                shared.save(SharedLoginState.Purpose.GUEST_ASSOCIATION,newToken,target,JSON.writeValueAsBytes(association),association.created()+600000);
                return;
            } catch(SharedLoginState.Unavailable transientFailure){ /* The verified login can still complete on this node. */ }
        }
        prepare(request,source,target);
    }
    public static void prepare(HttpServletRequest request,String source,String target) {
        if(source!=null&&target!=null&&!source.equals(target))request.setAttribute(KEY,new Association(source,target,System.currentTimeMillis()));
    }
    public static String source(HttpServletRequest request,String currentCreator,SharedLoginState shared) {
        String token=CreatorSessionFilter.token(request);
        if(shared!=null && token!=null){
            try {
                byte[] bytes=shared.find(SharedLoginState.Purpose.GUEST_ASSOCIATION,token,currentCreator,false);
                if(bytes!=null){
                    var hint=JSON.readValue(bytes,Association.class);
                    if(hint.target().equals(currentCreator)&&System.currentTimeMillis()-hint.created()<600000)return hint.source();
                }
            } catch(SharedLoginState.Unavailable transientFailure){ /* A local hint may exist during rollout or failover. */ }
        }
        return source(request,currentCreator);
    }
    public static void rotate(HttpServletRequest request) {
        var old=request.getSession(false);if(old!=null)old.invalidate();
        if(request.getAttribute(KEY) instanceof Association association) {
            var next=request.getSession(true);next.setMaxInactiveInterval(600);next.setAttribute(KEY,association);
        }
    }
    public static String source(HttpServletRequest request,String currentCreator) {
        var session=request.getSession(false);
        if(session!=null&&session.getAttribute(KEY) instanceof Association association
            &&association.target().equals(currentCreator)&&System.currentTimeMillis()-association.created()<600000)return association.source();
        return null;
    }
}
