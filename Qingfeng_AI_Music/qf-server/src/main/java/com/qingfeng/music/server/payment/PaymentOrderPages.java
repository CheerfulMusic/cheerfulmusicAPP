package com.qingfeng.music.server.payment;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Stable, owner-scoped pages; one extra row supplies hasMore without a count scan. */
final class PaymentOrderPages {
    static final int SIZE = 50;
    static int offset(int page) {
        if (page < 0 || page > 100_000) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid order page");
        return page * SIZE;
    }
    static Map<String,Object> view(List<? extends Map<String,Object>> rows) {
        return Map.of("orders", rows.stream().limit(SIZE).toList(), "hasMore", rows.size() > SIZE);
    }
    private PaymentOrderPages() {}
}
