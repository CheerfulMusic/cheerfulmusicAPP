package com.qingfeng.music.infrastructure.storage;

import com.qingfeng.music.media.application.MediaFileStore;
import com.qingfeng.music.common.exception.DomainException;
import com.aliyun.oss.OSS;
import com.aliyun.oss.ClientException;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.model.*;
import java.io.*;

/** 先在本地暂存并验证容器及大小，再上传私有对象；播放仍经过应用授权。 */
public final class OssMediaFileStore implements MediaFileStore {
    private static final java.util.Set<String> TRANSIENT_CLIENT_ERRORS=java.util.Set.of("ConnectionTimeout","SocketTimeout","SocketException","ConnectionRefused");
    private static final java.util.Set<String> TRANSIENT_OSS_ERRORS=java.util.Set.of("InternalError","ServiceUnavailable","RequestTimeout","SlowDown","TooManyRequests");
    private final OSS client;
    private final String bucket,prefix;
    private final LocalMediaFileStore staging;
    private final OssAudioMultipart multipart;
    private final int partBytes;
    public OssMediaFileStore(OSS client,String bucket,String prefix,LocalMediaFileStore staging){
        this(client,bucket,prefix,staging,0);
    }
    public OssMediaFileStore(OSS client,String bucket,String prefix,LocalMediaFileStore staging,int partBytes){
        if(!bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")||!prefix.matches("[a-zA-Z0-9/_-]{1,100}/")||prefix.contains(".."))throw new IllegalArgumentException("OSS存储配置无效");
        this.client=client;this.bucket=bucket;this.prefix=prefix;this.staging=staging;
        this.partBytes=partBytes;
        this.multipart=partBytes==0?null:new OssAudioMultipart(client,bucket,partBytes);
    }
    public Saved save(InputStream input)throws IOException{return save(input,(stage,elapsed)->{});}
    public Saved save(InputStream input,java.util.function.BiConsumer<Stage,Long> observe)throws IOException{
        var saved=staging.save(input,observe);
        try{
            try{upload(saved,observe);}
            catch(UploadFailure first){
                if(!temporary(first.getCause()))throw first;
                // Reopen the staged file and use the same object key even if the first PUT reached OSS.
                upload(saved,observe);
            }
            return saved;
        }finally{
            try{staging.discard(saved.key());}
            catch(IOException ignored){java.util.logging.Logger.getLogger(getClass().getName()).warning("audio_staging_cleanup_failed");}
        }
    }
    private void upload(Saved saved,java.util.function.BiConsumer<Stage,Long> observe)throws UploadFailure{
        long started=System.nanoTime();
        try(var content=staging.open(saved.key())){
            var metadata=new ObjectMetadata();metadata.setContentType(saved.contentType());
            metadata.setObjectAcl(CannedAccessControlList.Private);
            metadata.addUserMetadata("qf-sha256",saved.sha256());
            if (multipart!=null && saved.size()>partBytes) {
                multipart.upload(key(saved.key()),saved,content,metadata);
                return;
            }
            metadata.setContentLength(saved.size());
            var request=new PutObjectRequest(bucket,key(saved.key()),content,metadata);
            client.putObject(request);
        }catch(IOException|RuntimeException failure){throw new UploadFailure(failure);}
        finally{observe.accept(Stage.OSS_UPLOAD,System.nanoTime()-started);}
    }
    static boolean temporary(Throwable failure){
        if(failure instanceof ClientException clientFailure){
            String code=clientFailure.getErrorCode();
            return (code!=null && TRANSIENT_CLIENT_ERRORS.contains(code)) || clientFailure.getCause() instanceof java.net.SocketException
                || clientFailure.getCause() instanceof java.net.SocketTimeoutException;
        }
        if(failure instanceof OSSException serviceFailure){
            String code=serviceFailure.getErrorCode();
            return code!=null&&TRANSIENT_OSS_ERRORS.contains(code);
        }
        return false;
    }
    public InputStream open(String value)throws IOException{
        try{var object=client.getObject(bucket,key(value));return new FilterInputStream(object.getObjectContent()){
            public void close()throws IOException{object.close();}
        };}catch(RuntimeException e){throw new IOException("云端音频暂不可用");}
    }
    public InputStream open(String value,long offset)throws IOException{
        try{var request=new GetObjectRequest(bucket,key(value));request.setRange(offset,-1);
            var object=client.getObject(request);return new FilterInputStream(object.getObjectContent()){
                public void close()throws IOException{object.close();}
            };
        }catch(RuntimeException e){throw new IOException("云端音频暂不可用",e);}
    }
    @Override public void restore(String value, Saved staged) throws IOException {
        var metadata = new ObjectMetadata();
        metadata.setContentLength(staged.size());
        metadata.setContentType(staged.contentType());
        metadata.setObjectAcl(CannedAccessControlList.Private);
        try (var content = open(staged.key())) {
            client.putObject(new PutObjectRequest(bucket, key(value), content, metadata));
        } catch (RuntimeException failure) { throw new UploadFailure(failure); }
    }
    @Override public boolean readable(String value)throws IOException{
        // Closing a whole-object response may drain the remaining audio. Bound the HTTP response itself.
        var request=new GetObjectRequest(bucket,key(value));request.setRange(0,0);
        try(var object=client.getObject(request)){return object.getObjectContent().read()!=-1;}
        catch(RuntimeException e){throw new IOException("云端音频暂不可用",e);}
    }
    public boolean exists(String value){try{return client.doesObjectExist(bucket,key(value));}catch(RuntimeException e){throw new DomainException("MEDIA_STORAGE_UNAVAILABLE","云端音频暂不可用");}}
    public void discard(String value)throws IOException{try{client.deleteObject(bucket,key(value));}catch(RuntimeException e){throw new IOException("云端音频清理失败");}}
    private String key(String value){if(value==null||!value.matches("[0-9a-f-]{36}\\.(wav|mp3)"))throw new IllegalArgumentException("非法存储标识");return prefix+value;}
}
