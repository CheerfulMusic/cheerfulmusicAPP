# 第三步 · Stripe 银行卡月付

## 用户操作和资金流

| 用户操作或渠道事件 | 服务端处理 | 用户结果 |
|---|---|---|
| 已登录账号在充值页选择月会员 | 校验该账号的购买权限，向同一商户读取价格，核对美元金额、月周期和计费数量，创建 Stripe 托管订阅结账页 | 用户在 Stripe 界面授权每月扣款 |
| 重复点击或结账中断 | 保留账号唯一待处理订单，用同一个幂等键恢复结账；未付款的结账会话约两小时到期 | 可以继续原订单。会话过期核实后可重选档位 |
| 首期或续期付款成功 | 验签后记录账单通知，后台向 Stripe 回查订阅归属、价格、币种、实付金额、支付凭证和账期；按账单号幂等写入 V68 周期账本 | 同一张已付月账单只发一次积分。有效期采用 Stripe 账单行的起止时间 |
| 用户返回充值页 | 从本地账本读取本期已付截止时间。如 Stripe 正在处理，页面提供刷新入口 | 关闭浏览器也能到账 |
| 续期、验证失败 | 保留当期权益至原到期时刻。未结清的新账单等待渠道收款；用户可从充值页进入本人 Stripe 托管账单处理付款 | 扣款成功并核验后开放新周期 |
| 关闭自动续费 | 请求 Stripe 设置期末取消，核对远端订阅号和账号归属后展示已关闭 | 当前已付周期可继续使用，到期停止续费 |
| 通知丢失或乱序 | 复用现有支付任务，在已登记的结账记录中按到期检查时间分批回查，分页核对订阅的已付账单。缺失账单进入原有持久化支付队列 | 重启、重放或延迟到达仍按同一账单结算 |

每次读余额和消费时，账本校验当前时间是否处于已付区间。即使后台任务延迟，上期剩余会员积分也会准时失效。后台任务负责付款核对和补发。历史余额、已发赠分按各自原有规则处理。

## 正式接入配置

使用项目现有 Stripe 商户和银行卡支付渠道。在 Stripe **Live** 模式下建立或核对三个标准固定金额的美元月付价格。商户账号需能实际收款及使用 Billing。后台读取下列 `price_...` ID 进行校验。项目只保存价格 ID 和付款引用，银行卡由 Stripe 托管。

| 服务端私有配置 | 对应的正式报价 |
|---|---|
| `qingfeng.stripe.memberships.basic-price-id` | USD 9.90/月，100 积分 |
| `qingfeng.stripe.memberships.standard-price-id` | USD 25.90/月，300 积分 |
| `qingfeng.stripe.memberships.premium-price-id` | USD 49.90/月，700 积分 |

1. 沿用现有 `qingfeng.stripe.environment=live`、商户号、私有 API 凭据和该正式端点的签名密钥。核对 API 凭据具有读取账号、价格、Checkout 会话、订阅、账单和 PaymentIntent，以及创建结账会话和更新订阅的权限。正式账号和价格的实际可用性以该商户 Dashboard 为准。
2. 在原正式事件端点 `https://cheerfulmusic.com/api/public/stripe/webhook` 保留已接收的历史业务事件，补充 `checkout.session.completed`、`checkout.session.expired`、`invoice.paid`、`invoice.payment_failed`、`invoice.payment_action_required`、`customer.subscription.updated` 和 `customer.subscription.deleted`。核对事件数据版本 `2025-03-31.basil` 和验签配置。扣款重试和用户邮件按商户在 Billing 中的设置执行。[Stripe 订阅事件](https://docs.stripe.com/billing/subscriptions/webhooks) · [账单付款凭证](https://docs.stripe.com/api/invoice-payment/object)
3. 部署审批时，按仓库发布流程备份并执行 V68、V69，与积分写入实例同步切换，核对支付后台任务。确认当前账号符合现有 Stripe 购买开放范围后，设置 `qingfeng.stripe.memberships.enabled=true`。默认值为 `false`。关闭新购后，已有自动续费仍由 Stripe 执行；应继续接收通知，并保留用户的取消入口。
4. 正式渠道验收时用经授权的真实账号结账，核对 Stripe 的订阅号、账单号、付款状态和本地周期、积分流水。再验一次重复通知和期末取消。下一次实际扣款产生后核对第二个账期。在只有首付凭证时，验收记录仅登记首期。
5. 当前三档只自动结算标准整月、全额实收的一项固定月费。手工标记已付、折扣、抵扣、按比例调价、退款和争议需要单独核对，客服应保留账单号和处理记录。增量包与当期升档使用后续步骤的独立商品及结算规则。
