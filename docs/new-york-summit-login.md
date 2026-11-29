# 2026 年 12 月 9 日纽约峰会登录准备

## 目标与范围

500–1000 人现场首次使用，无法提前注册；按 1000 人在 5 分钟内发起注册设计，平均约 3.33 人/秒，另外验收短时 20 人/秒的突发。用户已确认必须支持美国手机号注册；活动具体时段和纽约现场网络仍须确认。

本次采用现有 Logto Cloud 身份系统，不迁移账号，不改变 issuer、用户映射、密码或生产数据库结构。Google 现有直连入口可分担 Logto 请求；它仍要通过本项目的门禁、会话及 HTTP 限流。

## 复审修正

1. 验证码控制器、公共 HTTP 入口和短信桥接各有独立限制，必须一起设置。首次访问的状态查询、邀请码放行、匿名会话创建、Google/Logto 回调也必须纳入。
2. 正确邀请码不消耗同 IP 的错误猜测额度；失败额度耗尽后，在校验任何后续候选值之前拒绝请求，保留原来的短时锁定，不能继续猜中有效码来绕过限制。HTTP 总入口仍有上限。不会关闭邀请码门禁，也不会把邀请码写入二维码或仓库。
3. 每个待验证流程只保留自己的 CookieManager、PKCE、state 和 nonce；HTTP 客户端与连接池复用，避免为 1000 个等待验证码的用户创建 1000 个 HTTP 客户端。
4. 单收件人 60 秒冷却、每小时 5 次发送、每小时 15 次验证、单流程 5 次尝试继续保留。拒绝的重复申请不应继续消耗其他访客的发送额度。
5. Google、邮箱、手机号的实际可用性分别验收。美国号码元数据通常是 FIXED_LINE_OR_MOBILE，前后端允许归属美国的这种号码候选，是否能收短信仍由 OTP 证明。加拿大等其他 +1 地区不会因此自动开放；其他国家固定电话、免费电话及未批准目的地仍拒绝。美国号码当前线上没有开放，不能只追加 US 就宣布可用。
6. 单节点配置继续使用本机临时会话。启用 `qingfeng.redis.enabled=true` 和 `SUMMIT_SHARED_LOGIN=true` 后，各 API 以同一私有 Redis 和同一 `SUMMIT_LOGIN_STATE_KEY`（32 字节随机数的 Base64 编码）共享登录状态。原生交互、Google/Logto 授权跳转和已验证的访客草稿关联均有十分钟有效期。待验证状态在 Redis 中加密，验证码发送及验证预算在同一事务脚本内计数。Redis 故障时原生认证返回暂不可用。
7. 当一个已完成的步骤移交给下一步，其他节点可续接。如果进程在上游操作中途退出，本次验证需重新发码；处理锁最长五分钟后释放。Google 与 Logto 各自的回调只允许原浏览器会话消费一次。开启共享登录后，两台 API 共用邀请码失败计数、短信接收方冷却、IP 和总量预算，以及十分钟短信回执。已发送的重复回调直接确认，在途或结果不明的回调返回暂不可用。Redis 不可用时，这两个入口返回 503。首次从单机状态切换时，保留旧回调路由十分钟；若要求延续完整的发送小时上限，覆盖旧窗口一小时后再开放全部流量。密钥轮换也应排空仍有效的状态。

## 代码与活动配置

`Qingfeng_AI_Music/deploy/summit-login.properties.example` 是独立的、显式选择的活动预算，不会被自动加载。默认发送总预算仍为 200 次/小时。

| 层级 | 活动预算 | 说明 |
| --- | --- | --- |
| 登录读取入口 / IP | 12000 次/分钟 | 状态、门禁、认证回调、首页公开推荐与曲库入口 |
| 登录写入入口 / IP | 6000 次/分钟 | 门禁、匿名会话、注册登录 |
| 短信回调入口 / IP | 3000 次/分钟 | 仍校验私有 Bearer、请求格式和地区 |
| Native 申请验证码 / IP | 1200 次/分钟 | 允许会场共用出口 |
| Native 验证 / IP | 2400 次/分钟 | 收件人与流程保护独立存在 |
| Native 发送总量 | 1800 次/分钟、3000 次/小时 | 邮件和短信合计，按尝试计数 |
| 短信桥接总量 / IP 与全局 | 各 3000 次/小时 | 预算上限，不代表实际发送量或供应商能力 |

普通业务写接口、支付回调和创作并发使用各自原有的限制。保留费用上限，活动后恢复常规预算。不得通过循环重发验证码解决拥堵。

## 本地验证与证据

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

## Logto 提额申请草稿（待租户管理员确认后提交）

Subject: Temporary authentication capacity increase for New York event on 9 December 2026

Tenant: `hslzwz`, production tenant, custom domain `auth.cheerfulmusic.com`.

We expect up to 1,000 first-time attendees registering on-site over 5–10 minutes. Pre-registration is not possible. Please confirm the tenant's current plan, effective API rate limits, remaining usage and messaging capacity.

The native flow uses authorization/sign-in redirects, Experience API verification/profile/identification/submit endpoints, the token endpoint, userinfo, and cached experience/JWKS discovery. One completed registration makes multiple provider requests. Please provision for an average of 3.33 complete registration flows per second and short bursts of 20 flows per second. We will supply the measured requests-per-flow and endpoint mix with the test evidence; API RPS must be calculated from this fan-out.

Our local US phone protocol fixture measured 12,002 provider HTTP requests for 1,000 completed registrations, including discovery. This suggests approximately 40 API requests/second averaged over 5 minutes, and approximately 240 API requests/second at a 20-registration/second peak. These are planning estimates from a simulated protocol fixture; the live endpoint mix and latency still require verification with your authorized test window.

Please advise on a provisional 100 API requests/second sustained allowance and 400 API requests/second short-burst capacity, including the appropriate burst duration/bucket and email/SMS connector throughput. These are requested planning values, not existing or confirmed limits. Exact New York event hours and the authorized load-test window will be supplied before testing against your service.

Please confirm whether a plan change is needed and provide written confirmation of the effective limits before the event. We will retain per-recipient cooldown and anti-abuse protections.

未替用户发送这封申请；套餐、实际额度和提额结果以租户后台及官方确认为准。官方系统限流与月度计费额度是不同事项，付费升级不等于自动获得所需 RPS。

参考：[Logto system limits](https://docs.logto.io/logto-cloud/system-limit)、[Logto send rate limiting](https://docs.logto.io/security/send-rate-limit)。

## 美国发送号码申请资料（待账号持有人核实并提交）

目前没有已确认审核通过的美国数字 Sender ID。`deploy/us-sms.properties.example` 不会自动开通国家或发送短信。`international.sender-id-us` 必须填写已获批的美国数字发送标识；`international.channel-id-us` 是可选美国专用数字通道 ID。美国请求不复用其他国家的字母发送标识或通道。启用 US 白名单却缺少数字 Sender ID 会启动失败，防止发布出看似可用的美国入口。

向阿里云申请时可使用以下业务说明：

- 品牌：Cheerful Music；业务网站：`https://cheerfulmusic.com/`。
- 用途：用户主动发起的注册/登录一次性验证码，不发送营销内容。
- 目的地：美国（US）；活动日期：2026-12-09，具体纽约时段待补充。
- 量级：1000 名现场首次使用者，集中 5–10 分钟；预计平均至少 3.33 条/秒，并请确认 20 条/秒短峰是否可满足、是否排队及排队后的延迟。号码获批不等于吞吐已获批。
- 模板示例：`Cheerful Music verification code: 123456. Valid for 10 minutes. Do not share this code.` 实际验证码由 Logto 生成，桥接原样发送，不生成替代码。
- 请确认所需号码类型、企业/品牌与用途资料、审核时长、收件国家开通状态、单号/通道 TPS、日/月额度、到达回执和实际报价。
- 企业法定名称、登记信息、联系人和同意收码的真实美国验收号码须由账号持有人核实；不虚构填写，不写入仓库。

阿里云公开文档列出的美国长码 Sender ID 注册费为 USD 9、月费为 USD 9，短信发送另计；这不是本账号控制台报价，也不代表该号码已申请或获批。涉及新增月费的申请应由用户确认后提交。美国路线获批后，先用自愿验收号码完成少量真实发送和注册，再放开活动配置，不能向任意号码发测试短信。

参考：[Sender ID 注册流程](https://www.alibabacloud.com/help/en/sms/user-guide/register-sender-id)、[阿里云 SMS 计费](https://www.alibabacloud.com/help/en/sms/product-overview/pricing)。

## 上线与现场验收

建议 12 月 2 日前完成改造并取得供应商确认，12 月 3–6 日压测，12 月 7–8 日从纽约网络演练。

上线前需要单独取得上线授权，并按 AGENTS.md 固定拉取后的 `origin/main`、运行完整测试、构建、备份和回滚核验。在活动前核验各 API 的共享登录开关、临时状态加密密钥及 Redis 连通性，并让同一笔已完成及结果不明的短信回执分别跨两个节点重放，确认发件次数和返回状态后再分流。

2026-11-27 已将 18 个超过一周的历史发布包（合计约 3.45 GiB）归档到 `/srv/qingfeng-data/ops-archive/releases/summit-prep-20261127`。保留当前版本、所有顶层符号链接指向的版本和最近 10 个版本；归档前还检查 Nginx 引用及进程占用。每个包在释放原目录前均完成逐文件 SHA-256、目录/链接元数据校验和文件还原验证，私有 JSON 清单记录归档 SHA-256、文件清单和 `restoreTest=PASS`。未处理业务媒体或数据库文件。

归档完成时系统盘剩约 5.01 GiB，数据盘剩约 15.91 GiB；`current` 仍指向 `20261126-main-0c2cc98b`，服务为 active，未重启服务或切换版本。磁盘余量随业务持续变化，发布前需再次核查。

需要取回某个已归档版本时，先用其私有 JSON 清单的 `archiveSha256` 核对对应 `.tar` 的 SHA-256，再将该可信归档还原到 `/opt/qingfeng-music/releases`，逐文件核对清单并验证 JAR/静态文件后，才按获授权的回滚流程使用。不要直接解包未知来源归档；本次没有执行线上回滚。

正式放行需同时具备：活动配置实际生效、Logto 提额确认、所需国家与邮箱真实送达、纽约网络注册验证、生产数据库容量验收、充足磁盘空间、可回滚包及值守联系人。在这些条件完成之前，不宣称已支持 1000 人活动容量。
