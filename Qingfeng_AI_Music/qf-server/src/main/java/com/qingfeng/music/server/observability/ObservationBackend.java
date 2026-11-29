package com.qingfeng.music.server.observability;

import java.util.*;

/** Private query gateway: access checks remain in TraceQueryController. */
public final class ObservationBackend {
    private final DiagnosticAuthorizations grants;
    private final ObservationSearch search;
    public ObservationBackend(DiagnosticAuthorizations grants,ObservationSearch search){this.grants=grants;this.search=search;}
    public DiagnosticAuthorizations grants(){return grants;}
    public Map<String,Object> list(String creator,String route,Integer status,long minimum,String from,String to,int size,String cursor){
        if(creator.length()>128)throw new IllegalArgumentException("Invalid creator filter");
        var subjects=creator.isBlank()?grants.visibleSubjects():grants.subjects(creator);
        if(subjects.size()>10000)throw new IllegalArgumentException("Select a user to narrow the diagnostic query");
        var result=search.list(subjects,route,status,minimum,from,to,size,cursor);
        var rows=(List<?>)result.get("traces");var returnedSubjects=new HashSet<String>();
        for(var row:rows)if(row instanceof Map<?,?> map)returnedSubjects.add((String)map.get("diagnosticSubject"));
        var owners=grants.visibleOwners(returnedSubjects);
        // Recheck after the remote search: a revocation during that search must not leak rows.
        if(!owners.keySet().containsAll(returnedSubjects))throw new IllegalStateException("Diagnostic authorization changed; retry the query");
        for(var row:rows)if(row instanceof Map<?,?> map)enrich(map,owners);return result;
    }
    public Map<String,Object> detail(String id){return detail(id,"");}
    public Map<String,Object> detail(String id,String cursor){
        return detail(id,cursor,"");
    }
    public Map<String,Object> detail(String id,String cursor,String request){
        var subject=search.subjectOfTrace(id,request);
        if(subject.isEmpty()||!grants.visible(subject.get()))return Map.of("allowed",true,"error","NOT_FOUND");
        var result=search.detail(id,List.of(subject.get()),cursor,request);
        if(result.get("trace") instanceof Map<?,?> map){var owners=grants.visibleOwners(List.of(subject.get()));if(!owners.containsKey(map.get("diagnosticSubject")))return Map.of("allowed",true,"error","NOT_FOUND");enrich(map,owners);}return result;
    }
    @SuppressWarnings("unchecked") private static void enrich(Map<?,?> raw,Map<String,String> owners){var row=(Map<String,Object>)raw;row.put("userId",owners.get(row.remove("diagnosticSubject")));}
    public ObservationSearch search(){return search;}
}
