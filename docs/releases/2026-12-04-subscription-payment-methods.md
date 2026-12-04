# 订阅付款方式

> 后续调整：新建 PayPal 订阅已改为现有商户直连。以下 Stripe PayPal 内容仅保留为历史方案，正式启用请以 [PayPal 直连月订阅](2026-12-04-paypal-direct-subscriptions.md) 为准。银行卡和 Apple Pay 仍走 Stripe，旧 Stripe PayPal 待付订单保留恢复及取消能力。

## 本次范围

会员购买增加银行卡、Apple Pay、PayPal 三种选择；国际微信订阅暂缓。三档价格、积分、到期清零规则不变。PayPal 订阅按已确认方案通过 Stripe 处理，现有 PayPal 直连增量包订单继续沿用原流程。

Apple Pay 在 Stripe 中使用 card 类型；选择后前往托管 Checkout，是否显示钱包由设备、地区及钱包条件决定，用户也可以在收银台使用银行卡。PayPal 订阅创建仅指定 paypal 类型，不会创建 PayPal Orders v2 单次付款。

Stripe 订阅、支付核对、退款核对、补差价升级和积分账本继续使用同一套处理。浏览器返回不作为付款依据。无需创建 PayPal 原生的三个订阅 Plan。

## 数据库与兼容

新增迁移 `V77__membership_checkout_payment_method.sql`，在 `stripe_membership_checkout` 增加 `payment_method`。历史订单默认 card，新订单保存用户选择，恢复时沿用保存值。变更待付款方式需要先取消原待付订单，避免幂等键对应不同的请求。

历史 card 创建请求保持原参数，兼容响应丢失后的幂等恢复。旧库未迁移时仅开放原银行卡流程，新钱包入口显示未开通。本次开发不执行生产迁移。

## Stripe 后台配置

2026-12-04 只读核对：当前默认 Stripe 付款配置中 Apple Pay 可用且开启；PayPal 的 available=false、display_preference=off。此次开发未修改正式后台配置。

1. 使用当前实际收款 Stripe 账号进入 [付款方式设置](https://dashboard.stripe.com/settings/payment_methods)。
2. 打开 PayPal，连接需要收款的 PayPal 商户账户。已有 PayPal 直连密钥不会自动完成 Stripe 与 PayPal 的连接。
3. 确认 PayPal 周期付款授权已获准。若后台显示待审核，按 Stripe / PayPal 提示补充资料并等待结果，不将单次收款已开通当作周期付款已开通。
4. 核对商户注册地区。当前只读核对为 GB；程序仍会对真实 API 返回的商户地区进行校验，不能用服务器所在地区代替。
5. 在私有配置中明确启用：

```properties
qingfeng.stripe.memberships.paypal-enabled=true
qingfeng.stripe.memberships.paypal-recurring-approved=true
qingfeng.stripe.payment-methods.apple-pay.enabled=true
```

前两个开关默认 false，仅在后台连接与周期授权核实后设置。继续沿用现有 Stripe 价格 ID、Webhooks 和上线开关。不要将密钥写入文档或仓库。

使用托管 Checkout 时 Apple Pay 无需单独添加 Apple 商户证书；若以后改为本站嵌入式表单，需按官方要求注册支付域名。

## 国际微信之后申请的内容

现有接法是 Stripe WeChat Pay，需要申请的是 **WeChat Pay recurring payments private preview**，即周期扣款预览资格。官方入口：[WeChat Pay recurring payments](https://docs.stripe.com/payments/wechat-pay#wechat_recurring_beta_preview)。该权限与普通微信单次收款权限不同。

可在页面登记邮箱，并向 Stripe Support 提供商户 Account ID、网站、会员服务说明、月价格、币种、预计交易规模、授权及取消续费流程，确认该账户能否获准。以上资料为沟通准备建议，最终以 Stripe 实际要求为准。

当前文档明确普通 Checkout subscription / setup 模式不支持微信；周期扣款预览仅支持 off-session。即使获得预览资格，也需要确认初次授权方式、API 版本和商户可用币种，再另行开发，不能直接增加 wechat_pay 参数。

## 验证与发布

本地隔离验证覆盖付款方式选择、待付恢复、取消、地区及权限限制、首期入账、续费核对、重复通知和历史银行卡请求兼容。真实 Apple Pay 钱包展示与 PayPal 正式周期授权仍需对应商户配置和渠道验收。

本次完成开发、测试、合入本地 main 后清理临时构建目录。生产迁移、Stripe 后台配置和服务器发布不由本地合并自动执行。
