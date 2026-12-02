package com.qingfeng.music.infrastructure.storage;
import com.qingfeng.music.cover.application.CoverFileStore;
import com.qingfeng.music.common.exception.DomainException;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSException;
import com.aliyun.oss.model.ObjectMetadata;
import java.io.*;
import java.nio.file.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.util.UUID;

/** 图片先解码、限制像素，再重编码为方形JPEG；不保留元数据或用户文件名。 */
public final class CoverImageStore implements CoverFileStore {
 private final Path root;private final OSS oss;private final String bucket,prefix;private final boolean cloud;
 public CoverImageStore(Path root,OSS oss,String bucket,String prefix,boolean cloud)throws IOException{Files.createDirectories(root);this.root=root.toRealPath();this.oss=oss;this.bucket=bucket;this.prefix=prefix.endsWith("/")?prefix:prefix+"/";this.cloud=cloud;if(!this.prefix.matches("[a-zA-Z0-9/_-]+/"))throw new IllegalArgumentException("封面存储前缀无效");}
 public Stored save(InputStream source)throws IOException{
  return save(source,null);
 }
 @Override public Stored saveTitled(InputStream source,String title)throws IOException{
  if(title==null||title.isBlank())throw new DomainException("INVALID_COVER_TITLE","自动封面需要歌曲名称");
  return save(source,title);
 }
 private Stored save(InputStream source,String title)throws IOException{
  return write(prepare(source,title));
 }
 @Override public Stored stageGenerated(String work,String candidate,Source source)throws IOException {
  String name=UUID.nameUUIDFromBytes(("qingfeng:auto-cover:"+work+":"+candidate)
      .getBytes(java.nio.charset.StandardCharsets.UTF_8))+".jpg";
  String key=(cloud?"oss:"+prefix:"local:")+name;
  if(cloud && oss.doesObjectExist(bucket,prefix+name))return existingCloud(key);
  Path target=root.resolve(name);
  if(!cloud && Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))return new Stored(key,Files.size(target));
  byte[] jpeg;
  try(var input=source.open()){jpeg=prepare(input,null);}
  if(cloud){
   var metadata=new ObjectMetadata();
   metadata.setContentType("image/jpeg");
   metadata.setContentLength(jpeg.length);
   metadata.setObjectAcl(com.aliyun.oss.model.CannedAccessControlList.Private);
   var put=new com.aliyun.oss.model.PutObjectRequest(bucket,prefix+name,new ByteArrayInputStream(jpeg),metadata);
   put.addHeader("x-oss-forbid-overwrite","true");
   try{oss.putObject(put);}
   catch(OSSException conflict){
    if(!"FileAlreadyExists".equals(conflict.getErrorCode()))throw conflict;
    return existingCloud(key);
   }
  } else {
   // Publish only a complete JPEG. Concurrent workers link to the same private immutable file.
   Path tmp=Files.createTempFile(root,"cover-",".part");
   try{
    Files.write(tmp,jpeg);
    try{Files.createLink(target,tmp);}
    catch(UnsupportedOperationException unavailable){Files.move(tmp,target);}
   }catch(FileAlreadyExistsException duplicate){
    if(!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))throw duplicate;
    return new Stored(key,Files.size(target));
   }finally{Files.deleteIfExists(tmp);}
  }
  return new Stored(key,jpeg.length);
 }
 private Stored existingCloud(String key)throws IOException {
  var metadata=oss.getObjectMetadata(bucket,key.substring(4));
  if(metadata.getContentLength()<=0 || metadata.getContentLength()>5L*1024*1024 || !"image/jpeg".equals(metadata.getContentType()))
   throw new IOException("Stored generated cover metadata mismatch");
  return new Stored(key,metadata.getContentLength());
 }
 @Override public Stored saveReviewed(byte[] jpeg)throws IOException{return write(jpeg);}
 @Override public Stored saveToOss(InputStream source)throws IOException{
  if(oss==null)throw new IOException("OSS cover storage is unavailable");
  return writeOss(prepare(source,null),true);
 }
 @Override public boolean existsOnOss(String key){
  cloudKey(key);
  return oss.doesObjectExist(bucket,key.substring(4));
 }
 private Stored writeOss(byte[] jpeg,boolean privateAccess){
  String key=prefix+UUID.randomUUID()+".jpg";
  var metadata=new ObjectMetadata();
  metadata.setContentType("image/jpeg");
  metadata.setContentLength(jpeg.length);
  if(privateAccess)metadata.setObjectAcl(com.aliyun.oss.model.CannedAccessControlList.Private);
  oss.putObject(bucket,key,new ByteArrayInputStream(jpeg),metadata);
  return new Stored("oss:"+key,jpeg.length);
 }
 private Stored write(byte[] jpeg)throws IOException{
  if(cloud)return writeOss(jpeg,false);
  String name=UUID.randomUUID()+".jpg";
  Path temp=Files.createTempFile(root,"cover-",".part");try{Files.write(temp,jpeg);try{Files.move(temp,root.resolve(name),StandardCopyOption.ATOMIC_MOVE);}catch(AtomicMoveNotSupportedException e){Files.move(temp,root.resolve(name));}}finally{Files.deleteIfExists(temp);}return new Stored("local:"+name,jpeg.length);
 }
 public static byte[] prepareUpload(InputStream source)throws IOException{return prepare(source,null);}
 private static byte[] prepare(InputStream source,String title)throws IOException{
  byte[] data=source.readNBytes(5*1024*1024+1);if(data.length>5*1024*1024)throw invalid();
  BufferedImage image;
  try(var in=ImageIO.createImageInputStream(new ByteArrayInputStream(data))){var readers=ImageIO.getImageReaders(in);if(!readers.hasNext())throw invalid();var reader=readers.next();try{reader.setInput(in);int w=reader.getWidth(0),h=reader.getHeight(0);String type=reader.getFormatName();if(w<16||h<16||w>8000||h>8000||(long)w*h>16000000||!java.util.Set.of("JPEG","JPG","PNG").contains(type.toUpperCase(java.util.Locale.ROOT)))throw invalid();image=reader.read(0);}finally{reader.dispose();}}
  if(image==null)throw invalid();int side=Math.min(image.getWidth(),image.getHeight());var output=new BufferedImage(1024,1024,BufferedImage.TYPE_INT_RGB);var g=output.createGraphics();try{g.setColor(Color.WHITE);g.fillRect(0,0,1024,1024);g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);int x=(image.getWidth()-side)/2,y=(image.getHeight()-side)/2;g.drawImage(image,0,0,1024,1024,x,y,x+side,y+side,null);}finally{g.dispose();image.flush();}
  if(title!=null)CoverTitleRenderer.draw(output,title);
  var encoded=new ByteArrayOutputStream();ImageIO.write(output,"jpeg",encoded);output.flush();return encoded.toByteArray();
 }
 public InputStream open(String key)throws IOException{
  if(key.startsWith("oss:")){
   cloudKey(key);
   try{return oss.getObject(bucket,key.substring(4)).getObjectContent();}
   catch(OSSException failure){
    if("NoSuchKey".equals(failure.getErrorCode()))throw missing();
    throw failure;
   }catch(com.aliyun.oss.ClientException failure){
    throw new IOException("云端封面暂不可用",failure);
   }
  }
  Path file=local(key);
  try{
   if(!file.toRealPath().startsWith(root)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw missing();
   return Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS);
  }catch(NoSuchFileException absent){throw missing();}
 }
 public void discard(String key)throws IOException{if(key.startsWith("oss:")){cloudKey(key);oss.deleteObject(bucket,key.substring(4));}else Files.deleteIfExists(local(key));}
 private Path local(String key){if(key==null||!key.matches("local:[0-9a-f-]{36}\\.jpg"))throw invalid();return root.resolve(key.substring(6));}
 private void cloudKey(String key){if(oss==null||!key.matches("oss:"+java.util.regex.Pattern.quote(prefix)+"[0-9a-f-]{36}\\.jpg"))throw invalid();}
 private DomainException missing(){return new DomainException("COVER_NOT_FOUND","封面不存在");}
 private static DomainException invalid(){return new DomainException("INVALID_COVER_IMAGE","请上传有效的JPG或PNG图片，最大5MB、1600万像素");}
}
