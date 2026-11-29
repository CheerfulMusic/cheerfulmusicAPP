package com.qingfeng.music.cover.application;
import java.io.*;
public interface CoverFileStore {
 Stored save(InputStream input)throws IOException;
 @FunctionalInterface interface Source { InputStream open() throws IOException; }
 default Stored stageGenerated(String work,String candidate,Source source)throws IOException {
  try(var input=source.open()){return save(input);}
 }
 default Stored saveToOss(InputStream input)throws IOException{
  throw new IOException("OSS cover storage is unavailable");
 }
 default boolean existsOnOss(String key)throws IOException{
  throw new IOException("OSS cover storage is unavailable");
 }
 default Stored saveReviewed(byte[] jpeg)throws IOException{
  return save(new ByteArrayInputStream(jpeg));
 }
 default Stored saveTitled(InputStream input,String title)throws IOException{
  throw new IOException("Cover title rendering is unavailable");
 }
 InputStream open(String key)throws IOException;
 void discard(String key)throws IOException;
 record Stored(String key,long size){}
}
