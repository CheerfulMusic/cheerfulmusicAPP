package com.qingfeng.music.media.api;
import java.io.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
public interface MediaApi {
    /** Internal service access; no controller exposes this bearer URL. */
    default Optional<String> temporaryReadUrl(String owner,String work,String asset,java.time.Instant expires){return Optional.empty();}
    Asset importAudio(String creator,String work,InputStream content);
    List<Asset> list(String creator,String work);
    default Asset saveNote(String creator,String work,String asset,String note,long version){throw new UnsupportedOperationException();}
    default void deleteVersion(String creator,String work,String asset){throw new UnsupportedOperationException();}
    default Asset finalizeVersion(String creator,String work,String asset,int version,long workVersion,String title){throw new UnsupportedOperationException();}
    Asset get(String creator,String work,String asset);
    Content open(String creator,String work,String asset);
    default Content openForSnapshot(String creator, String work, String asset) { return open(creator, work, asset); }
    MediaRef locate(String creator,String work,String asset);
    default Optional<String> generatedRevision(String owner,String work,String asset){return Optional.empty();}
    default boolean matchesGenerationRevision(String owner,String work,String asset,String revision){return false;}
    default Selection selection(String owner,String work){return new Selection(null,0,null);}
    default Selection select(String owner,String work,String asset,long version){throw new UnsupportedOperationException();}
    default void keepOriginal(String owner,String work,String asset){}
    record Selection(String assetId,long version,Asset asset){}
    record Asset(String id,String workId,String origin,String contentType,long byteSize,String sha256,Instant createdAt,boolean sectionEdit,String generationTaskId,String candidateKey,String note,long noteVersion,Integer versionNumber,boolean finalizationRequired,String finalizedTitle,boolean discoverTitleLocked) {
        public Asset(String id,String workId,String origin,String contentType,long byteSize,String sha256,Instant createdAt,boolean sectionEdit,String generationTaskId,String candidateKey,String note,long noteVersion,Integer versionNumber,boolean finalizationRequired,String finalizedTitle){this(id,workId,origin,contentType,byteSize,sha256,createdAt,sectionEdit,generationTaskId,candidateKey,note,noteVersion,versionNumber,finalizationRequired,finalizedTitle,false);}
        public Asset(String id,String workId,String origin,String contentType,long byteSize,String sha256,Instant createdAt,boolean sectionEdit,String generationTaskId,String candidateKey,String note,long noteVersion,Integer versionNumber){this(id,workId,origin,contentType,byteSize,sha256,createdAt,sectionEdit,generationTaskId,candidateKey,note,noteVersion,versionNumber,false,null);}
        public Asset(String id,String work,String origin,String type,long bytes,String sha,Instant at,boolean sectionEdit,String task,String candidate){this(id,work,origin,type,bytes,sha,at,sectionEdit,task,candidate,"",0,null,false,null);}
        public Asset(String id,String work,String origin,String type,long bytes,String sha,Instant at,boolean sectionEdit){this(id,work,origin,type,bytes,sha,at,sectionEdit,null,null);}
        public Asset(String id,String work,String origin,String type,long bytes,String sha,Instant at){this(id,work,origin,type,bytes,sha,at,false);}
        public boolean awaitingFinalization(){return "GENERATED".equals(origin)&&finalizationRequired&&finalizedTitle==null;}
        public void requireFinalized(){
            if(awaitingFinalization())throw new com.qingfeng.music.common.exception.DomainException("SONG_FINALIZATION_REQUIRED","请先确认这个歌曲版本定稿。");
        }
    }
    record Content(long size,String contentType,String filename,Source source) {}
    /** 仅含定位媒体对象所需的窄信息；Web 层不得由 filename 推导对象名。 */
    record MediaRef(String storageKey,long size,String contentType,String filename) {}
    @FunctionalInterface interface Source{
        InputStream open()throws IOException;
        /** A decoder may stop early; remote implementations must abort rather than drain the original. */
        default InputStream openForPreview()throws IOException{return open();}
        default InputStream open(long offset)throws IOException{var input=open();try{input.skipNBytes(offset);return input;}catch(IOException e){input.close();throw e;}}
        /** Availability check; remote sources should request only the first byte. */
        default boolean readable()throws IOException{try(var input=open()){return input.read()!=-1;}}
    }
}
