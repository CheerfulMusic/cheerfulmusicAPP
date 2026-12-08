package com.qingfeng.music.work.application;

import com.qingfeng.music.work.api.WorkApi;
import com.qingfeng.music.common.exception.DomainException;
import java.time.Instant;
import java.util.*;

public class WorkService implements WorkApi {
    private final WorkRepository repository;
    private final com.qingfeng.music.agent.retrieval.SemanticIndexQueue index;
    private final java.util.function.BiConsumer<String,String> adjustmentAccess;
    public WorkService(WorkRepository repository) { this(repository,com.qingfeng.music.agent.retrieval.SemanticIndexQueue.NONE); }
    public WorkService(WorkRepository repository,com.qingfeng.music.agent.retrieval.SemanticIndexQueue index) { this(repository,index,(owner,work)->{}); }
    public WorkService(WorkRepository repository,com.qingfeng.music.agent.retrieval.SemanticIndexQueue index,
                       java.util.function.BiConsumer<String,String> adjustmentAccess) {
        this.repository=repository;
        this.index=index;
        this.adjustmentAccess=adjustmentAccess;
    }
    @Override public void requireAdjustmentAccess(String owner,String work) { adjustmentAccess.accept(owner,work); }
    @org.springframework.transaction.annotation.Transactional
    public Work create(String owner, Draft draft) {
        return create(owner,draft,UUID.randomUUID().toString());
    }
    @org.springframework.transaction.annotation.Transactional
    public Work create(String owner,Draft draft,String draftKey) {
        return create(owner,draft,draftKey,null);
    }
    @org.springframework.transaction.annotation.Transactional
    public Work create(String owner,Draft draft,String draftKey,String referenceTrackId) {
        if(draftKey==null||!draftKey.matches("[0-9a-fA-F-]{36}"))throw new DomainException("INVALID_DRAFT","草稿标识无效，请刷新后重试");
        validate(draft);
        if(!repository.lockActiveOwner(owner))throw new DomainException("CREATOR_SESSION_CHANGED","登录身份已改变，请刷新后重试；本机草稿已保留");
        Instant now = Instant.now();
        var existing=repository.find(owner,draftKey);if(existing.isPresent())return existing.get();
        Work work = new Work(draftKey, draft.recipient().trim(), draft.occasion(), draft.story(), draft.message(), draft.style(), draft.title(), 0, now, now,draft.vocalGender(),referenceTrackId);
        repository.insert(owner, work); index.changed(owner,work.id()); return get(owner, work.id());
    }
    @org.springframework.transaction.annotation.Transactional
    public Work update(String owner, String id, long expectedVersion, Draft draft) {
        validate(draft); Work current = get(owner, id);
        requireAdjustmentAccess(owner,id);
        Work work = new Work(id, draft.recipient().trim(), draft.occasion(), draft.story(), draft.message(), draft.style(), draft.title(), expectedVersion + 1, current.createdAt(), Instant.now(),draft.vocalGender());
        if (!repository.update(owner, work, expectedVersion)) throw new DomainException("WORK_VERSION_CONFLICT", "草稿已被其他页面修改，请重新载入后再保存");
        index.changed(owner,id); return get(owner, id);
    }
    /** Renaming metadata is free; the general draft editor still checks membership. */
    @org.springframework.transaction.annotation.Transactional
    public Work renameTitle(String owner, String id, long expectedVersion, String title) {
        if (title == null || title.isBlank() || title.length() > 100 || title.codePoints().anyMatch(Character::isISOControl))
            throw new DomainException("INVALID_ARTIST_SONG_TITLE", "请填写 100 字以内的歌名。");
        var current = get(owner, id);
        if (current.version() != expectedVersion)
            throw new DomainException("WORK_VERSION_CONFLICT", "歌曲名称已变化，请刷新后重新修改。");
        if (current.title().equals(title.strip())) return current;
        var renamed = new Work(id, current.recipient(), current.occasion(), current.story(), current.message(),
                current.style(), title.strip(), expectedVersion + 1, current.createdAt(), Instant.now(),
                current.vocalGender(), current.referenceTrackId());
        if (!repository.update(owner, renamed, expectedVersion))
            throw new DomainException("WORK_VERSION_CONFLICT", "歌曲名称已变化，请刷新后重新修改。");
        index.changed(owner, id);
        return get(owner, id);
    }
    public Work get(String owner, String id) { return repository.find(owner, id).orElseThrow(() -> new DomainException("WORK_NOT_FOUND", "作品不存在或你无权访问")); }
    public List<Work> list(String owner, int page) { return repository.list(owner, Math.multiplyExact(page, 20), 20); }
    @org.springframework.transaction.annotation.Transactional
    public void delete(String owner,String id,boolean acknowledgeCompleted) {
        deleteChecked(owner,id,acknowledgeCompleted,null);
    }
    @org.springframework.transaction.annotation.Transactional
    public void delete(String owner,String id,boolean acknowledgeCompleted,long expectedVersion) {
        deleteChecked(owner,id,acknowledgeCompleted,expectedVersion);
    }
    private void deleteChecked(String owner,String id,boolean acknowledgeCompleted,Long expectedVersion) {
        if(!repository.lockActiveOwner(owner))throw new DomainException("CREATOR_SESSION_CHANGED","登录身份已改变，请刷新后重试");
        var state=repository.lockDeletion(owner,id).orElseThrow(()->new DomainException("WORK_NOT_FOUND","作品不存在或你无权访问"));
        if(state.deleted())return;
        // lockDeletion holds the work row: a concurrent rename cannot bypass a reviewed confirmation.
        if(expectedVersion!=null&&get(owner,id).version()!=expectedVersion)throw new DomainException("WORK_VERSION_CONFLICT","作品在确认后发生变化，请重新确认删除。");
        if(state.hasAudio()&&!acknowledgeCompleted)throw new DomainException("WORK_DELETE_CONFIRMATION_REQUIRED","作品已生成歌曲，请确认删除后再继续");
        repository.delete(owner,id,Instant.now());
        index.changed(owner,id);
    }
    private void validate(Draft d) {
        if (d == null || d.recipient() == null || d.recipient().length()>80 || d.occasion()==null || d.occasion().length()>32 || d.story()==null || d.story().length()>4000 || d.message()==null || d.message().length()>500 || d.style()==null || d.style().length()>80 || d.title()==null || d.title().length()>100)
            throw new DomainException("INVALID_DRAFT", "请检查草稿字段和长度");
        if (d.recipient().isBlank() && d.occasion().isBlank() && d.story().isBlank() && d.message().isBlank() && d.title().isBlank())
            throw new DomainException("INVALID_DRAFT", "请先写下一点创作灵感。");
    }
}
