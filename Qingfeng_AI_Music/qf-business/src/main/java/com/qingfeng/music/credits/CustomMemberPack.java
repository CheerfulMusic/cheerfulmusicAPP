package com.qingfeng.music.credits;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.regex.Pattern;

/** A USD order fixes both its amount and the paid period's quoted cent remainder. */
public record CustomMemberPack(long cents, int quotedRemainder) {
    public static final int CENTS_PER_CREDIT = 13;
    // The 18-digit precision comes from payment_order.amount DECIMAL(18,2).
    private static final Pattern SKU = Pattern.compile("member-pack-v1-([1-9][0-9]{2,17})-r([0-9]|1[0-2])-USD(?:-wechat_pay)?");

    public static Optional<CustomMemberPack> fromSku(String id) {
        if (id == null) return Optional.empty();
        var match = SKU.matcher(id);
        return match.matches() ? Optional.of(new CustomMemberPack(Long.parseLong(match.group(1)),Integer.parseInt(match.group(2)))) : Optional.empty();
    }
    public BigDecimal amount() { return BigDecimal.valueOf(cents,2); }
    public long quotedCredits() { return (cents + quotedRemainder) / CENTS_PER_CREDIT; }
}
