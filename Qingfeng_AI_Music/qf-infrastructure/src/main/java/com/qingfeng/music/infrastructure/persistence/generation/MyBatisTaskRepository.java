package com.qingfeng.music.infrastructure.persistence.generation;
import com.qingfeng.music.generation.application.TaskRepository;
import com.qingfeng.music.generation.api.GenerationApi.Task;
import com.qingfeng.music.generation.domain.GenerationStatus;
import java.sql.SQLException;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
public class MyBatisTaskRepository implements TaskRepository {
 private final TaskMapper mapper;
 private volatile long previewRetryAfterMillis;
 public MyBatisTaskRepository(TaskMapper mapper){this.mapper=mapper;}
 static Task toTask(TaskRow r){return new Task(r.id,r.workId,r.revisionId,r.workVersion,r.requestKey,r.title,r.lyrics,r.style,r.provider,GenerationStatus.valueOf(r.status),r.createdAt,r.assetId,r.lastErrorCode,r.updatedAt,r.nextAttemptAt,r.vocalGender,r.previewAssetId);}
 public Task insertOrRead(Task t){var r=new TaskRow();r.id=t.id();r.workId=t.workId();r.revisionId=t.revisionId();r.workVersion=t.workVersion();r.requestKey=t.requestKey();r.title=t.title();r.lyrics=t.lyrics();r.style=t.style();r.provider=t.provider();r.status=t.status().name();r.createdAt=t.createdAt();r.nextAttemptAt=t.nextAttemptAt();r.vocalGender=t.vocalGender();mapper.insertOrIgnore(r);return toTask(row(t.workId(),t.requestKey()));}
 private TaskRow row(String work,String key) {
     return withPreview(() -> mapper.find(work,key), () -> mapper.findWithoutPreview(work,key));
 }
 public Optional<Task> findRequest(String work,String key){return Optional.ofNullable(row(work,key)).map(MyBatisTaskRepository::toTask);}
 public List<Task> list(String work) {
     return withPreview(() -> mapper.list(work), () -> mapper.listWithoutPreview(work))
             .stream().map(MyBatisTaskRepository::toTask).toList();
 }
 /** Without the optional version table we cannot determine which candidate is still visible. */
 private <T> T withPreview(Supplier<T> projected, Supplier<T> withoutPreview) {
     if (System.currentTimeMillis() < previewRetryAfterMillis) return withoutPreview.get();
     try { return projected.get(); }
     catch (DataAccessException failure) {
         Throwable cause = failure.getMostSpecificCause();
         if (!(cause instanceof SQLException sql) || !"42S02".equals(sql.getSQLState())
                 || mapper.hasAnnotationTable() != 0) throw failure;
         previewRetryAfterMillis = System.currentTimeMillis() + 30_000;
         return withoutPreview.get();
     }
 }
 public boolean cancelQueued(String work,String task){return mapper.cancel(work,task)==1;}
}
