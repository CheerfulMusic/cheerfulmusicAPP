# 自建 Logto 登录分流

站内验证码入口先识别账号归属，再发码并绑定本次验证的身份源。未迁移的 Cloud 账号保留 Cloud 登录。自建端已有可信映射的账号继续在自建端登录。只有两端查询完整、查无存量且业务库查无历史关联，才在自建端创建新账号。查询失败时暂缓新注册，身份冲突交由核验。绑定以 issuer/sub 为准，归属持久化到原业务用户。已有可信绑定的 Google 账号继续登录。符合注册条件的 Google 用户经自建 Logto 创建账号，其他邮箱归属场景引导到站内验证码。

## 接入预发

1. 准备两个 API 实例、独立业务 MySQL、私有 Redis、自建 Logto 与 PostgreSQL、独立邮件连接器和受控收件箱。沿用业务 Cloud issuer 的历史值。生产自建 issuer 通过已审核的 HTTPS 域名提供，预发用独立 HTTPS issuer。管理员端口走私网。
2. 在已备份并确认归属的业务库执行 [登录分流建表脚本](login-routing-schema.mysql.sql)，检查建表语句、外键和索引。脚本从 `creator.id` 读取字符集和排序规则，供外键列使用；不要用数据库默认排序规则代替，也不要为建表修改存量用户表。它是单独审批的增量操作，使用 V87 的库也可接入。先在预发确认旧版应用仍能读写同一套业务数据。
3. 自建 Logto 开启邮箱验证码登录与注册。峰会注册选择邮箱验证流程，密码设为可选项。配置隔离的邮件接收端。核对两端 Traditional Web App 的回调地址与业务入口一致，分别为两端配置 Management API 应用。生产 Cloud 自定义域 `auth.cheerfulmusic.com` 对应管理租户 `hslzwz.logto.app`，预发 Cloud 使用自己的 `<tenant>.logto.app` issuer。服务端只用管理凭据换取访问令牌并执行精确目录读取。 [Logto 注册配置](https://docs.logto.io/end-user-flows/sign-up-and-sign-in/sign-up) · [Logto Management API](https://docs.logto.io/integrate-logto/interact-with-management-api)
4. 两台 API 使用相同的 [分流配置](login-routing.properties.example) 与 [共享登录配置](../summit-login-ha.properties.example)。分别生成 32 字节随机值作为 Base64 格式的联系标识 HMAC 密钥和 Redis 登录状态密钥，经私有配置注入。需要现场预算时加载 [峰会预算](../summit-login.properties.example)。两节点的应用版本、Redis、签名密钥和限流配置一致后，再切流。
5. 先启用分流并保持 `LOGTO_ROUTING_REGISTRATION_ENABLED=false`。使用授权样本核对 Cloud 老用户的邮箱、手机号和社交绑定覆盖范围，确认只存在 Cloud 的账号被识别。完成目录覆盖和自建邮件验证后，才启用首次注册。已导入的账号需要经过已核验的 subject bridge 和原业务账号下的迁移验证，才切到自建。
6. 短信范围为中国大陆和英国。启用站内短信桥接，分别配置大陆和英国送达通道，国际允许列表设为 `GB`。两地都启用时选择桥接模式并将 `qingfeng.auth.logto.phone-mainland-mas-enabled` 设为 `false`，实测各地受控号码的收件。 [Logto 短信连接器](https://docs.logto.io/connectors/sms-connectors)
7. 在自建端配置官方 Google 连接器，OAuth Client ID 与网站 Google 入口一致。将连接器实例 ID 写入两节点的 `LOGTO_ROUTING_LOCAL_GOOGLE_CONNECTOR_ID`。预发确认 Cloud 管理接口可按 `google` 和 Google subject 精确查询，覆盖旧租户的社交身份。验收已绑定账号、全新 Google 账号、查不到归属及重复回调。第三方邮箱缺少 Google 权威证明时引导站内邮箱验证码。 [Google 连接器](https://docs.logto.io/integrations/google) · [Google 身份凭证校验](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token)

## 正式环境单邮箱灰度

在预发和获准变更的正式环境中，逐个核对实际发码的自建与 Cloud Logto 实例。备份邮件连接器和现有自定义邮件模板，将 `Register`、`SignIn`、`ForgotPassword` 和 `Generic` 的连接器默认文案更新为英文。使用管理凭据将 [英文验证码模板](email-code-templates.json) 提交给 `PUT /api/email-templates`。用 `GET /api/email-templates` 检查这些用途已有的其他语言模板，将对应主题和正文同步为英文，覆盖托管登录及仍在进行的旧会话。使用受控收件箱从 `/` 和 `/zh/` 分别验收注册、验证码登录和密码重置，并按已启用的账号关联和迁移入口验收收件与验码。 [Logto 邮件模板 API](https://openapi.logto.io/operation/operation-replaceemailtemplates)

邮件和 Google 连接器分开配置和启用。使用 [本地配置生成器](render-canary-connector.py) 生成 Logto 1.45.0 控制台所需的配置。使用 `directmail-smtp --identity <杭州已验证的 login.cheerfulmusic.com 发件地址>` 或 `google --identity <站点现用 OAuth Client ID>`，均需传入仓库外的 `--secret-file` 和私有目录中的 `--output`。生成器只创建权限为 `0600` 的新文件。DirectMail 使用杭州端点的 465 端口及 TLS，包含此版本要求的 Register、SignIn、ForgotPassword 和 Generic 四种模板；邮箱灰度只对获准收件人发送。Google 复用站点客户端，先确认连接器实例 ID 和实际采用的回调流程。 [SMTP 连接器规范](https://docs.logto.io/integrations/smtp) · [Google 连接器规范](https://docs.logto.io/integrations/google)

| 材料 | 交接方式 |
| --- | --- |
| 发布账号 | 用有项目仓库写权限的账号完成 GitHub CLI 设备授权。发布员实测可取得唯一发布锁后再变更。 |
| 阿里云 DirectMail | 在杭州区域核对已验证的事务发件地址、实际额度和现有 SMTP 凭据的安全引用。控制台仅配置密码。若需创建新发信身份或修改凭据，单独完成授权后由管理员操作。QQ 收件箱用于确认投递。 |
| Cloud Management API | 现有机器应用已有管理角色。发布员需要 App ID 与 Secret 的私有注入位置，用于精确查验账号归属。 |
| 自建 Logto 应用 | 发布员通过私有管理入口核对现有 OIDC APP、M2M APP、回调和邮件连接器。在安全配置里引用凭据。 |
| 真实验收账号 | 邮箱老账号和新账号已分别指定，启用前核对自建目录和业务映射。若验证 Google 首次注册，另用受控且从未注册本站的 Gmail 或 Google Workspace。用户本人输入验证码及完成 Google 授权。 |

专用 Redis、两节点证书与 ACL、激活 ID、状态加密和归属 HMAC 密钥由发布员在批准的环境生成或复用，三种密钥分开保存。真实峰值前核对 Cloud 租户与邮件通道的实际发送预算，并验证数据库与负载均衡的故障恢复。

- A/B 保持全量 `LOGTO_ROUTING_ENABLED=false` 和原有公开登录设置。私有配置填入两端完全一致的 `LOGTO_ROUTING_CANARY_MODE=true` 与 `LOGTO_ROUTING_CANARY_EMAILS`，预置 `LOGTO_ROUTING_CANARY_ACTIVE=false`。使用独立的灰度状态密钥及双方可达的私有 Redis，现有登录的 Redis 开关、短信区域和会话路径沿用正式配置。
- 激活前确认增量数据库表、两端目录权限、真实发码连接器和自建 OIDC 应用。验证公开自建入口无法绕过站内白名单建立身份。只有站内后端能够使用自建注册流程的情况下才开放单邮箱注册。激活的 `CANARY_ACTIVE` 和注册开关须在两节点一致后再请测试人操作。
- 灰度启用 Cloud Management 共享预算。A/B 使用同一个 Redis、相同预算，以及单独的 `LOGTO_ROUTING_CLOUD_MANAGEMENT_STATE_KEY`，其值为 32 随机字节的 Base64。旧全量方案可显式启用 `LOGTO_ROUTING_CLOUD_MANAGEMENT_SHARED`。Redis 不可用、配额用尽或上游响应异常时，目录返回 UNKNOWN，建号继续阻止。短期访问令牌加密后跨节点复用，429 暂停整套租户的新查询。访问令牌刷新和目录读取都计入预算，已获登录凭据的普通 Cloud/Apple 路径继续沿用原实现。
- 使用站内账户页的邮箱验证码入口，分别记录已授权的 Cloud 老账号和两端查无记录的新账号。Google 使用单独获准的 Gmail 或 Workspace 账号。验码与 Google 同意由测试人操作，跨节点登录用已审批的低流量定向步骤验证。
- 已获授权的单邮箱注册若在自建端已创建身份、业务库尚未绑定，可在下一次灰度窗口由发布员单独配置 `LOGTO_ROUTING_CANARY_RECOVERY_PIN`。私有值由三个空格分隔的字段组成，分别是自建 issuer、该邮箱的现有路由 HMAC 和审计确认的 issuer/subject SHA-256。核对 Cloud 无记录、自建端恰有这一身份、业务历史和绑定均为空。名单内访客在站内选择邮箱验证码登录并输入新码，由同一流程完成校验、业务绑定和首次积分。完成后撤销租约并移除恢复配置。已有资产或归属冲突时保持待核验。
- 每次发布生成新的 32 位小写十六进制 `LOGTO_ROUTING_CANARY_LEASE_ID`，两节点一致。两台 API 分别使用私有配置中的 `LOGTO_ROUTING_CANARY_LEASE_REDIS_USERNAME` 和 `LOGTO_ROUTING_CANARY_LEASE_REDIS_PASSWORD`，以独立的只读身份检查标记，沿用灰度 Redis 的端点和 TLS。即使配置了 `CANARY_ACTIVE=true`，也要由持锁人在私有 Redis 以 `SET qingfeng:login:canary:lease:<id> open NX EX <窗口剩余秒数>` 放行。状态和目录预算身份均不能访问租约，只有操作身份可以写入和删除。
- 需要急停时，从私有 Redis 删除该次激活标记，两台节点在后续请求上立即暂停灰度。激活标记过期、没有设置有效期或 Redis 不可用也暂停。停止新增测试，核对在途登录，随后在 A/B 设 `LOGTO_ROUTING_CANARY_ACTIVE=false` 并关闭新增注册，保留模式和名单。上线及回退只用具备名单保护的构建，保留已验证的映射。如果在 Redis 故障转移期间无法确认删除已同步，维持灰度入口关闭直到核实两端。

## 单节点白名单试验

- 两台正常节点都缺少可安全访问的共享 Redis 时，将白名单试验限制在单台已验证节点、单个受控邮箱和获批入口。只有具备 TLS、身份核验和全程固定路由的私有入口才可发码。同一受控会话的发码、验码及后续登录必须命中该节点。普通 ALB 的 Cookie 黏性不足以隔离试验流量。
- 保持全量分流、旧登录共享状态、普通 API 的 Redis 限流及现有 ALB 健康路径不变。候选应用启用白名单模式和独立状态密钥。若两个候选都可能收到试验流量，未接入 Redis 的节点必须用同一白名单在暂停模式拒绝试验请求。预先核对候选端到 Redis 的鉴权、命名空间和超时。
- 停止时先删除试验节点私有 Redis 中的当次租约，再关闭 `LOGTO_ROUTING_CANARY_ACTIVE`。保留白名单和模式，避免试验邮箱自动落回旧注册链路。出现节点失联、误分流、Redis 认证失败或无法确认请求走向时停止发码。单节点试验仅验证真实连接器和身份路径，跨机 ALB、Redis 及 Logto PostgreSQL 容灾另行验收。

### 自建身份入口

美国 A/B 当前的 `id.cheerfulmusic.com` origin 独立于 `auth.cheerfulmusic.com`。原只读配置保留了公开发现，但拦截站内后端需要的授权及发码请求。灰度可保留现有正式 issuer、证书、ALB 和节点，在原有 `id` vhost 上按来源仅向应用放行：

1. 确认现有 ALB 监听为 `X-Forwarded-For` 追加真实直连来源，Nginx 只信任实际 ALB 套接字地址，并使用 `real_ip_recursive off` 取最后一跳。若监听保留客户端传入的头、间接代理替换来源，或无法验证实际地址，继续保持所有写路径关闭。不得信任客户端提交的左侧 IP、任意自定义头或整个 VPC 地址段。
2. 从监控或受控只读探针确认两台 API 的实际、专用出口地址。实例的公开 EIP 不能代替真实出口证据。以 `<已验证地址>/32 1;` 的格式写入两台机器的私有 `/etc/nginx/qf-singer-us-origin-v1/id-native-egress.conf`，仅将可信 ALB 套接字地址写入同目录下的 `id-native-alb-peers.conf`。业务源站探针和服务器自身地址不加入 ALB 清单。没有已验证地址时保留空文件。两份清单必须同时匹配才允许后端身份操作。
3. 在现有 `/etc/nginx/qf-singer-us-origin-v1/nginx.conf` 的 `http` 段加入 [策略片段](id-canary-origin-policy.conf.example)。只在独立的 `id.cheerfulmusic.com` vhost 以 [转发片段](id-canary-origin-forwarding.conf.example) 替换原有方法检查和各个 location，保留原 ALB 来源门禁、Host 校验、TLS 及转发头。公开侧保留发现、JWKS 和只读登录配置。禁止直达 origin 或容器端口。保持 `auth`、Apple 和业务域名各自原有规则。
4. 配置先通过 `nginx -t`。实际验收记录外部发现读取成功、外部发码和授权被拒绝、客户伪造 XFF 前缀仍被拒绝、每台 API 经同一 HTTPS issuer 的只读目录可达。两端结果一致后才使用白名单发码。停止灰度时先切断站内新流程，再清空私有来源文件并重载，或恢复已留存的原 `id` vhost。

### 已用邮箱注册的账号绑定 Google

定向灰度仍只处理获准邮箱。全路由模式下，已有账号首次关联 Google 使用 Redis 的紧急暂停状态，关联资格由自建身份映射和账号归属校验决定。邮箱验证码注册和 Google 首次注册继续使用各自的注册比例。

Google 登录通过授权凭证完成。对于 Google 签名凭证和用户信息均确认归属的个人 Gmail，系统检查自建 Logto 主体和既有业务用户唯一对应，并确认 Cloud 及历史身份无冲突，再将 Google 身份关联到原账号。符合条件的其他邮箱可使用浏览器中十分钟内签发的原账号会话建立关联。归属无法确认时，引导用户使用原登录入口。新发起的 Google 登录流程不会发邮箱验证码。用户主动选择邮箱登录时，验证码仍由原邮件链路发送。

A/B 自建身份入口仅为后端增加精确的 `GET /api/experience/interaction`，使用原有私有来源保护。先验证公网仍拒绝该路径，且两台 API 的私有请求均到达 Logto。低流量验收包括跨节点完成验证码、退出后用 Google 登录，以及前后核对同一业务用户和积分记录。回退时恢复变更前的 A/B 应用和私有路由配置，保留已核验的身份绑定。

## 验收和回滚

- 从同一客户端出口在 300 秒内发起 1,000 个会话，前 10 秒每秒 20 个。分别记录发起数、实际收件与验证、最终完成数、API/身份源/邮件的 429 与 5xx、MySQL 连接等待、Redis 健康和重复建号。让 A 节点发码、B 节点验证，另测已发码后摘除 A。验证老账号的原业务归属和新账号的一次性积分。
- 本机协议负载可用独立回环 Redis 实例和 Maven 测试 `NativeAuthenticationIntegrationTest#summitVenueEmailArrivalSchedule`。设置 `-Dqf.auth.capacity.load=true -Dqf.auth.venue.enabled=true -Dqf.summit.redis-port=<57xxx>`，运行后读取 `qf-server/target/ny-venue-login.json` 和 `ny-venue-arrivals.csv`。复用上述参数，追加 `-Dqf.auth.venue.failover=true` 运行同一测试类的 `emailVerificationSurvivesSendingNodeShutdown`，验证发码节点关闭后另一节点能验证原验证码，且重放不重复发放积分。
- 在上述峰值测试追加 `-Dqf.auth.venue.single-node=true`，保留真实回环 Redis 并让单个 API 承接全部登录负载。报告记录该拓扑。身份服务和收件仍由本机夹具模拟。
- 即使新用户在自建端注册，发码前和建号前也各查询一次 Cloud Management API。隔离曲线峰值为滚动 10 秒 234 次。默认共享预算为持续 12 次/秒，允许初始突发 80 次，无法承接该峰值。750 毫秒用于预算等待，HTTP 和 Redis 另有超时。测试前须结合实际租户额度、普通老用户流量、令牌刷新与重试留出余量。免费租户控制台未显示专属限额，可按 [Logto 默认令牌桶](https://docs.logto.io/logto-cloud/system-limit) 预估。预发须记录真实请求、429 与 5xx，核对受控收件及跨服务器续接。接近上游配额时停止新增负载，归属未知的请求继续拦截注册。
- 出现误分流、重复绑定或积分、持续验证码未送达、异常 429 或 Redis 不健康时，停止新增负载。将两节点的 `LOGTO_ROUTING_REGISTRATION_ENABLED` 同时设为 `false`，排空活动请求，保留已验证 Cloud 和自建账号的分流路径。应用版本回退使用最近验证过的双源版本及相应私有配置。保留绑定表和两个身份库，确保已经注册的自建用户仍可登录。
