# 青风音乐运营后台

独立构建的员工应用。正式入口预留为 admin.cheerfulmusic.com，管理 API 复用 Java 服务。

## 本地界面

在 D 盘工作树的本目录运行 `npm ci`、`npm test`、`npm run build`。运行 `npm run dev -- --mode demo` 打开 http://127.0.0.1:5174/。演示只用当前浏览器的数据，生产构建不会打包演示入口。Vite 的普通开发模式将请求转发至本机 Java 服务。

### 本机实时系统监控

本机员工后台的「系统 → 实时系统监控」打开 [只读监控台](http://127.0.0.1:15177/system-monitor)。该入口复用管理后台组件，运行在独立的 macOS 用户 LaunchAgent 中。快照接口只接受本机同一系统用户的请求，页面不持有工作台或供应商凭据。

在构建工作树的管理后台目录执行 `npm run build -- --mode local-monitor --outDir <本地监控制品目录>`。首次安装用 `python3 ../scripts/local-system-monitor/install_macos.py --dist <制品目录> --collector <既有峰会采集器目录> --redis-observer <既有Redis探针目录>`。可用 `--receipt <文件>` 导入既有聚合核验回执。安装器备份原本机采样脚本，并原子替换下一轮使用的脚本。原峰会任务退出后，监控进程接续调用同一个只读采集入口。

浏览器每 10 秒读取共享快照。业务聚合从 B 只读副本读取，复制未就绪或延迟超过 30 秒时暂停采用该批业务数据。CPU 使用率需要两个连续样本；注册耗时来自同一节点的成对业务日志。模型账户账单以带单位和来源时间的回执为准。Redis 探针沿用 30 秒周期，ALB 公网入口和 CDN 每两分钟探测一次，ALB 控制面沿用最近的核验回执。已过期值可在页面查看采样时间。macOS 用户注销或机器休眠期间会中断采集。

## IDEA 本机账号登录

普通开发模式的后台默认通过本机 `5174` 把 API 转发到 IDEA 启动的 `127.0.0.1:8080`。
运营表准备好后，可在 IDEA 的后端配置中导入未提交的私有属性文件，设置 `server.address=127.0.0.1`、
`qingfeng.operations.enabled=true`、`qingfeng.operations.local-admin.enabled=true`，并通过
`qingfeng.operations.local-admin.password-hash` 提供 BCrypt 哈希。
在 `ops_staff` 登记 `identityKey("urn:qingfeng:operations:local-idea", "admin")` 对应的员工和权限。
普通开发模式点击「使用员工账号登录」。公司单点登录仍可用于正式员工入口。

## 隔离联调

后端测试启动类 `com.qingfeng.preview.OperationsPreviewLauncher` 只监听本机 18082，参数为创作者前端的 `public/media` 绝对路径。可在 D 盘工作树使用 IntelliJ 的 **Operations Integration - Backend** 启动。它为推荐、发行和员工账号初始化同一个 H2 内存数据库。IDEA 联调配置使用美元模拟支付，选 Apple Music 单个平台的订单金额为 US$0.01。重启会重置数据。

1. 运营后台运行 `npm run dev -- --mode integration`，打开 [员工后台](http://127.0.0.1:15176/)。点击「使用员工账号登录」通过本地身份服务登录为演示运营员工。
2. 在创作者前端 `Qingfeng_AI_Music_VUE/.env.development.local` 添加 `VITE_DISTRIBUTION_LOCAL_BACKEND=true`，照常启动开发前端。

   打开 [全球发行](http://127.0.0.1:5173/distribution)，在「我的作品」选择录音版本和平台，确认订单后用模拟支付、填写资料并提交审核。模拟下单时会从原账号的授权播放接口读取该版本和封面，副本及订单保存在本地隔离库。也可使用「联调歌曲」走同样的流程。员工可在连接同一联调后端的运营后台处理这笔申请。

   若联调后端使用自定义本机端口，创作者前端设置 `VITE_DISTRIBUTION_LOCAL_PORT`，运营前端通过 `VITE_OPERATIONS_API_PROXY_TARGET` 指向同一端口。

## 发行运营工作台

「全球发行订单」的支付详情可打开对应发行申请。具备审核权限的员工可查看送审材料和付款状态。财务权限用于查看金额、退款和渠道失败代码。

发行队列按订单号、用户编号、歌曲、处理状态和平台查询。每个平台独立登记邮件收件人、实际发送时间、回执、失败原因和上架链接。运营通过公司邮箱人工发送材料，后台保存操作者和登记时间。可用 `qingfeng.distribution.delivery.<平台编号>.recipient` 提供收件预填值。未配置的渠道由运营填写实际收件邮箱。

送审录音播放器下方提供「下载 WAV」「下载 MP3」，渠道材料内也可单独下载这两种格式。下载沿用员工发行审核权限及送审快照版本校验。原文件格式一致时保留原始字节，其他格式通过 FFmpeg 转换为 44.1 kHz 双声道 PCM 16-bit WAV 或 320 kbps MP3。MP3 转 WAV 不会恢复已经损失的音质。ZIP 发行包继续包含送审原录音。

两种格式下载需同时更新后台前端和 Java 服务，不需要数据库迁移或功能开关。服务器 FFmpeg 必须支持 `libmp3lame` 与 `pcm_s16le`，可通过已有 `qingfeng.video.ffmpeg` 配置可执行文件路径。转换临时文件使用 `qingfeng.media.staging-directory`，完成或失败后删除，每实例最多同时转换两份，单次转换限时 40 秒，输出上限 128 MiB。相同格式的原文件下载不依赖 FFmpeg。

下载按钮会先检查 HTTP 状态、音频类型及文件头，通过后才保存为“歌名-v录音版本.wav/mp3”。缺少转码工具、登录过期、网关失败或返回 JSON/HTML 时直接显示错误，不生成 `AUDIO.json`。转换期间禁用重复点击。

2026-12-03 美国节点故障核验：`8.221.105.131` 在北京时间 02:47:59 的 Java 日志报 `Cannot run program "ffmpeg": error=2`；两个 API 服务的 PATH 均找不到 FFmpeg。上线前必须在两个节点准备经校验的 Linux FFmpeg，并在实际生效的 API 配置中将 `qingfeng.video.ffmpeg` 指向它的绝对路径，例如 `/opt/qf-tools/ffmpeg/bin/ffmpeg`。不能仅在本机安装 Windows FFmpeg，也不能仅更新后台静态包。

部署前以实际 Java 服务账号执行以下检查，使用该节点实际配置的 staging 路径；两个 API 节点都通过后才继续切换版本。检查只生成临时合成音频，不访问客户文件或数据库，不安装软件、不修改服务配置。worker 如果也使用该工具，需单独按 worker 账号检查。

```sh
sudo -u qfsingerapi python3 scripts/check-distribution-audio.py \
  --ffmpeg /opt/qf-tools/ffmpeg/bin/ffmpeg \
  --staging /var/lib/qf-singer-api-prod/data/staging
```

脚本会实际进行 WAV → MP3 → WAV 转换，校验 PCM16/44.1kHz/双声道和时长，并输出所用 FFmpeg 的 SHA-256。工具不存在、编码器缺失、staging 不可写或转换失败均返回非零退出码。该配置及工具准备步骤需随正式发布执行，本地修复不会自动安装线上依赖或重启线上服务。

播放器旁提供「下载时间轴歌词 TXT」，读取当前送审录音编号对应的已归档时间轴，以 UTF-8 和 `[mm:ss.SSS] 歌词` 逐行导出，文件名使用送审歌名与录音版本。没有可用时间轴时显示「暂无时间轴」，不会导出空文件、替用其他录音版本或按时长平均分配时间。状态查询和下载不调用外部歌词服务、不创建任务。

已开启 `qingfeng.lyrics.timing.enabled`、`qingfeng.lyrics.preparation.enabled`、`qingfeng.lyrics.preparation.scheduler-enabled` 且原有准备表和服务可用时，可对符合条件的录音点击「准备时间轴」。该操作通过受权限和 CSRF 保护的 POST 提交既有后台队列，沿用系统预算及并发控制，不在 HTTP 请求中识别歌词。页面最多自动查询约三分钟，之后可手动刷新。失败或响应不确定的旧任务不会自动重新提交。`sg-reader` 和关闭调度的本地日常实例只读取已有时间轴。本功能不新增数据库迁移，准备能力依赖原有歌词准备模块已完成部署。

发行表按本页的「专项发布与数据库升级」准备。已有发行数据且尚未执行 V2 时，在停止发行写入期间执行 V2，再运行 `backfill_workbench.mysql.sql` 补齐旧订单的查询字段和平台状态。已有审核操作保留原始操作者与时间。

## 发行运营待办

发行封面为选填。创作者可上传 20 MiB 以内的 JPG/PNG 并调整方形取景，或选择由运营准备封面。服务器生成 3000 × 3000 RGB JPEG，小图放大后可能偏模糊。新申请可先完成资料审核，投递前由运营在订单中采用送审图、重新裁剪原图、选用作品封面或上传新图，并确认封面权利来源与 AI 参与。确认后的图用于全部渠道、独立下载与 ZIP。原始送审快照留存用于补件对比，已有历史投递继续使用当时的快照。

发布该功能前单独应用 `db/distribution/V7__cover_sources.sql`，新增表用于按订单与交付图 SHA-256 保留原图，不修改原有订单或快照。裁剪后的图先通过图片审核，审核未通过时继续使用原有封面。原图也适用于补件后的版本追溯。V7 是发行模块的独立迁移，不能在日常连接主库的本地启动中自动执行。部署前核对 `distribution_order.id` 与新表外键列的字符集和排序规则一致，备份后由部署流程执行。本次开发仅在 H2 隔离测试库应用该脚本。

工作台显示待审核、待投递、已付款待填资料、待补件及待处理的平台投递失败。申请数量按订单计，投递失败按平台计。失败列表通过审核记录读取最近一次失败原因和时间，链接打开指定平台。恢复待投递后该项从失败列表移除。付款已异常、暂停处理的订单仍可在发行申请的「付款状态异常」中查询。

财务账号可按支付结果待核对、退款失败和退款处理中满 24 小时查看相关订单。超时按仍处于处理中的退款记录时间计算。工作台实时查询已有订单与退款表，这部分无需新建表。

发布发行微信扫码收款前，先应用发行模块迁移 `db/distribution/V8__wechat_qr_checkout.sql`，再部署后端和前端。给现有签名回调端点 `/api/public/stripe/webhook` 增订 `payment_intent.succeeded`、`payment_intent.payment_failed`、`payment_intent.canceled` 事件，保留原事件订阅。核对沙箱订单的 CNY 金额、支付方式、重复回调和退款归属。旧收银台订单仍可按原付款记录核对。

## 发行渠道管理

「全球发行 → 渠道管理」支持调整已有平台的显示顺序、启停、人民币单价和默认投递邮箱。保存后，创作者重新选择渠道时会读到新配置。如果确认页使用了旧报价，下单会返回更新提示并要求重新确认。

首次配置从现有平台价格和投递邮箱初始化。后台保存后，以最新渠道版本为准。启停只影响新下单，已有订单继续按成交价收款、审核与投递。投递表单会取当前默认邮箱，已登记的收件人与回执保存在原操作记录里。配置保存会记录变更前后内容、操作人和时间。

隔离联调启动类会给演示运营员工授予渠道管理权限。获准在正式环境启用或升级时，先在发行库应用 `db/distribution/V3__channel_management.sql`，再将已启用员工的 `ops_staff.id` 登记到 `distribution_channel_staff.staff_id` 授权。发行审核和财务查询权限分别管理。该脚本沿用发行模块的独立迁移目录。

## 正式发行收款

「支付订单」下的「全球发行订单」支持按用户编号或发行订单号查询，并分别筛选支付状态和退款状态。支付详情显示渠道失败代码和已退金额。退款状态来自 Stripe 回调，后台提供查询。

正式环境按本页的「专项发布与数据库升级」备份、核对和补齐表结构。收款和审核数据使用独立的发行表。

国内六个平台按 ¥30/平台展示，海外 Spotify、Apple Music 和 YouTube Music 按 US$5.96/平台展示。Amazon Music 和 TikTok 停止新下单。微信使用人民币结算，海外平台的人民币结算价为 ¥40/平台。银行卡、Apple Pay 和 PayPal 使用美元结算，国内平台的美元结算价为 US$4.47/平台。同一笔订单使用一种结算币种，新单创建时保存各平台报价。

正式前端构建使用 `VITE_DISTRIBUTION_ENABLED=true`。启用 `qingfeng.distribution.enabled` 时，支付协议默认使用内嵌版本 `cheerful-distribution-2026-11-27`。如已有 `qingfeng.distribution.payment-terms-version`，将其设为该版本以启用新的协议正文。该版本的三个时间统一取订单首次确认支付的时间。版权授权默认使用上述协议的第 3 节，单独记录确认版本 `cheerful-distribution-2026-11-27-rights`。自定义支付协议或版权授权版本仍须配置相应的 HTTPS 地址。如已有 `qingfeng.distribution.prices` 或 `qingfeng.distribution.multichannel.usd-prices`，用所需的最新整数分价覆盖旧配置，或清除覆盖以使用默认价格。现有发行平台默认单价为 US$5.00，微信支付默认单价为 ¥33.55。后台渠道管理可分别调整美元和人民币单价，已保存的单价应用于新订单。旧渠道配置继续保留人民币单价，并从当前默认配置读取美元单价。

多渠道收款复用现有 Stripe 和 PayPal 商户及回调。核对渠道就绪后，通过 `qingfeng.distribution.multichannel.enabled` 开启多渠道收款，`qingfeng.distribution.multichannel.methods` 配置 `WECHAT_PAY,CARD,APPLE_PAY,PAYPAL` 中已就绪的方式，最后开启 `qingfeng.distribution.accepting-new-payments`。

深圳指定账号验收可通过 `qingfeng.distribution.pilot.method` 每次开放一种付款方式。微信沿用 ¥5 报价，美元方式使用 QQ 音乐当前的美元报价。每种方式使用独立请求键，并让全站新付款开关保持关闭。将验收方式设为 `ALL` 后，指定账号可按当前平台目录和正式报价新建多笔订单，付款方式由 `qingfeng.distribution.multichannel.methods` 和商户就绪状态决定。验收账号和截止时间仍生效。

本地验证使用 `DistributionPaymentHttpTest`，在独立 H2 库执行发行 DDL，以离线 Stripe HTTP 响应和测试签名跑正式下单、回调处理和员工查询。测试复用现有的商户级收件箱 H2 迁移。生产的 MySQL 账本就绪检查继续由该环境的金融测试覆盖。

## 内容运营首次接管

首次发布青风推荐、广场轮播、风格歌单或首页热歌栏目时，先点「导入前台现有内容」。浏览器打开对应的前台页面，读取加载完成后的曲目与顺序，并保存接管前快照和当前草稿。广场轮播同时保留已有横幅，风格区同时保留方卡和横卡分组。导入后前台继续使用原有规则。

发布前核对新增、移出和顺序变化。清空或停用需要确认前台影响。发布后可从「发布记录」恢复接管前快照，恢复会生成一条新版本。首页热歌导入当前候选曲目，前台仍按实时热度排序。

隔离联调需使用同一 Java 实例和支持采集的前台版本。集成模式默认读取 `http://127.0.0.1:15177`，普通开发模式默认读取 `http://127.0.0.1:5173`。使用其他地址时，在构建或启动后台前设置 `VITE_EDITORIAL_SOURCE_ORIGIN`。集成模式可用 `VITE_OPERATIONS_API_PROXY_TARGET` 指定隔离后端。

## 歌曲数据

具备内容编辑和发布权限的员工可以在「歌曲数据」按歌名、歌曲编号、用户编号或艺人名查询。填写原因后，可调整公开显示的播放量或点赞数，也可恢复为真实计数。实际播放和用户点赞关系继续独立记账，调整记录保存操作人、时间和前后数值。广场累计播放排序和首页热度使用公开显示数，今日热歌继续按现有的真实播放规则排行。公开分享和广场发布是独立的计数渠道，需选择对应条目。运营上传曲目可在已发布运营位展示调整后的计数。

应用 `db/operations/V5__song_metric_adjustments.sql` 后，在需要展示计数的后端设置 `qingfeng.operations.song-metrics.enabled=true`。公开分享、广场互动和运营上传沿用各自既有表结构。

## 峰会歌单

应用 `db/operations/V4__summit_playlist.sql` 初始化「内容运营 → 峰会歌单」。首次点「导入前台现有内容」会从 `/newyork` 保存原曲目顺序和接管前快照。员工可以增删公开作品、峰会原曲和运营上传歌曲，再保存草稿、发布或恢复版本。峰会页保留已发布的排序，并为无邀请码访客提供已发布的歌单和音频。

## 运营歌曲上传

在任一运营栏目打开「添加歌曲」，选择「上传歌曲」，填写歌名与艺人，上传不超过 80 MB 的 MP3、MP4 或 WAV。MP4 由后端的 FFmpeg 提取音轨。可以粘贴歌词或导入 UTF-8 编码的 TXT、LRC。上传后曲目进入共享曲库并加入当前草稿，保存草稿和发布仍按原流程操作。

部署时，后台入口转发 `POST /api/admin/catalog/uploads` 的 Nginx 位置需允许至少 `client_max_body_size 81m`。如果服务私有配置覆盖了 Spring multipart 默认值，需确认单文件为 80 MB、请求体为 81 MB，给歌词和表单字段留出空间。

如果深圳 Nginx 的错误日志显示该接口在等 Java 响应头时超时，将 `Qingfeng_AI_Music/deploy/nginx/sz-admin-upload-location.conf` 中的 `proxy_read_timeout 180s;` 加到已有的 `location = /api/admin/catalog/uploads` 内。该位置若已有同名指令，修改其值即可。Java 会完成音频处理、OSS 写入和曲库登记后才响应。发布前备份后台站点配置并通过 `nginx -t`，发布后核对该路径的响应状态和耗时。

启用前在目标数据库应用 `db/operations/V3__uploaded_tracks.sql`，并设置 `qingfeng.operations.uploads.enabled=true`。音频以私有对象写入已有的 OSS 音频目录，试听和前台播放复用签名 CDN。上传需要已配置的 OSS、CDN，MP4 还需要 `qingfeng.video.ffmpeg` 指向可用的 FFmpeg。前台播放地址在稿件发布且栏目可见后才返回 CDN 跳转。

## 广场轮播横幅

在「广场轮播」的曲目行打开「横幅设置」，可上传桌面和手机图片，设置跳到该公开歌曲的详情或自定义链接，填写北京时间的起止时间。图片接受不超过 5 MB 的 JPG 或 PNG。留空手机图片会使用桌面图片，留空开始时间则发布即生效，留空结束时间则持续展示。定时配置随草稿发布一起生效，前台已打开的页面也会在已发布的时段边界刷新轮播。

图片保存在运营库，并通过发布版本引用。上传只刷新后台预览，前台在轮播发布生效后才能请求图片。回滚同时恢复图片、跳转和原定的时间窗口。正式启用上传前须应用 `db/operations/V2__carousel_banner_images.sql`。隔离联调启动类会自动准备该表。

## 专项发布与数据库升级

发行 SQL 位于 `db/distribution`（V1–V8），运营 SQL 位于 `db/operations`（V1–V10）。发布校验将两组 SQL 的 SHA-256 记录在制品契约的 `moduleMigrations` 中。主库的 Flyway 只扫描 `db/migration`，其中 V62 是峰会签到迁移。三组脚本分别核对，日常发布遇到任一组变化时转专项流程。

- 先保存深圳主库备份并演练恢复，核对实际表、列、索引、种子行和 Flyway 历史。全新模块按各目录从 V1 起顺序执行。已有数据只补齐确认缺失的步骤；已经存在的 V5 运营计数表保留。发现单个脚本只执行了一部分时，按实际结构处理后再继续。
- 对于已有发行 V1–V4、已有运营 V1/V2/V5 的基线，应用发行 V5（审核详情）、V6（对账与逐渠道退款），再应用运营 V3（上传曲库）、V4（峰会歌单种子行）及 V6（曲库封面与媒体版本）。保留已有订单、员工权限、发布版本和计数。
- 专项部署前，核对深圳的迁移结果及新加坡只读副本复制后的表结构和种子行。新版启动应与主 Flyway 迁移结果一致。
- 创作者前端使用发布校验的 `build --enable-distribution`。后台独立运行 `npm ci`、`npm test`、`npm run build`，在后台域名发布 `dist`。先用正式员工账号验收登录、授权和审核，再按渠道验收正式支付、回调和退款，最后开放用户新付款。

## Java 接入

用户权益的积分管理、会员赠送、四项权限及迁移/开关要求，见 [用户权益管理说明](../docs/user-entitlement-management.md)。该功能默认关闭，验收使用隔离本地数据，不向日常主库试发。

- 运营模块默认关闭。获准启用时核对主库基线，再单独执行 `db/operations/V1__editorial.sql` 准备运营表，再配置 `qingfeng.operations.enabled=true`。
- 仅开放员工发行审核时，设置 `qingfeng.distribution.review-enabled=true`，并保持 `qingfeng.distribution.enabled` 和 `qingfeng.distribution.accepting-new-payments` 关闭。审核读取正式发行表。
- 员工使用后台账号密码时，先执行运营 V7（RBAC）和 V8（密码凭据），然后在后台 Java 私有配置启用 `qingfeng.operations.employee-login.enabled=true`。正式后台通过 HTTPS 提供服务，并设置 `server.servlet.session.cookie.secure=true`。
- 首位权限管理员需要开通专属账号。事先确定其员工 UUID、显示名、规范化的小写账号和 BCrypt 密码哈希，在同一个数据库事务登记 `ops_staff` 与 `ops_staff_password`。`identity_key` 是 UTF-8 的 `urn:qingfeng:operations:password`、换行符和员工 UUID 拼接后的 SHA-256 小写十六进制。私有配置的 `qingfeng.operations.rbac.bootstrap-staff-id` 指向该 UUID。该账号首次进入时获得内置管理员角色并写入授权记录。后续由管理员在「系统 → 员工管理」开户、重置密码、分配角色及停用。初始密码至少 6 个字符。角色设置和授权记录在「系统」下分别打开。重置密码或停用会使旧会话失效。
- 若公司已接入 OIDC，可配置 Spring 注册名 `operations`，回调地址为 `https://admin.cheerfulmusic.com/api/admin/auth/callback/operations`。在 `ops_staff` 登记对应身份，`identity_key` 是 UTF-8 的 issuer、换行符和 subject 拼接后的 SHA-256 小写十六进制。
- 反向代理将后台域名下的 `/api/admin/**` 及试听所需的公开媒体路由转给 Java。用户域名只公开用户端和公共配置接口。员工应用使用后台同源 API。
- 运营发布在一个事务中记录不可变版本和操作者。未发布过的栏目继续使用现有展示规则。已发布的空栏目保留其版本，公开接口按空配置返回。
- 发行审核接口在隔离联调中读取创作者实际提交的版本，记录审核与逐平台状态变化。正式模式复用 Stripe 和 PayPal 收款，币种依所选支付方式确定。员工生产账号和渠道投递由正式运营流程处理。
