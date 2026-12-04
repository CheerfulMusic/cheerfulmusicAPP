# PayPal 月付与年付三项审计修复

本次仅本地开发、隔离验证并合入本地 main；不推送、不部署，不操作生产数据库或真实扣退款。

## 行为变化

1. **取消续费与付款核账分离。** PayPal 确认 CANCELLED/EXPIRED 后立即保存合同状态，但不直接清空购买占位。已知末次付款必须有对应本地收据；没有末次付款字段时，历史查询必须完整追到本次关闭观察时间。核账未完成时保留同渠道及跨渠道购买保护；重启后保护仍存在，查询恢复后可以正常解除。已经确认入账的末次付款继续通过付费周期阻止重叠购买，不因为旧历史查询故障误伤正常取消和已付权益。未付款的取消订单核清后可正常释放。
2. **退款通知关联原扣款。** Webhook 只保存退款 ID、原 sale_id 等标识，消费时通过认证网关读取 `/v1/payments/refund/{id}` 和原 sale，核对退款状态、交易关系、订阅、美元金额及退款不超过原价。成功或部分退款立即冻结对应权益和未来月份，保留已有争议证据；陈旧 COMPLETED 查询不能重新发放。退款早于扣款成功通知到达时，直接创建不可用的已退款周期，不先暴露可用积分。缺少 sale_id 的历史队列通知仍可权威补查；关联或读取失败保留重试，不再无条件完成。
3. **付款链接返回前强制复核合同。** 首次创建和恢复待付订单均复核实际合同价格、计费周期、数量和费用，后台可重试的收据异常不再吞掉面向用户的合同校验。变价、错周期或额外税费均拒绝返回审批链接；原计划恢复后可沿用原订单重试，停售不影响正确旧单续付。

不新增数据库迁移，不改套餐价格、月度积分额度、付款成功记账规则及其他渠道的收款开关。沿用既有 V78/V80/V82/V84 等前置结构和账户锁、版本校验；没有复制任何生产私有配置到验证目录。

## 验证

- 工作树：`D:/qf-paypal-annual-1205`，基于已包含同事改动的本地 main `a0feb89b`。
- 新增 `PayPalSubscriptionSafetyTest`：19 项保护场景全部通过，覆盖月付/年付变价、旧单恢复、额外税/错周期、未核账取消、跨渠道阻止、进程重建、查询恢复、正常未付款取消、历史分页、退款先到、部分退款、原交易陈旧状态、错误关联及失败重试。
- `PayPalMembershipGatewayTest` 新增 1 项 v1 退款只读路径及路径注入拒绝验证，通过。
- 后端相关回归 `mvn verify`：353 次测试执行通过，0 失败、0 错误、0 跳过；包括 PayPal、Stripe 订阅、微信会员、Webhook Inbox、会员音乐权益及原审计回归。计数为该轮执行数，包含 JUnit 继承测试的重复执行。
- 前端 `monthly-membership.test.ts`：29 项通过，保留已有年付、月付及 PayPal 提交行为。前端业务代码未修改。
- 首轮保护回归发现“已入账的长历史会员正常取消”兼容问题，已按末次付款凭据加付费周期保护修正；最终上述回归通过。
- 日志：`.validation/paypal-safety-regression.log`、`.validation/paypal-safety-frontend.log`；新增用例报告在 `Qingfeng_AI_Music/qf-server/target/surefire-reports`。

验证使用 H2 隔离内存库和渠道响应替身；没有访问生产库、真实 PayPal Sandbox/Live 扣款退款接口。生产商户对 v1 退款查询的实际可用性、真实支付回调和生产 MySQL 权限仍需在获准发布时验收。本地验证不代表这些生产验收已经完成。

官方接口依据：[退款资源字段](https://developer.paypal.com/api/deprecated/payments/v1/definitions/refund/)、[v1/v2 查询路径与字段区别](https://developer.paypal.com/api/rest/integration/payments-api/v1-v2-migration)、[订阅回调事件](https://developer.paypal.com/api/rest/webhooks/event-names/)。
