package com.qingfeng.music.usage;

/** 在付费请求进入队列前预留次数；供应商结果不明确时不退还额度。 */
public interface UsageBudget {
    enum Kind { MUSIC, LYRICS, TIMING, COVER }
    void reserve(String owner, String work, String requestKey, Kind kind);
    /** The caller holds a durable queue permit in the same transaction as this reservation. */
    default void reserveQueued(String owner, String work, String requestKey, Kind kind) {
        reserve(owner, work, requestKey, kind);
    }
    /** A failed archive becomes active again without a new payment or daily reservation. */
    default void reserveArchiveRetry() {}
    default void retryArchive(java.util.function.BooleanSupplier transition) {
        reserveArchiveRetry();
        if (!transition.getAsBoolean()) throw new com.qingfeng.music.common.exception.DomainException(
                "ARCHIVE_RETRY_CONFLICT","该任务不支持仅重试音频保存，请刷新状态");
    }
    /** Context-aware admission; legacy implementations retain their original behavior. */
    default void retryArchive(String owner, String work, String task, java.util.function.BooleanSupplier transition) {
        retryArchive(transition);
    }
    /** 必须先锁准入行，再原子撤销尚未提交的任务；避免与生成准入形成逆向锁序。 */
    default boolean cancelMusic(String work,String requestKey,java.util.function.BooleanSupplier cancel){return cancel.getAsBoolean();}
}
