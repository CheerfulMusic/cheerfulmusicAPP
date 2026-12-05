# 自建 Logto 登录分流

站内验证码入口先识别账号归属，再发码并绑定本次验证的身份源。未迁移的 Cloud 账号保留 Cloud 登录。自建端已有可信映射的账号继续在自建端登录。只有两端查询完整、查无存量且业务库查无历史关联，才在自建端创建新账号。查询失败时暂缓新注册，身份冲突交由核验。绑定以 issuer/sub 为准，归属持久化到原业务用户。已有可信绑定的 Google 账号继续登录。符合注册条件的 Google 用户经自建 Logto 创建账号，其他邮箱归属场景引导到站内验证码。

## 接入预发

1. 准备两个 API 实例、独立业务 MySQL、私有 Redis、自建 Logto 与 PostgreSQL、独立邮件连接器和受控收件箱。沿用业务 Cloud issuer 的历史值。生产自建 issuer 通过已审核的 HTTPS 域名提供，预发用独立 HTTPS issuer。管理员端口走私网。
2. 在已备份并确认归属的业务库执行 [登录分流建表脚本](login-routing-schema.mysql.sql)，检查建表语句、外键和索引。它是单独审批的增量操作，使用 V87 的库也可接入。先在预发确认旧版应用仍能读写同一套业务数据。
3. 自建 Logto 开启邮箱验证码登录与注册。峰会注册选择邮箱验证流程，密码设为可选项。配置隔离的邮件接收端。核对两端 Traditional Web App 的回调地址与业务入口一致，分别为两端配置 Management API 应用。生产 Cloud 自定义域 `auth.cheerfulmusic.com` 对应管理租户 `hslzwz.logto.app`，预发 Cloud 使用自己的 `<tenant>.logto.app` issuer。服务端只用管理凭据换取访问令牌并执行精确目录读取。 [Logto 注册配置](https://docs.logto.io/end-user-flows/sign-up-and-sign-in/sign-up) · [Logto Management API](https://docs.logto.io/integrate-logto/interact-with-management-api)
4. 两台 API 使用相同的 [分流配置](login-routing.properties.example) 与 [共享登录配置](../summit-login-ha.properties.example)。分别生成 32 字节随机值作为 Base64 格式的联系标识 HMAC 密钥和 Redis 登录状态密钥，经私有配置注入。需要现场预算时加载 [峰会预算](../summit-login.properties.example)。两节点的应用版本、Redis、签名密钥和限流配置一致后，再切流。
5. 先启用分流并保持 `LOGTO_ROUTING_REGISTRATION_ENABLED=false`。使用授权样本核对 Cloud 老用户的邮箱、手机号和社交绑定覆盖范围，确认只存在 Cloud 的账号被识别。完成目录覆盖和自建邮件验证后，才启用首次注册。已导入的账号需要经过已核验的 subject bridge 和原业务账号下的迁移验证，才切到自建。
6. 短信范围为中国大陆和英国。启用站内短信桥接，分别配置大陆和英国送达通道，国际允许列表设为 `GB`。两地都启用时选择桥接模式并将 `qingfeng.auth.logto.phone-mainland-mas-enabled` 设为 `false`，实测各地受控号码的收件。 [Logto 短信连接器](https://docs.logto.io/connectors/sms-connectors)
7. 在自建端配置官方 Google 连接器，OAuth Client ID 与网站 Google 入口一致。将连接器实例 ID 写入两节点的 `LOGTO_ROUTING_LOCAL_GOOGLE_CONNECTOR_ID`。预发确认 Cloud 管理接口可按 `google` 和 Google subject 精确查询，覆盖旧租户的社交身份。验收已绑定账号、全新 Google 账号、查不到归属及重复回调。第三方邮箱缺少 Google 权威证明时引导站内邮箱验证码。 [Google 连接器](https://docs.logto.io/integrations/google) · [Google 身份凭证校验](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token)

## 正式环境单邮箱灰度

- A/B 保持全量 `LOGTO_ROUTING_ENABLED=false` 和原有公开登录设置。私有配置填入两端完全一致的 `LOGTO_ROUTING_CANARY_MODE=true` 与 `LOGTO_ROUTING_CANARY_EMAILS`，预置 `LOGTO_ROUTING_CANARY_ACTIVE=false`。使用独立的灰度状态密钥及双方可达的私有 Redis，现有登录的 Redis 开关、短信区域和会话路径沿用正式配置。
- 激活前确认增量数据库表、两端目录权限、真实发码连接器和自建 OIDC 应用。验证公开自建入口无法绕过站内白名单建立身份。只有站内后端能够使用自建注册流程的情况下才开放单邮箱注册。激活的 `CANARY_ACTIVE` 和注册开关须在两节点一致后再请测试人操作。
- 使用站内账户页的邮箱验证码入口，分别记录已授权的 Cloud 老账号和两端查无记录的新账号。Google 使用单独获准的 Gmail 或 Workspace 账号。验码与 Google 同意由测试人操作，跨节点登录用已审批的低流量定向步骤验证。
- 每次发布生成新的 32 位小写十六进制 `LOGTO_ROUTING_CANARY_LEASE_ID`，两节点一致。即使配置了 `CANARY_ACTIVE=true`，灰度仍保持暂停，直到持锁人在私有 Redis 以 `SET qingfeng:login:canary:lease:<id> open NX EX <窗口剩余秒数>` 放行。应用角色只需读取激活标记，写入和删除由操作角色完成。
- 需要急停时，从私有 Redis 删除该次激活标记，两台节点在后续请求上立即暂停灰度。激活标记过期、没有设置有效期或 Redis 不可用也暂停。停止新增测试，核对在途登录，随后在 A/B 设 `LOGTO_ROUTING_CANARY_ACTIVE=false` 并关闭新增注册，保留模式和名单。上线及回退只用具备名单保护的构建，保留已验证的映射。如果在 Redis 故障转移期间无法确认删除已同步，维持灰度入口关闭直到核实两端。

## 单节点白名单试验

- 两台正常节点都缺少可安全访问的共享 Redis 时，将白名单试验限制在单台已验证节点、单个受控邮箱和获批入口。只有具备 TLS、身份核验和全程固定路由的私有入口才可发码。同一受控会话的发码、验码及后续登录必须命中该节点。普通 ALB 的 Cookie 黏性不足以隔离试验流量。
- 保持全量分流、旧登录共享状态、普通 API 的 Redis 限流及现有 ALB 健康路径不变。候选应用启用白名单模式和独立状态密钥。若两个候选都可能收到试验流量，未接入 Redis 的节点必须用同一白名单在暂停模式拒绝试验请求。预先核对候选端到 Redis 的鉴权、命名空间和超时。
- 停止时先删除试验节点私有 Redis 中的当次租约，再关闭 `LOGTO_ROUTING_CANARY_ACTIVE`。保留白名单和模式，避免试验邮箱自动落回旧注册链路。出现节点失联、误分流、Redis 认证失败或无法确认请求走向时停止发码。单节点试验仅验证真实连接器和身份路径，跨机 ALB、Redis 及 Logto PostgreSQL 容灾另行验收。

## 验收和回滚

- 从同一客户端出口在 300 秒内发起 1,000 个会话，前 10 秒每秒 20 个。分别记录发起数、实际收件与验证、最终完成数、API/身份源/邮件的 429 与 5xx、MySQL 连接等待、Redis 健康和重复建号。让 A 节点发码、B 节点验证，另测已发码后摘除 A。验证老账号的原业务归属和新账号的一次性积分。
- 本机协议负载可用独立回环 Redis 实例和 Maven 测试 `NativeAuthenticationIntegrationTest#summitVenueEmailArrivalSchedule`。设置 `-Dqf.auth.capacity.load=true -Dqf.auth.venue.enabled=true -Dqf.summit.redis-port=<57xxx>`，运行后读取 `qf-server/target/ny-venue-login.json` 和 `ny-venue-arrivals.csv`。复用上述参数，追加 `-Dqf.auth.venue.failover=true` 运行同一测试类的 `emailVerificationSurvivesSendingNodeShutdown`，验证发码节点关闭后另一节点能验证原验证码，且重放不重复发放积分。
- 在上述峰值测试追加 `-Dqf.auth.venue.single-node=true`，保留真实回环 Redis 并让单个 API 承接全部登录负载。报告记录该拓扑。身份服务和收件仍由本机夹具模拟。
- 即使新用户在自建端注册，账号归属检查仍会使用 Cloud Management API。用压测报告的滚动 10 秒目录请求峰值，加上 Cloud 老用户登录和其他租户流量，向 Logto 核实租户额度。预发须记录真实 Cloud 和自建身份服务的请求数、429 与 5xx，验证受控收件及跨服务器续接。出现超限时停止新增压测流量，归属未知的请求仍走现有保护。
- 出现误分流、重复绑定或积分、持续验证码未送达、异常 429 或 Redis 不健康时，停止新增负载。将两节点的 `LOGTO_ROUTING_REGISTRATION_ENABLED` 同时设为 `false`，排空活动请求，保留已验证 Cloud 和自建账号的分流路径。应用版本回退使用最近验证过的双源版本及相应私有配置。保留绑定表和两个身份库，确保已经注册的自建用户仍可登录。
