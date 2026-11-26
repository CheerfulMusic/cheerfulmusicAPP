# 青风音乐运营后台

独立构建的员工应用。正式入口预留为 admin.cheerfulmusic.com，管理 API 复用 Java 服务。

## 本地界面

在 D 盘工作树的本目录运行 `npm ci`、`npm test`、`npm run build`。运行 `npm run dev -- --mode demo` 打开 http://127.0.0.1:5174/。演示只用当前浏览器的数据，生产构建不会打包演示入口。Vite 的普通开发模式将请求转发至本机 Java 服务。

## 隔离联调

后端测试启动类 `com.qingfeng.preview.OperationsPreviewLauncher` 只监听本机 18082，参数为创作者前端的 `public/media` 绝对路径。可在 D 盘工作树使用 IntelliJ 的 **Operations Integration - Backend** 启动。它为推荐、发行和员工账号初始化同一个 H2 内存数据库。重启会重置数据。

1. 运营后台运行 `npm run dev -- --mode integration`，打开 [员工后台](http://127.0.0.1:15176/)。点击「使用公司账号登录」通过本地身份服务登录为演示运营员工。
2. 在创作者前端 `Qingfeng_AI_Music_VUE/.env.development.local` 添加 `VITE_DISTRIBUTION_LOCAL_BACKEND=true`，照常启动开发前端。

   打开 [全球发行](http://127.0.0.1:5173/distribution)，在「我的作品」选择录音版本和平台，确认订单后用模拟支付、填写资料并提交审核。模拟下单时会从原账号的授权播放接口读取该版本和封面，副本及订单保存在本地隔离库。也可使用「联调歌曲」走同样的流程。员工可在连接同一联调后端的运营后台处理这笔申请。

   若联调后端使用自定义本机端口，创作者前端设置 `VITE_DISTRIBUTION_LOCAL_PORT`，运营前端通过 `VITE_OPERATIONS_API_PROXY_TARGET` 指向同一端口。

## 发行运营工作台

「全球发行订单」的支付详情可打开对应发行申请。具备审核权限的员工可查看送审材料和付款状态。财务权限用于查看金额、退款和渠道失败代码。

发行队列按订单号、用户编号、歌曲、处理状态和平台查询。每个平台独立登记邮件收件人、实际发送时间、回执、失败原因和上架链接。运营通过公司邮箱人工发送材料，后台保存操作者和登记时间。可用 `qingfeng.distribution.delivery.<平台编号>.recipient` 提供收件预填值。未配置的渠道由运营填写实际收件邮箱。

首次准备正式发行表时依次应用 `V1__orders_and_payments.sql` 和 `V2__operations_workbench.sql`。已有发行数据时，在停止发行写入期间执行 V2，再运行 `backfill_workbench.mysql.sql` 补齐旧订单的查询字段和平台状态。已有审核操作保留原始操作者与时间。

## 发行运营待办

工作台显示待审核、待投递、已付款待填资料、待补件及待处理的平台投递失败。申请数量按订单计，投递失败按平台计。失败列表通过审核记录读取最近一次失败原因和时间，链接打开指定平台。恢复待投递后该项从失败列表移除。付款已异常、暂停处理的订单仍可在发行申请的「付款状态异常」中查询。

财务账号可按支付结果待核对、退款失败和退款处理中满 24 小时查看相关订单。超时按仍处于处理中的退款记录时间计算。工作台实时查询已有订单与退款表，这部分无需新建表。

## 发行渠道管理

「全球发行 → 渠道管理」支持调整已有平台的显示顺序、启停、人民币单价和默认投递邮箱。保存后，创作者重新选择渠道时会读到新配置。如果确认页使用了旧报价，下单会返回更新提示并要求重新确认。

首次配置从现有平台价格和投递邮箱初始化。后台保存后，以最新渠道版本为准。启停只影响新下单，已有订单继续按成交价收款、审核与投递。投递表单会取当前默认邮箱，已登记的收件人与回执保存在原操作记录里。配置保存会记录变更前后内容、操作人和时间。

隔离联调启动类会给演示运营员工授予渠道管理权限。获准在正式环境启用或升级时，先在发行库应用 `db/distribution/V3__channel_management.sql`，再将已启用员工的 `ops_staff.id` 登记到 `distribution_channel_staff.staff_id` 授权。发行审核和财务查询权限分别管理。该脚本沿用发行模块的独立迁移目录。

## 正式发行收款

「支付订单」下的「全球发行订单」支持按用户编号或发行订单号查询，并分别筛选支付状态和退款状态。支付详情显示渠道失败代码和已退金额。退款状态来自 Stripe 回调，后台提供查询。

正式建表脚本为 `db/distribution/V1__orders_and_payments.sql`。发行、支付、退款和审核记录独立于积分账本。正式配置默认关闭，启用时需要先准备发行表、运营表和现有 Stripe 支付回调。现有积分支付的 MySQL 账本就绪校验仍用于判断 Stripe 回调是否可用。

正式模式使用已有的人民币微信支付渠道。配置 `qingfeng.distribution.enabled` 和 `qingfeng.distribution.accepting-new-payments`，通过 `qingfeng.distribution.prices` 配置平台和人民币分价，例如 `spotify=5000,apple=7500`。同时配置 `qingfeng.distribution.payment-terms-version`、`qingfeng.distribution.authorization-version` 和相应的 `payment-terms-url`、`authorization-url`。创作者前端构建使用 `VITE_DISTRIBUTION_ENABLED=true`。

多渠道收款通过 `qingfeng.distribution.multichannel.enabled` 启用，启用前在发行库应用 `db/distribution/V4__checkout_attempts.sql`。
`qingfeng.distribution.multichannel.methods` 以逗号配置 `WECHAT_PAY,CARD,APPLE_PAY,PAYPAL` 的子集。
微信支付使用订单的 CNY 平台成交价。`qingfeng.distribution.multichannel.usd-prices` 用 `平台ID=美元分价` 配置
银行卡、Apple Pay 和 PayPal 的独立美元报价。某订单任一平台缺少美元报价时，仅显示有完整报价的方式。
新单仍受发行总开关和渠道就绪状态约束。

本地验证使用 `DistributionPaymentHttpTest`，在独立 H2 库执行发行 DDL，以离线 Stripe HTTP 响应和测试签名跑正式下单、回调处理和员工查询。测试复用现有的商户级收件箱 H2 迁移。生产的 MySQL 账本就绪检查继续由该环境的金融测试覆盖。

## 内容运营首次接管

首次发布青风推荐、广场轮播、风格歌单或首页热歌栏目时，先点「导入前台现有内容」。浏览器打开对应的前台页面，读取加载完成后的曲目与顺序，并保存接管前快照和当前草稿。广场轮播同时保留已有横幅，风格区同时保留方卡和横卡分组。导入后前台继续使用原有规则。

发布前核对新增、移出和顺序变化。清空或停用需要确认前台影响。发布后可从「发布记录」恢复接管前快照，恢复会生成一条新版本。首页热歌导入当前候选曲目，前台仍按实时热度排序。

隔离联调需使用同一 Java 实例和支持采集的前台版本。集成模式默认读取 `http://127.0.0.1:15177`，普通开发模式默认读取 `http://127.0.0.1:5173`。使用其他地址时，在构建或启动后台前设置 `VITE_EDITORIAL_SOURCE_ORIGIN`。集成模式可用 `VITE_OPERATIONS_API_PROXY_TARGET` 指定隔离后端。

## 广场轮播横幅

在「广场轮播」的曲目行打开「横幅设置」，可上传桌面和手机图片，设置跳到该公开歌曲的详情或自定义链接，填写北京时间的起止时间。图片接受不超过 5 MB 的 JPG 或 PNG。留空手机图片会使用桌面图片，留空开始时间则发布即生效，留空结束时间则持续展示。定时配置随草稿发布一起生效，前台已打开的页面也会在已发布的时段边界刷新轮播。

图片保存在运营库，并通过发布版本引用。上传只刷新后台预览，前台在轮播发布生效后才能请求图片。回滚同时恢复图片、跳转和原定的时间窗口。正式启用上传前须应用 `db/operations/V2__carousel_banner_images.sql`。隔离联调启动类会自动准备该表。

## Java 接入

- 运营模块默认关闭。获准启用时核对主库基线，再单独执行 `db/operations/V1__editorial.sql` 准备运营表，再配置 `qingfeng.operations.enabled=true`。
- 在员工身份平台登记独立 OIDC 客户端，Spring 注册名为 `operations`，回调地址为 `https://admin.cheerfulmusic.com/api/admin/auth/callback/operations`。公司身份平台负责多因素认证。员工首次开通时，在 `ops_staff` 登记其稳定标识。identity_key 是 UTF-8 编码的 issuer、换行符和 subject 拼接后的 SHA-256 小写十六进制。
- 反向代理将后台域名下的 `/api/admin/**` 及试听所需的公开媒体路由转给 Java。用户域名只公开用户端和公共配置接口。员工应用使用后台同源 API。
- 运营发布在一个事务中记录不可变版本和操作者。未发布过的栏目继续使用现有展示规则。已发布的空栏目保留其版本，公开接口按空配置返回。
- 发行审核接口在隔离联调中读取创作者实际提交的版本，记录审核与逐平台状态变化。正式模式接入 Stripe 人民币微信支付，平台价格和协议由配置提供。员工生产账号和渠道投递由正式运营流程处理。
