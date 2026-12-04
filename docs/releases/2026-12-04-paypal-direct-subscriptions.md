# PayPal 直连月订阅

## 本次范围

银行卡、Apple Pay 继续由 Stripe 处理。新增 PayPal Subscriptions 直连，复用已有 PayPal 商户、应用凭据及正式回调入口，不要求开通 Stripe PayPal。Stripe 旧待付订单可恢复或取消，新 PayPal 订阅走独立直连接口。

价格及积分为基础 9.90 美元 / 100 积分，创作 25.90 美元 / 300 积分，进阶 49.90 美元 / 700 积分。PayPal 订阅计划只定义金额和月周期，积分由本系统在核对付款后发放。

本步完成首期授权、付款核对、续费、停止续费、待付取消和恢复、退款及争议资金保护、跨 Stripe / PayPal 重复订阅拦截。PayPal 补差价升级需要独立的补款与改档授权流程，本步不开放该按钮；Stripe 原升级流程继续保留。

## 支付与周期

- 创建 PayPal 订阅时保存账号、三档计划 ID、价格和积分快照，按本地请求 ID 使用固定 PayPal-Request-Id。
- 首次授权完成或状态 ACTIVE 本身不发积分。服务端重新读取订阅、计划及对应时间范围的交易记录，核对金额、币种、归属和付款状态后才记账。
- 以 PayPal 的 next_billing_time 确认期末，结合已存前一期期末、订阅起始时间及付款时间建立付费周期。旧付款不能覆盖未付的新周期。
- 重复通知及重复查询不重复发放积分。会员积分及所购增量包按原周期到期失效。
- 取消请求先持久化，再调用 PayPal；未确认远端取消时保留本地订阅占位，不误报取消成功。关闭续费不删除已付款周期。
- 退款状态核对后，该周期的资金及积分转为不可使用；重复或较旧的 completed 读取不会自动解除保护。争议通过 PayPal 的认证详情关联到原交易后进入保护状态，恢复须走核对流程。
- 同一账号在 Stripe 或 PayPal 已有自动续费订阅、待付占位或尚未结束的付费周期时，阻止另开一个重叠的订阅。

定时核对复用 PayPal 对账任务。现有 Webhook 验签及持久化收件箱仍生效，回调仅保存关联标识，不保存买家邮箱等完整资料。迁移前旧数据库沿用原流程。

## 数据库迁移

新增 `V78__paypal_direct_memberships.sql`，创建 `paypal_membership_checkout` 和 `paypal_membership_payment`。两表纳入生产数据库保护表清单，按项目发布流程备份、迁移并授予业务角色必要的 SELECT / INSERT / UPDATE 权限。本地验证使用隔离数据库，不向线上主库写测试订单或迁移。

会员状态沿用 `/api/app/stripe/membership` 作为兼容查询入口，返回实际 provider 和各渠道可用性；新增操作接口为：

- `POST /api/app/paypal/membership/checkout`
- `POST /api/app/paypal/membership/checkout/{id}/cancel`
- `POST /api/app/paypal/membership/stop-renewal`

## 建立三档正式计划

`scripts/paypal-membership-catalog.py` 默认只输出商品和三档请求预览，不访问网络。可在确认环境及价格后，通过已有私有配置和物理 D 盘状态目录执行显式初始化：

```powershell
python scripts/paypal-membership-catalog.py --apply --environment live --props E:/qingfeng_AI_music/.secrets/production-main.local.properties --state-dir D:/qingfeng-validation/paypal-membership-live-catalog
```

工具只创建商品和三个无限期月付计划，不创建任何客户订阅、不授权或扣取用户款项。每次请求在发送前保存幂等键和请求快照，重试沿用同一状态目录。无法确认的较旧请求会停止自动重试，以免创建重复计划。已有计划或同名商品时，需要先核对已有目录。

计划核验成功后，工具在指定状态目录写入 `paypal-membership-plans.properties`。把三个计划 ID 放入私有部署配置，完成迁移和回调配置后再启用：

```properties
qingfeng.paypal.memberships.enabled=true
qingfeng.paypal.memberships.basic-plan-id=P_实际基础计划
qingfeng.paypal.memberships.standard-plan-id=P_实际创作计划
qingfeng.paypal.memberships.premium-plan-id=P_实际进阶计划
qingfeng.paypal.memberships.return-url=https://cheerfulmusic.com/recharge
```

上面的 P_ 是示意占位，实际计划 ID 为 PayPal 返回的 P- 开头标识。已有 PayPal 凭据和商户 ID 不写入仓库。继续使用现有 PayPal 正式环境、上线开关与回调验签配置。

## 回调配置与启用核验

在现有 PayPal 应用的 Webhook 配置中保留原事件，补充 BILLING.SUBSCRIPTION.*、PAYMENT.SALE.COMPLETED、PAYMENT.SALE.REFUNDED、PAYMENT.SALE.REVERSED 和相关 CUSTOMER.DISPUTE.*。继续指向 `/api/public/paypal/webhook`，确保私有配置 webhook-id 对应同一正式应用和回调。

正式启用前核对三档计划价格、货币、周期及 ACTIVE 状态，验收用户授权、首期及下一期付款、取消与失败恢复。本机自动化验证和模拟提供方不能代替真实渠道验收。开发合入本地 main 不等于执行线上迁移或发布。
