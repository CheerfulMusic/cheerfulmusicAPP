# 网站标价与付款总额一致

本次本地修改不连接商户 API 执行写入，不发布服务器，不迁移生产数据。

## 收费口径

| 项目 | 最终支付（USD） | 积分 |
| --- | --- | --- |
| 基础会员 | 9.90/月 | 100/月 |
| 创作会员 | 25.90/月 | 300/月 |
| 进阶会员 | 49.90/月 | 700/月 |
| 增量包 | 13、26、39……130 | 100、200、300……1,000 |
| 基础升创作 | 16.00 | 增加200 |
| 创作升进阶 | 24.00 | 增加400 |
| 基础升进阶 | 40.00 | 增加600 |

网站标价已经包含适用税费。公司承担渠道手续费。会员升级保持原到期日；加购积分随当前付费周期结束清零。
以20%税率的9.90美元订单为例，不含税销售收入8.25美元，税额1.65美元；支付渠道手续费还需从公司收入扣除。
税率由交易实际适用规则确定，不统一写死20%。税费计提、申报缴纳与平台手续费结算分别处理。
网站统一美元计费；发卡行或买家主动选择换汇产生的费用由相应机构决定。

## 本地实现

- Stripe新订阅只接受 `tax_behavior=inclusive` 且带 `metadata.qf_tax_policy=inclusive_v1` 的替换价格。
- 含税价格创建的收银台启用自动计税、收集账单地址，并关闭自动换币报价。税额包含在价格内。
- 新订阅、新Stripe增量包在本地订单预留事务中保存完整的Checkout请求，再向Stripe发起创建。重试读取已保存的请求，不随Price元数据、回跳地址或配置变化重组请求体。
- 历史已知Checkout继续查询原Session；没有请求快照且创建结果不明的历史订阅只做提供方查询与核对，不重新创建。历史增量包保持原请求格式，避免改变已发出的幂等请求。
- 请求快照绑定原商户和支付环境；存在其他商户或环境的快照时，停止重建原订单并转入核对，不当作没有快照的历史订单处理。
- 三档Price通过含税策略、金额、美元币种、月度周期和商户环境校验后，才开放Stripe新购。页面通过独立预检接口获取结果，后台也定期检查，结果短期缓存。普通会员状态查询不请求Stripe Price API。
- 预检失败只关闭对应的新购通道，不撤销已有付费权益，也不阻断历史账单对账。创建前仍重新检查所选Price，防止缓存期间配置漂移。无效的账单Price ID不能匹配空白的旧价格配置。
- 升级的预览总额必须等于两档网站价格之差。对含税税额、税前金额和行项目交叉核验，前端不会放行额外加税的报价。
- 已存在的旧升级请求、已付税前账单继续按原快照对账，避免丢失真实付款。
- 旧升级报价若高于两档差额，页面不再提供继续付款，提供取消原升级单的入口。取消先持久化意图，再核对原账单；确认未付时作废账单并确认原订阅未发生升级，才释放升级占位。若付款已成功，则按真实付款结算；结果未知继续核对，不直接标记取消或自动退款。
- 未确认的取消保留原订单占位，后台至少间隔2分钟继续核对，避免每轮调度重复请求Stripe。
- 前端HTTP响应解析同时兼容新含税报价和历史报价；发起新的升级付款必须明确收到 `taxIncluded=true`，且总额等于两档差额。
- PayPal直连只允许无额外税项的固定总额计划或含税计划，拒绝税外加收、额外开通费等影响报价的设置。
- Stripe新增量包显式设置含税单价、关闭Adaptive Pricing，并保存完整请求快照；十档金额固定为13美元的倍数。其余通道继续按订单固定总额核对实付金额。现有PayPal/增量包不会自动复用Stripe Tax；适用税额仍需公司账务按实际资料核算，不伪造为零税。
- Stripe续费接受配置中的新Price及各档 `*-legacy-price-ids`，原始订阅订单、历史付款、积分记录保持原值。

本次增加 `V81__stripe_checkout_requests.sql`，用于保存Checkout请求。已保留主分支的V80财务对账迁移，两个迁移版本不重号。
V81表不存在时，Stripe新订阅和新会员增量包停止创建；已有付费权益和历史订单查询、对账继续按现有表处理。
新表纳入业务数据库保护策略，不授予普通业务账号任意写入权限；部署前应按既有财务写入账号方案核对授权。
目前未向生产数据库执行V81或其他迁移。
不新增完整税务总账或自动报税系统；Stripe账单内的税额、支付平台的手续费明细与原始支付证据用于财务对账。

## 后续正式切换（需要单独授权，不能只更新网页）

1. 备份商户价格、订阅状态、订单快照、应用配置和数据库；固定发布提交并完成发布检查。
   按实际线上版本审核并执行尚未上线的迁移，包含V80、V81；核验财务写入账号对新表的权限后，再启用本次新购功能。
2. 运行 `python scripts/stripe-inclusive-prices.py` 查看纯本地预览。该命令不会联网或写入商户配置。
3. 经授权后，使用该工具的 `--apply --props <私有配置文件> --state-dir <D盘独立目录> --environment live` 创建三档替换Price。
   工具复用原Product及其税务分类，核验商户、环境、币种、月度周期、金额和税费策略。
   保存原Price、请求体、幂等键和新Price，并生成私有配置文件；工具不会直接修改应用配置、订阅或扣款。
   中断后恢复相同state目录；超过23小时仍未确认的创建请求先人工核对，不能用新幂等键盲目重建。
4. 核对税务登记、产品税务分类和自动计税能力；将生成的新Price配置和legacy Price列表用于待发布版本。
5. 核对并关闭仍可付款的旧税前Checkout。已经支付、付款处理中或创建结果不明的订单先对账，不能直接当未付款关闭。
6. 逐个预览现有Stripe订阅替换价格的结果，再按订阅item ID替换成同档含税Price：
   `items[0][id]=原item`、`items[0][price]=新Price`、`items[0][quantity]=1`、
   `proration_behavior=none`、`billing_cycle_anchor=unchanged`、`metadata[qf_tax_policy]=inclusive_v1`、`automatic_tax[enabled]=true`。
   保留自动计税、原到期日和取消续费状态，不新增订阅item，不开立即时补差账单。
   每次变更后检查下次账单总额等于网站标价，记录审计证据；已有pending update或schedule的订阅单独处理。
7. PayPal现有固定总额计划若已与标价一致，无需重建用户合约。需展示渠道税项时，先按实际适用税率配置inclusive模式，单独验收。
8. 部署经过验证的版本，验证新购、续费、升级、加购、取消续费、历史对账及积分只到账一次。

未完成价格配置及现有订阅迁移前，不能宣称线上所有用户已按含税标价续费。
将代码合入本地main与发布线上、修改商户配置分别执行。

## 本地验证

2026-12-04：前端全量177个文件、1,681项测试通过，前端类型检查及生产构建通过。
价格准备工具、PayPal目录、发布检查及业务数据库权限脚本的49项Python测试通过。
后端迁移保护、请求恢复、订阅积分及升级取消的90项专项测试通过，`mvn verify` 完成JAR打包。
后端回归在提交 `84d59db5` 上执行：共2,846项，其中2,447项通过、399项按环境条件跳过，0失败、0错误，所有模块构建成功。随后收尾版本补充了取消核对的重试间隔，重新执行上述90项专项回归，90项全部通过并重新完成JAR打包。
另按默认测试命名范围运行后端回归，明确排除下列7类没有配套专用库的强制MySQL验收；这不代表这些验收已通过：

- `CreditCarryForwardCutoverMySqlTest`
- `CreditEntitlementV40MySqlMigrationTest`
- `CreditHistoricalCutoverMySqlTest`
- `DisputeOverlapMySqlTest`
- `IntegratedCreditAccountMySqlTest`
- `IntegratedPaymentApplicationMySqlTest`
- `LegacyCore40ApplicationMySqlTest`

命令仅使用 `-Dtest` 排除上述类，没有修改它们的验收条件。其余依赖外部资源且默认禁用的测试仍按原条件跳过。
验证使用进程内H2及注入的支付提供方响应，未执行生产数据库写入、真实扣款或商户目录写入。
外部MySQL/Redis/RabbitMQ等环境验收与官方Sandbox、正式支付验收不包含在上述本地已验证能力中。

## 官方依据

- [Stripe价格含税/税前规则及不可变字段](https://docs.stripe.com/tax/products-prices-tax-codes-tax-behavior)
- [Stripe替换订阅价格](https://docs.stripe.com/billing/subscriptions/change-price)
- [Stripe关闭按比例补差](https://docs.stripe.com/billing/subscriptions/prorations)
- [Stripe幂等请求及参数一致性](https://docs.stripe.com/api/idempotent_requests)
- [Stripe作废待付款升级账单](https://docs.stripe.com/billing/subscriptions/pending-updates)
- [Stripe Adaptive Pricing与换汇展示](https://docs.stripe.com/payments/currencies/localize-prices/adaptive-pricing)
- [PayPal订阅税项inclusive默认值](https://developer.paypal.com/api/subscriptions/v1/definitions/subscription/)
