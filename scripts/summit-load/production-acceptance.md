# 人人是歌手生产验收窗口

范围为美国美东 `us-east-1`。A/B 是现有两个独立源站，A 为 MySQL 写主，B 为 TLS 只读副本并承载生成 Worker。ALB `alb-ye7v5lyu4w9nczbrsh` 为 Standard。运行凭据、回执原始 ID 和私有账单保存在获批的受控目录。生产探测、预发故障演练、供应商独占配额、生产变更分别审批和留证。支付保持暂停。

## Redis 美国 A/B 灰度

**候选窗口**为美国太平洋时间周二至周四 23:30–次日 01:00，实际日期由批准单确定。每阶段保留至少十分钟观测，预留 30 分钟回滚和核对。开始前按活动 PID 记录两个 API、B Worker、Nginx、ALB 权重及 MySQL 版本并保存可恢复的配置快照。

| 阶段 | A/B 和入口 | 流量与通过条件 |
| --- | --- | --- |
| 预验 | 现有 A/B API 保持 100/100。在隔离组用独立端口运行 A-gray/B-gray API。禁止启动第二套生产 Worker | 0% 公开流量。在隔离组完成 A 发起→B 回调和 B 发起→A 回调各 20 次，拒绝已用和过期状态，验证重启和 Redis 断连时的行为 |
| 白名单 | A-gray/B-gray 共用同一个私有 Redis HA 地址、库、命名空间及状态加密密钥。先确认有资格的登录发起、跳转和回调都固定进灰度组 | 公开流量仍 0%，采集测试会话。实测两台各自的登录成功率、拒绝原因和跨节点消费状态 |
| 灰度 | 按服务端稳定分群把新的登录交给 A-gray/B-gray 50/50。普通 API 仍使用原组 | 先 1%，再 5%，各至少 10 分钟且各 50 次合格登录。按实际 cohort header/回执统计占比。样本不足时只延长观察或停在当前阶段 |
| 窗口结束 | 记录 5% 的观测与回滚结果，按本窗口批准的目标保持或撤流 | 进一步扩大比例另行确认。完成版本、路由和告警三方核对 |

在灰度 API 使用 `qingfeng.redis.enabled=true`、`qingfeng.auth.shared-state-enabled=true`、`qingfeng.redis.api-rate-limit-enabled=false`、`qingfeng.agent.admission.mode=db`。Redis 只承载登入状态和登入配额。两台的 ACL 使用专属账号和经隔离测试验证的命名空间、命令、脚本权限。授权撤销、TLS 主机名/CA、备节点、连接和命令超时分别验证。灰度不借用 A 上已启动的 Redis 进程。`/actuator/health/traffic` 包含 DB，排除 Redis；登录 `/actuator/health/loginState` 单独探测和告警。以部署示例 `Qingfeng_AI_Music/deploy/summit-login-ha.properties.example` 为配置基线。

对照变更前 30 分钟，持续记录登录成功率、OAuth 回调 4xx/5xx、状态重复消费、Redis ACL/认证错误、连接/命令 p95、`evicted_keys`、`rejected_connections`、复制延迟、API 5xx、健康组、积分扣发、作品数、生成队列及 MySQL 连接。以下任何情况立即停扩并回退：一次合法跨节点回调重复入账或状态被重复消费、任意 ACL 错误或驱逐、连续两个 10 秒登录健康探针失败、登录成功率较基线降超过 1 个百分点持续 5 分钟、普通 API 5xx 增加超过 0.2 个百分点持续 3 分钟、或发现账本和任务异常。Redis 命令 p95 超 15ms 或复制延迟超 2s 持续 3 分钟停止升级并排查。

回退时把新登录灰度分群切至 0%，已发起的灰度回调保留原路由至状态 TTL 到期或被消费。Redis 故障期间提示重新发起登录，既有会话和普通业务走原路径。校验首页、登录、作品与生成任务及积分历史，摘除灰度 API，逐台校验备份摘要并卸载本次私有配置。保留 Redis 状态、MySQL 记录与日志供核对。现有会话按其原作用域保留。

## 跨服务器 ALB、MySQL 和 502

| 最小资源 | 起始规格 | 职责 |
| --- | --- | --- |
| 两台预发 API | 各 4 vCPU、8 GB、60 GB SSD，跨故障域 | 运行同一候选制品、TLS、Nginx、来路/节点标识。独立管理接口，不使用正式域名 |
| 一台预发 Worker | 4 vCPU、8 GB、80 GB SSD | 运行候选 Worker、生成任务续接和回调；第二个角色需接管时使用同一栅栏 |
| 两台 MySQL | 各 4 vCPU、16 GB，起步 100 GB SSD，按数据大小和日志调整 | MySQL 8.0.46 对应版本，磁盘不少于隔离数据、备份恢复峰值与 binlog 保留所需。跨故障域，独立 DNS 写入端点，GTID、TLS、只读副本和可核验栅栏 |
| ALB 与观测 | 1 个 Standard、1 个隔离 HTTPS 域名与证书、1 个双目标组 | 私网到两台 API，开启 ALB 请求日志、节点 Nginx 日志、指标、联动告警；限制测试入口来源 |
| 压测机与存储 | 4 vCPU、8 GB，单独压测机，受控对象存储 | 送 500 成功读取/秒与生成混合流量，统一时间源和事件账本；SSE、Range、响应状态均有原始证据 |

现行 ALB 443 / HTTPS 的请求超时为 60s、闲置超时为 15s。轮询间隔 2s、超时 5s、失败与恢复阈值各 3 次，A/B 权重均为 100，连接排空关闭，健康检查经 Nginx 代理到聚合 `/actuator/health`。计划改为由 `/__qf_region_ready` 只代理状态码的 `/actuator/health/traffic`，HTTPS/正确 Host、仅 2xx，间隔 2s、超时 2s、失败 2 次、恢复 3 次。在预发验证健康判定抖动后审批。提醒值班员，监听器的 15s 闲置超时要求现有 SSE 心跳间隔小于该值，或使用独立流式路径及已验证的超时。

计划故障先验证对端容量和健康。启用 ALB 连接排空，预发起始 120s，并在预发证明实际触发条件与监听器超时匹配。对计划性切换先暂停目标节点新接单和置权重 0，记录控制面确认时间；确认在途 HTTP 和后台租约为零。健康状态不足以替代在途统计。等待实际排空完成后才重启，保留新接单已关闭的状态直至候选检查通过。先验证直接连节点的 HTTPS/Host/健康及旧任务读取，再启 1% 或低权重，平稳后恢复 100。权重 0 时单独探测该节点。任何阶段对端异常、出现双节点不健康、目标仍有写请求或发现同时存在两个写主时退出该阶段。保留 `proxy_next_upstream off` 作为变更基线。

非计划退出会在健康摘除前造成瞬态网关错误。收集 ALB 日志中的 `status`、`upstream_status`、`upstream_addr`、耗时、request ID、UTC，再对照 Nginx upstream 记录、服务退出时间和健康状态变化。核验是 ALB 建连失败、Nginx 到本机上游失败或应用直接响应后再调整参数。前端候选对经核对的作品、任务和公开歌词 GET 收到 502/504 时在原截止时间内最多重读一次，遵守 `Retry-After`。写入超时后查询原作品/任务及原请求键的真实结果。使用可续传 Range 与带原事件游标的 SSE，演练中须检查它们按现有客户端能力重新获得内容。

MySQL 演练使用隔离恢复的脱敏数据。持续记录每个已确认事务的稳定编号和哈希；分别注入 API 掉线、延迟、连接池耗尽、数据库断连、主节点退出、重复回调及 Worker 重启。在故障时先把旧主隔离出所有写入口（保留双方 GTID），验证候选副本确已执行已确认事务后才提升；写 DNS 或代理仅切到通过角色检查的唯一主。恢复后检查原任务租约和回调、DB 主从、队列、作品、积分逐笔守恒及同一幂等键只生效一次。未追平时保持只读或暂停写入。旧主重新接入先重建/追平为只读副本。回切重复写入栅栏、GTID 和快照验证，不以旧快照覆盖新数据。

同一外部压测时钟记录故障注入和稳定恢复的 UTC、滑动采样和固定窗口。ALB 节点接管 ≤30s，普通服务 ≤60s，数据库和核心业务 ≤300s。对已确认核心事务逐项比较，支付、积分、作品和任务的目标 RPO 为 0，运营埋点 ≤60s。先承诺零丢失所需持久化和复制确认机制，并用非计划主库完全失联场景验证。异步复制当前 0s 的观测只能证明取样时刻延迟。已有独立机房方案和同机验收回执分别登记。

参考 [ALB 健康检查](https://www.alibabacloud.com/help/en/slb/application-load-balancer/alb-health-check)、[ALB 连接排空](https://www.alibabacloud.com/help/en/slb/application-load-balancer/smooth-transition-of-alb-request-by-connection-graceful-interrupt)、[ALB 502 判读](https://www.alibabacloud.com/help/en/slb/application-load-balancer/support/faq-about-alb)、[Nginx 上游重试](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_next_upstream)。

## 真实供应商独占配额与费用

供应商直连工具验证单账户配额、实际在途、延时和账单。应用的三路布置、ACE 溢出、客户积分与归档要另用同一获批隔离配额，按应用侧 [KIE 与 ACE 容量验收](../../Qingfeng_AI_Music/deploy/music-provider-capacity.md) 验证。两套工具和预热共用一张授权额度账本，样例预算互不叠加。

```sh
python3 -B scripts/summit-load/provider_capacity.py scripts/summit-load/provider-capacity.full.example.json
python3 -B -m unittest discover -s scripts/summit-load -p test_provider_capacity.py
```

默认只计算授权上限，不读凭据、不发请求。每个实际账户先在控制台取得账户归属、接口与模型名、实际配额和档位、轮询是否收费、账单限额、已隔离或独占的资源证明。KIE 的三把 key 必须属于三个不同的账单作用域。ACE 核对实际 V1 与五并发资格。BytePlus 核对区、Endpoint/模型和账户容量。OpenAI 核对 API 项目及实际 GPT 模型。模板 GPT 固定为线上观测的 `gpt-6.1-sol`，对 `gpt-6.2-sol` 的对照测试须授权到精确模型名和项目。公开标准只供估算。[KIE 价格](https://kie.ai/music-api)、[ACE 价格](https://acemusic.ai/api-docs/pricing/)、[ModelArk 价格](https://docs.byteplus.com/en/docs/modelark/model-pricing)、[GPT 模型](https://developers.openai.com/api/docs/models/gpt-6.2-sol)。

| 草案 | 形状 | 所有尝试上限 | 标准价预占 |
| --- | --- | ---: | ---: |
| 小额预热 | KIE 每号 2 个任务、每任务 12 次查询，ACE 1 个任务、8 次查询，Dola 与 GPT 各 100 请求 | 287 | USD 1.2736 |
| 满载单轮 | KIE 三号各 100、ACE 5，每个音频任务预留 24 次查询；Dola/GPT 各 500，50 并发 | 8625 | USD 22.568 |

数字使用最坏输入 512 tokens、最大输出 512 tokens、KIE 每生成 USD 0.06、ACE 每生成 USD 0.12、音频查询按待验证零价、Dola USD 0.50/3、GPT USD 2/10 每百万 input/output tokens，向上预留微美元。OpenAI 输出包括 reasoning。确认任何价格、查询费、输入或模型不一致时先改清单并重新批准。达到 100 个接受在途要求任务足够慢，KIE 每账户创建上限 18/10s。文本的真实 TPM/RPM 按时序测量，500 次样例只能用于并发与小样，达到整体声明 RPM/TPM 需按窗口和 token 形状单独批准更大请求数。真实观测低于目标照实出报表。

值班人与账单所有者在批准单以 UTC 标明窗口、测试环境、独占配额、每路调用/费用、总上限和模型 ID。窗口开端留 15 分钟确认身份、正常业务和账单基线，再从预热开始；终止时间前留至少 30 分钟查收、对账和复原。小额授权的 1100 次及 USD 55 的总额度不能覆盖满载样例 8625 次。对实际清单另行审批，固定 SHA-256 后仅由同一台负载机发起，并在安全渠道注入清单引用的凭据。

```sh
python3 -B scripts/summit-load/provider_capacity.py "$PRIVATE_MANIFEST" --execute --approval-sha256 "$APPROVED_SHA256"
```

每次发送前记录预占和 UTC，PAC/代理和重定向禁用。出现第一次认证、限流、未知提交、报价不一致、异常或触及任一用量上限时停止新增，已获任务编号可在剩余批准调用额度和时间内继续查询。没有自动重提交。脚本只使用合成文本且以原编号认领结果。SQLite 账本和账单保持私有，清单在一次批准中只在单一固定路径执行，保留账本供重启后核对。外显报表只包含脱敏聚合、峰值、状态及 p50/p95/p99。将预占、可取的实际用量和账单对平，并用应用侧隔离运行的积分流水、供应商原始受理和媒体归档证明闭环。

## 发布与告警门槛

发布候选以 Git 快照、前后台测试与构建、后端验证及制品 SHA 绑定。若生产在 V78，V79–V84 的支付/会员迁移只在冻结写入并获批的窗口执行。已到 V84 的数据库仅核验规范历史和复制水位。本次窗口使用从候选 SQL 生成的 V78/V84 守卫，核对 DBA 主库迁移与副本实际 GTID 回执。迁移在支付关闭、业务写入排空时执行。隔离回归的订单、会员、积分、非支付写入和兼容回退须通过，且生产守卫、备份恢复和目标配置有独立批准，才能执行发布。保留同数据上的积分、作品、任务、已确认回执比对。配置更改、排空、回滚和所有节点日志使用同一变更锁和 UTC 记录。

沿用现有 QQ 收件路由，异常和恢复用独立测试事件编号。至少检查连续两次相同状态只发一封、状态恢复只发一封、邮件中继的 QQ SMTP 返回码、以及回执与候选脚本摘要对应。维护窗口内另核对部署主机的调度器和私有 SMTP 配置、真实告警及独立告警信道。使用受控告警测试事件验证运输链路。Redis、ALB 和数据库故障只在预发主动注入。
