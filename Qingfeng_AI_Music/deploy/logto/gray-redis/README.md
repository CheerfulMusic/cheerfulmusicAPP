# 美国 A/B 单邮箱灰度的专用 Redis

本包供持有生产变更锁的发布员审核。目标是两台候选 API 共享一个仅用于白名单登录的状态实例。A 节点失联时试验停止。生产 Redis 高可用仍需独立的跨故障域服务。

## 已核实与授权边界

Workbench 只读检查确认 A 可通过私网连接 B 的 PostgreSQL 25432，B 可通过私网连接 A 的 HTTPS 443。A 的 16379 当前空闲，既有 6379 仅绑定回环且需要认证。A 装有 TLS 链接的 Redis 6.2.24 和 systemd 239。发布 Agent 核对 A/B 位于同一安全组且组内互通策略为 Accept，16379 仍需在受控窗口实测。计划地址是 A 的 172.30.192.184:16379，离机的唯一允许来源是 B 的 172.23.40.163/32。优先保留原安全组，由专用主机 nft 规则和 mTLS 限制来源。仅在实测证明必要且获得批准时，才增加 B 的单地址、单端口临时入站权限。本包未执行生产写入、安装或新端口探测。

## 安装顺序

1. 在 A 检查服务名、系统账户 qf-login-redis、专用配置和状态目录均未占用，16379 没有监听，防火墙的同名表不存在。记录现有 6379 的监听和 Redis 服务状态。核对 /usr/bin/redis-server、/usr/sbin/nft 与现有发行版包。发布员使用独立无登录的系统账户 qf-login-redis。配置目录 /etc/qf-singer-login-gray-redis 建为 root:qf-login-redis 0750，配置、ACL 和密钥文件装为 root:qf-login-redis 0640。systemd 用 StateDirectory 维护独立的 0700 状态目录。已有 Redis 服务、数据目录和 Unix 用户保持原样。
2. 由已有获批签发流程创建短期专用 CA、带选定私网 IP SAN 的 serverAuth 服务端证书，以及分别用于 A、B 和持锁发布员的 clientAuth 证书。CA 私钥留在获批安全存储。服务端只取得 server.crt、server.key、ca.crt。两 API 只取得各自的 api.crt、api.key、ca.crt。为状态 A/B、租约读取 A/B 和租约操作员各生成不同的 32 字节随机十六进制密码。使用 `render-acl.py <管理端租户主机名> <本窗口租约ID> <私有目录> <新ACL文件>`。私有目录含 a.password、b.password、lease-a.password、lease-b.password、lease-operator.password、cloud-client-id、cloud-client-secret。渲染器以 0600 独占创建文件，密码、摘要、密钥及渲染结果留在私有位置。
3. 审核 guard.nft 并保存现有规则证据后，先运行 nft -c -f guard.nft 校验语法。确认仅专用 nft 表允许 A/B 访问独立端口。批准后加载该表，核对两条规则与地址端口。将 unit 安装到 /etc/systemd/system，执行 systemd-analyze verify 校验。启动前再次核对防火墙表，重新加载 systemd，然后仅 start 本包的新 unit。单次灰度窗口保持开机禁用。Redis 只监听指定私网 IP 和 TLS 端口，明文端口关闭，故障后保持停机待查。原实例核查必须仍通过。
4. 在 A/B 两个候选 API 部署私有 overlay。状态用户名为 login-gray-a 和 login-gray-b，只访问 native lock/pending 和固定租户、固定 Management API 凭据派生的四个 Cloud budget/cache 键。独立租约用户名为 login-gray-lease-a/b，只读取同一准确租约键，禁止写入。两节点使用相同且彼此独立的登录状态密钥和 Cloud 缓存加密密钥，以及相同的名单、租约 ID 和目录配置。清除会覆盖候选独立配置的 spring.data.redis.url，候选以白名单暂停模式启动。普通用户登录、普通限流、Worker 和原 ALB 健康检查沿用正式路径。Management API 主机或凭据变更时先暂停，重新生成 ACL。租约 ID 也每窗口重新生成。
5. 从 A/B 核对私网 TLS 服务端身份、客户端证书和各自 ACL。验证另一状态身份能续接同一测试流程。普通状态身份读写租约均应返回 NOPERM。租约身份无法直接或借 Lua 写入。默认账号、其他租约键、其他预算租户、其他凭据缓存以及管理命令都应被拒绝。持锁发布员使用 login-gray-lease-operator 和独立客户端证书，开放时仅执行 `SET <该窗口租约键> open NX EX <获批秒数>`，撤销时执行 `DEL <该窗口租约键>`。Redis 6.2 ACL 能把操作员限制在指定键和 SET/DEL 命令，具体 SET 参数仍由发布程序和操作流程保证。无正 TTL 的标记不会打开应用灰度。仅在两侧均验证通过后才批准真实白名单登录，实测发码与验码分落 A/B。独立采集 Redis 探针和 API 指标，保持普通生产访问不变。

通过本地夹具可启动相同版本的 Redis，使用回环 57xxx 端口替换绑定和目录。`smoke.py <夹具目录> <端口> --lease-source <租约Java源码> --cloud-source <Cloud预算Java源码>` 执行 Redis 6.2 ACL、真实 Lua 和双方 mTLS 测试。目录包含 ca.crt、a/b/operator 的证书私钥、五个密码文件和仅测试用的 lease.id、tenant.hash、credential.hash。Java 集成测试 GrayRedisTlsIntegrationTest 使用同一夹具执行两个 Spring Boot/Lettuce 状态连接，传入 qf.redis.gray.tls-port 和 qf.redis.gray.tls-fixture 两个系统属性。Redis 故障恢复、私网生产 ACL、真实收件和身份流程各需要单独实测。

## 停止和回退

任一节点 TLS/ACL 失败、两端无法共享同一状态、Redis 不可达或驱逐、普通流量 5xx 增加、名单误分流、回调重复消费、身份或积分异常时立即停止试验。两端先暂停白名单和新增注册，保留名单，确保进入试验的邮箱不会回到 Cloud 注册。先撤试验入口，再停止独立 Redis unit，核对 16379 已关闭，最后仅删除 qf_login_gray_16379 防火墙表和本窗口新增的单端口 SG 权限。撤销试验证书和凭据。保留隔离状态和记录供分析。不得清 6379、两个身份库、绑定表和登录审计记录。此临时配置需恢复时按安装顺序重新验证网络、TLS、状态和双方路由。

## Logto PostgreSQL 的安全边界

A/B 的 Logto 进程都指向 B 的唯一 PostgreSQL 主库。只读 SQL 确认 B 当前无活动复制连接、无活动复制槽、未启用同步备用。若获批在 A 上新增物理副本，可先交付与 B 同一主版本的数据副本、私网复制白名单、独立复制凭据、保留期及空间预算、WAL 接收回放监控和备份恢复证据。A 到 B 的现有 25432 通路已验证 TCP 可达，仍需审批复制用户、配置和资源。

没有第三见证或能独立验证旧主失去写权限的机制时，保持 A 为只读备用。可以演练计划内人工切换，先暂停写入、验证 WAL 回放至目标点，再隔离 B 写权限，确认隔离成功后才允许提升 A，随后逐台改连接并验收。分区时无法证明 B 被安全隔离就暂停写入和提升。旧 B 返回后，从新主重新追平，禁止同时写入两个实例。异步复制不能承诺非计划故障零丢失；配置同步提交也要单独计算副本失联时的写入可用性。
