package com.qingfeng.music.server.operations;

import com.qingfeng.music.distribution.DistributionService;
import com.qingfeng.music.server.payment.DistributionPayments;

/** Services supplied together by the isolated local distribution acceptance configuration. */
public interface DistributionOperationsBackend {
    DistributionService distribution();
    DistributionPayments payments();
    void rememberOperator(String id, String name);
    String prepareRefundFixture(String orderId, long amountMinor);
}
