# 2026 年 12 月 9 日纽约峰会登录准备

## 目标与范围

12 月 9 日现场以邮箱验证码登录，首次使用者可通过同一入口注册。按 1000 人在 5 分钟内发起、平均 3.33 人/秒、短时连续 10 秒每秒 20 人设计。以全部参会者共用一个 Wi-Fi 出口计算。纽约当地开始时间和实地演练时段待定。

本次采用现有 Logto Cloud 身份系统，不迁移账号，不改变 issuer、用户映射、密码或生产数据库结构。Google 现有直连入口可分担 Logto 请求；它仍要通过本项目的门禁、会话及 HTTP 限流。

## 复审修正

1. 首次访问依次经过门禁、访客会话、邮箱发码、验证和账号绑定。公共 HTTP 入口、原生登录限流、Logto 租户和邮件连接器分别计量。
2. 会场配置给每个浏览器每分钟 5 次输错机会，同一出口每分钟合计 60 次。首次访问的浏览器收到独立签名票据，拒收 Cookie 的客户端共用该出口的 5 次额度。有效邀请码通过时不计失败。单个浏览器触顶后，其重复尝试也不会消耗会场的剩余额度。出口总额耗尽时，该出口须等到下一分钟。普通配置沿用原有每 IP 规则。
3. 每个待验证流程只保留自己的 CookieManager、PKCE、state 和 nonce；HTTP 客户端与连接池复用，避免为 1000 个等待验证码的用户创建 1000 个 HTTP 客户端。
4. 单收件人 60 秒冷却、每小时 5 次发送、每小时 15 次验证、单流程 5 次尝试继续保留。拒绝的重复申请不应继续消耗其他访客的发送额度。
5. 登录弹窗默认邮箱。现场指引选择“使用验证码登录”，新邮箱验证后可注册。向首次使用者发信需要租户同时允许邮箱注册与验证码登录。2026-11-30 对生产域名公开登录配置的只读查询确认两者已启用，收件箱送达需单独实测。
6. 单节点配置继续使用本机临时会话。启用 `qingfeng.redis.enabled=true` 和 `SUMMIT_SHARED_LOGIN=true` 后，各 API 以同一私有 Redis 和同一 `SUMMIT_LOGIN_STATE_KEY`（32 字节随机数的 Base64 编码）共享登录状态。原生交互、Google/Logto 授权跳转和已验证的访客草稿关联均有十分钟有效期。待验证状态在 Redis 中加密，验证码发送及验证预算在同一事务脚本内计数。Redis 故障时原生认证返回暂不可用。
7. 已保存的发码状态可从另一节点继续验证，进程在上游请求中途退出时按页面提示重新发起。Google 与 Logto 回调按原浏览器会话消费一次。旧节点的有效回调最多保留十分钟。由单机预算切换至共享预算时，为原有小时窗口留足一小时再放开全部流量。邀请码票据允许签发节点的时钟最多快 5 秒，过期时间严格生效，两机仍须同步时钟。

## 代码与活动配置

`Qingfeng_AI_Music/deploy/summit-login.properties.example` 是独立的、显式选择的活动预算，不会被自动加载。默认发送总预算仍为 200 次/小时。

| 层级 | 活动预算 | 说明 |
| --- | --- | --- |
| 登录读取入口 / IP | 12000 次/分钟 | 门禁、峰会扫码状态、认证回调、首页公开推荐与曲库 |
| 登录写入入口 / IP | 6000 次/分钟 | 门禁、访客会话、现场二维码扫描与邮箱注册登录 |
| 邀请码错误 / 浏览器、出口 IP | 5、60 次/分钟 | 共享 Redis 原子判定两个限额 |
| Native 申请验证码 / IP | 1200 次/分钟 | 允许会场共用出口 |
| Native 验证 / IP | 2400 次/分钟 | 收件人与流程保护独立存在 |
| Native 发送总量 | 1800 次/分钟、3000 次/小时 | 邮件和短信合计，按尝试计数 |

普通业务写接口、支付回调和创作并发使用各自原有的限制。保留费用上限，活动后恢复常规预算。不得通过循环重发验证码解决拥堵。

## 本次邮箱登录验证

活动配置只调整入口和原生发码预算。美国短信开通、号码报备与短信桥接扩额均已从活动方案中撤下。生产公开登录配置在 11 月 30 日已核对。租户限额或真实邮件送达需分别取得支持回复与收件实测。

双机必须在首次门禁响应中同时发出 CSRF Cookie 与浏览器票据。两台 API 共享签名密钥，轮换前先排空在途会话。峰会扫码的 `GET /api/public/summit/status` 与 `POST /api/public/summit/scan` 使用相应登录预算。实际签到仍须经过验证身份、活动有效时段与二维码校验。

11 月 30 日，两套同版可执行 JAR 在同一台测试主机上连接真实 Redis 和隔离 MySQL 8.0（业务结构 V64），从同一 IP 接受 1000 个独立浏览器会话，首批 200 人用时约 10 秒，总到达窗口约 300 秒。1000 人均完成门禁、访客会话创建与跨节点复用、二维码扫描并进入等待邮箱登录状态。MySQL 新增 1000 个访客会话，首轮现场扫码新增 1000 张有效票据，匿名阶段的积分账本条数保持一致。另在门禁状态查询后停止发起节点，另一节点成功验票。

同一 JAR 的原生验证码限流器与加密登录状态组件分别通过两条独立 Redis 连接验收。现场配置允许同 IP 的 1000 个不同邮箱取得发送和验证额度，先保存全部 1000 条待验证状态，再由另一连接逐一核对并消费，同时验证同一收件人的重复发送仍受冷却保护。专项构建通过 16 项测试。验收 JAR 的 SHA-256 为 `23077562243ce27da9862e2734e7c118aaa7047ac02dac75a9d8da3a76167e0a`。

本轮压测的真实邮件发送数和 Logto 新账号数均为 0。剩余现场验收包括同意收信的真实邮箱送达、OTP 验证、首次账号绑定与欢迎积分恰好一次，以及纽约网络下的端到端耗时。

## 11 月 27 日历史验证

前端使用锁定 Node 24.22.1；后端 Java 17 / Spring Boot 4.1.2，没有升级项目依赖。本次验证工具链采用 Temurin 17.0.21.1，官方归档 SHA-256 已核对。原本机 JDK 是 2021 年首版 17，模拟服务并发时出现连接复位；维护版本通过专项验证。线上只读核查为 OpenJDK 17.0.20，未更改线上运行时或本机日常入口配置。执行前端 `npm test`、构建和后端 `mvn verify`。全量验证所需的财务/兼容数据库只能使用验证过的临时隔离 MySQL；不得加载 `.secrets/production-main.local.properties`，不得向日常生产主库注入测试数据。

1000 人专项测试使用本机随机端口、H2、模拟 Experience/OIDC（含真实 ES384 签名、PKCE 和 Cookie）以及模拟短信发送器：

```powershell
# 在 Qingfeng_AI_Music 中，配置项目要求的 D 盘工具链及 Maven 缓存后执行。
mvn -o -B -ntp -Dmaven.repo.local=D:/maven '-Dtest=NativeAuthenticationIntegrationTest#summitThousandFirstTimeRegistrationsKeepCookiesAccountsAndCreditsIsolated' -Dqf.auth.capacity.load=true -Dsurefire.failIfNoSpecifiedTests=false test
# 美国手机号路径：包含模拟 Logto 调用 HTTP 短信桥接、首次注册及相同回调的去重。
mvn -o -B -ntp -Dmaven.repo.local=D:/maven '-Dtest=NativeAuthenticationIntegrationTest#summitThousandFirstTimeRegistrationsKeepCookiesAccountsAndCreditsIsolated' -Dqf.auth.capacity.load=true -Dqf.auth.capacity.channel=phone -Dsurefire.failIfNoSpecifiedTests=false test
```

测试先同时保留 1000 个等待验证码的流程，再并发完成注册，核对每个浏览器的标识、账号和一次性欢迎积分，并通过 HTTP 验证 1000 次模拟短信回调。美国手机号场景包含模拟 Logto 在发送验证码时调用本项目短信桥接，以及回调重放不会重复发送。测试 Web 服务绑定本机回环地址，不需要允许 Java 的公网入站权限。结果写入 `qf-server/target/auth-summit-load.json`。模拟供应商每个请求延迟 50ms；这不是测得的真实 Logto 延迟。

2026-11-27 的本地验证记录：前端 141 个文件、1232 项测试通过，类型检查和生产构建通过。美国手机号专项在 24 个并发工作线程下完成 1000 次首次注册，先保留全部待验证流程，再完成登录；模拟身份供应商收到 12002 个 HTTP 请求，模拟短信发送 1000 次，重复短信回调未增加发送，原生登录接口 P95 为 506ms，测试用时 30.666 秒。所有浏览器分别关联到正确账号，并只获得一次欢迎积分。该结果使用本机 H2 与模拟供应商，不能作为线上吞吐承诺。

后端 `mvn clean verify` 于 13:49（北京时间）通过并构建 JAR；全模块报告合计 2226 项，失败 0、错误 0、按条件跳过 77 项，容量专项通过显式开关另行执行。MySQL 验证使用本任务 D 盘目录下的新建隔离实例和新建财务夹具库，不复用上次已执行迁移的夹具；安全检查仍要求 UUID、数据目录和空库匹配，没有放宽生产数据库保护。

这项验证覆盖应用协议、保护机制及资源复用，不能替代生产 MySQL、Logto Cloud、邮件/短信供应商与纽约网络的端到端验收。正式活动前还要按 5 分钟与 10 分钟的真实节奏验收，并加入短峰；查看成功率、429 来源、接口 P95、数据库连接池和验证码到达率。音乐生成、上传及上游创作额度单独验收。

## 邮箱端点与 Logto 提额

仅测试自有 API、Redis 和 MySQL 可以独立进行。Logto 公布每个租户默认使用容量为 200 的令牌桶，每 10 秒补充 200 个请求，持续约 20 请求/秒。在“套餐与计费”看到的月度额度与此限额分别核对。Pro 可申请调整，Enterprise 按合同，Dev 使用固定上限。先请支持查明生产租户适用的限额和端点，已有额度足够时只需确认演练时段。[官方限额](https://docs.logto.io/logto-cloud/system-limit) · [联系支持](https://logto.io/contact)

`NativeAuthController.codeSignIn` 和 `LogtoNativeClient.begin/sendCode/verifyCode/identify/switchToRegister/complete` 给出了新邮箱通过验证码首次登录时的调用路径。按首次识别返回“用户不存在”的分支，授权、创建交互、发码、验码、首次识别、切换注册、再次识别、提交、换令牌和 userinfo 至少产生 10 次 HTTP 请求。重定向、冷启动发现和取密钥可增加请求数。用每人 10–12 次做初步预算，5 分钟约 33–40 请求/秒，20 人/秒短峰约 200–240 请求/秒。现场输入验证码的时间差会改变峰值，需由演练校正。邮件按每人一封计算，平均每分钟 200 封。

Logto 还对同一邮箱独立限制重复发送。使用不同的受控收件箱覆盖 Gmail、Outlook 等邮箱，记录“收到邮件”和“成功登录”的时间、未送达与退信。若租户使用自有 SMTP 或邮件服务，同时核对其秒级发送上限和日额度。[验证码限流](https://docs.logto.io/security/send-rate-limit) · [邮件连接器](https://docs.logto.io/connectors/email-connectors)

### 给 Logto 支持的英文草稿

**Temporary email sign-in capacity for a New York event on December 9, 2026**

Our production tenant is `hslzwz` and our issuer domain is `auth.cheerfulmusic.com`. Up to 1,000 first-time attendees will sign in with email verification codes over five minutes at one venue. Pre-registration is unavailable. We expect about 3.33 arrivals per second on average and up to 20 per second for ten seconds.

Please confirm our tenant’s effective sustained rate, burst bucket, window and applicable endpoints, including authorization, Experience API, token exchange, userinfo and discovery. We estimate 33–40 API requests per second on average and 200–240 at peak from the application flow. If current capacity is insufficient, can you temporarily allow 100 requests per second sustained and 400 per second for ten seconds? Please confirm any plan changes or costs in advance.

Each registration needs one verification email. Please confirm the supported sending rate and any daily quota for our active email connector. We would like capacity for five emails per second sustained and 25 per second for ten seconds, with at least 1,200 messages available that day. Please propose a suitable rehearsal window. We will confirm the exact event hours in New York time.

申请优先确认当前额度。100/400 API RPS 与 5/25 封邮件每秒均为申请目标。申请尚未提交，测试窗口及生效额度待官方回复。

## 上线与现场验收

建议 12 月 2 日前完成改造并取得供应商确认，12 月 3–6 日压测，12 月 7–8 日从纽约网络演练。

发布须单独授权。按 AGENTS.md 固定远端提交、运行完整测试、构建、备份并核验回滚包。两台 API 共用私有 Redis、同一逻辑库、同一 `SUMMIT_LOGIN_STATE_KEY` 和 `INVITE_GATE_SIGNING_KEY`，同时核对邀请码、issuer、客户端与回调地址。活动入口经 HTTPS，反向代理只接受受信上游设置的客户端 IP。

灰度时保留旧节点处理已发起的登录，给十分钟有效期留出排空时间。待验收邮箱在 A 节点申请验证码，切至 B 节点验证，核对账号、既有作品与欢迎积分只入账一次。检查会场出口的 HTTP 429、Logto 429、邮箱送达及共享状态 503。异常时暂停扩量，把新会话导回上一个已验证版本，保留尚在途的回调路由。活动后恢复常规预算。

2026-11-27 已将 18 个超过一周的历史发布包（合计约 3.45 GiB）归档到 `/srv/qingfeng-data/ops-archive/releases/summit-prep-20261127`。保留当前版本、所有顶层符号链接指向的版本和最近 10 个版本；归档前还检查 Nginx 引用及进程占用。每个包在释放原目录前均完成逐文件 SHA-256、目录/链接元数据校验和文件还原验证，私有 JSON 清单记录归档 SHA-256、文件清单和 `restoreTest=PASS`。未处理业务媒体或数据库文件。

归档完成时系统盘剩约 5.01 GiB，数据盘剩约 15.91 GiB；`current` 仍指向 `20261126-main-0c2cc98b`，服务为 active，未重启服务或切换版本。磁盘余量随业务持续变化，发布前需再次核查。

需要取回某个已归档版本时，先用其私有 JSON 清单的 `archiveSha256` 核对对应 `.tar` 的 SHA-256，再将该可信归档还原到 `/opt/qingfeng-music/releases`，逐文件核对清单并验证 JAR/静态文件后，才按获授权的回滚流程使用。不要直接解包未知来源归档；本次没有执行线上回滚。

正式放行需核对活动配置、生产租户实际额度、纽约网络邮箱送达与首次注册、生产数据库容量、可回滚版本和现场联系人。活动容量以实际完成注册的用户数、成功率、验证码送达时间和登录端到端耗时验收。
