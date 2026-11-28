package com.qingfeng.music.server.observability;

import java.util.*;

/** Private query gateway: access checks remain in TraceQueryController. */
public final class ObservationBackend {
    private final DiagnosticAuthorizations grants;
    private final ObservationSearch search;
    public ObservationBackend(DiagnosticAuthorizations grants,ObservationSearch search){this.grants=grants;this.search=search;}
    public DiagnosticAuthorizations grants(){return grants;}
    public Map<String,Object> list(String creator,String route,Integer status,long minimum,String from,String to,int size,String cursor){
        var subjects=creator.isBlank()?grants.visibleSubjects():grants.subjects(creator);
        if(subjects.size()>10000)throw new IllegalArgumentException("Select a user to narrow the diagnostic query");
        var result=search.list(subjects,route,status,minimum,from,to,size,cursor);var owners=grants.visibleOwners();
        var rows=(List<?>)result.get("traces");for(var row:rows)if(row instanceof Map<?,?> map)enrich(map,owners);return result;
    }
    public Map<String,Object> detail(String id){var result=search.detail(id,grants.visibleSubjects());if(result.get("trace") instanceof Map<?,?> map)enrich(map,grants.visibleOwners());return result;}
    @SuppressWarnings("unchecked") private static void enrich(Map<?,?> raw,Map<String,String> owners){var row=(Map<String,Object>)raw;row.put("userId",owners.get(row.remove("diagnosticSubject")));}
    public ObservationSearch search(){return search;}
}
