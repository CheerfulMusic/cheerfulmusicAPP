package com.qingfeng.music.credits;

import java.util.function.Supplier;

/** Carries the persisted commercial approval across one synchronous business call. */
public record CreationSpending(String quoteId, Check check) {
    public enum Item { MUSIC, LYRICS, REWRITE, VIDEO, AVATAR }
    @FunctionalInterface public interface Check {
        void consume(String owner, String work, String key, Item item, long actual);
    }
    private static final ThreadLocal<CreationSpending> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> CUSTOMER_REQUEST = new ThreadLocal<>();
    @FunctionalInterface public interface Boundary extends AutoCloseable { @Override void close(); }
    public static Boundary requireApproval() {
        var previous=CUSTOMER_REQUEST.get();
        CUSTOMER_REQUEST.set(true);
        return () -> { if (previous==null) CUSTOMER_REQUEST.remove(); else CUSTOMER_REQUEST.set(previous); };
    }
    public static CreationSpending current() { return ACTIVE.get(); }
    public <T> T dispatch(Supplier<T> action) {
        var previous = current();
        ACTIVE.set(this);
        try { return action.get(); }
        finally { if (previous == null) ACTIVE.remove(); else ACTIVE.set(previous); }
    }
    public static void consume(String owner, String work, String key, Item item, long amount) {
        var approval = current();
        if (approval != null) {
            approval.check.consume(owner, work, key, item, amount);
        } else if (amount>0 && Boolean.TRUE.equals(CUSTOMER_REQUEST.get())) {
            var conversation=ConfirmedCreation.current();
            if (conversation!=null && (item==Item.MUSIC || item==Item.LYRICS)) {
                conversation.checkCharge(owner,work,key,com.qingfeng.music.usage.UsageBudget.Kind.valueOf(item.name()),amount);
            } else {
                throw new com.qingfeng.music.common.exception.DomainException("CREATION_QUOTE_REQUIRED","请先核对并确认本次创作报价。");
            }
        }
    }
}
