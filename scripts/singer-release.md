# 人人是歌手美东发布与回退

适用于美东 A、B 两台 API、B 上一台 Worker、两台独立 Nginx 站点目录。公开域名为 cheerfulmusic.com。每个发布窗口从线上活动进程重新取得版本。旧深圳脚本指向另一套服务器，仅适用于经核准的深圳拓扑。

## 固定候选与控制入口

在受控发布机运行 Python 3.11 以上版本。通过普通协作流程将批准的提交推至 origin/main 后，执行 git fetch --all，用独立工作树核对 origin/main、source-commit.txt、制品内嵌提交和验收材料的提交完全一致。如果远端变化，重新构建、测试和签发制品。CONTRACT 和 PLAN 是评审人独立交付的 SHA-256。

```sh
git fetch --all
git rev-parse refs/remotes/origin/main
python3 scripts/singer-release.py inspect --package "$PKG" --contract-sha256 "$CONTRACT"
python3 scripts/singer-release.py lock-status --repo "$REPO"
python3 scripts/singer-release.py deploy --repo "$REPO" --package "$PKG" --contract-sha256 "$CONTRACT" --plan "$WINDOW/plan.json" --plan-sha256 "$PLAN"
```

生产发布、暂停、回退和已更新的深圳定时入口共用 origin 上的 refs/heads/ops/singer-production-lock。Git 服务端比较并交换引用，窗口由唯一提交标识。不同控制机发布同一个版本也会争用同一把锁。须在上线前确认两个操作者和 Windows 任务均使用带此锁的入口、账号可创建和按持有者删除该引用，旧执行副本已停用。独立的原生运维命令仍可被有权限的人执行。限制这些命令的日常调用权限，并保留单独的应急权限。

## 窗口交接

交接文件包含 sourceCommit、jarSha256、contractSha256、topology（us-api-a-b-worker-b）、approvedActions 数组、blockers 数组、profile、timeoutSeconds、workbench 及其 workbenchSha256、albController 及其 albSha256。albController 使用当前 ALB 运维工具 alb-weight.py 的 status、dry-drain、drain、dry-warm、warm、dry-swap、swap、dry-restore、restore 接口。配置中的程序及其依赖放在经校验、仅发布管理员可写的目录。inspect 打印当前版本的有序阶段列表。

每个需要在节点上执行的窗口专用脚本放在 `<窗口目录>/<动作>/<阶段>-A.sh` 或 `-B.sh`，其 SHA-256 放在 plan.json 的 packets 对象中（键取相对路径）。目标节点由入口固定。先在隔离副本审查和演练完整脚本及回执，再登记哈希。每步由本阶段的实际检查产生 PASS 回执，最后一行是含 node、phase、sourceCommit、jarSha256、owner 、status 及非空 observations 对象的 JSON。observations 只保留本步实测的无敏感信息数据。程序提供 QF_RELEASE_NODE、QF_RELEASE_COMMIT、QF_JAR_SHA256、QF_LOCK_OWNER。工作台配置通过现有凭据提供方取值，窗口材料和日志不保存凭据。禁止把手填通过回执当作窗口脚本。

1. **baseline。** 两端复核 API、B Worker 的活动 PID、打开的 JAR inode、内嵌 SHA、JAR 哈希、有效 unit 和启动守卫。核对两端 nginx 活动配置、实际网页根目录和文件哈希，核对 ESA、ALB 成员、健康、权重。用当前授权的本机 socket 只读查询 `SELECT DATABASE(), VERSION(), @@server_uuid, @@port, @@read_only, @@super_read_only`，并核对 Flyway 的版本、脚本、校验值及无失败记录。业务数据的 DBA 操作只允许在确认的唯一写主执行。
2. **backup-and-restore-drill。** A 备份运行制品、Web 树、配置、guard、unit、Nginx、权限及数据库。同阶段在 B 备份其运行制品、静态目录和专属配置，分别核验并回传节点回执；数据库备份与隔离恢复由 A 承担。备份业务库使用与服务兼容的 mysqldump，针对 InnoDB 使用 --single-transaction --quick --hex-blob --routines --events --triggers --set-gtid-purged=OFF。冻结同库并行 DDL。在不同 UUID、回环或专用 socket 的实例上实际恢复，核对全表结构、行内容、触发器和迁移史。把备份、恢复回执、binlog/GTID 坐标与候选 SHA 签入窗口。私有备份留在获准的备份存储。
3. **stage-both 与 verify-writer-guards。** 先完成下述双节点制品和兼容回退版本的存放、校验，在审批计划中登记现场实测的 `observedSchemaVersion`（`"78"` 或 `"84"`）。入口在首次基线回执校验完全一致后才执行后续阶段。两节点备份并校验 `/etc/qf-singer-formal-app-v1/bin/jdbc` 的原主类和 `jdbc-artifacts.json`。用 `scripts/singer-writer-gate/build.py --javac <JDK17> --source <经验证的现役原源> --jar <候选 app.jar> --out <空目录>` 基于候选内 SQL 构建 V78/V84 过渡守卫，要求旧源码编译结果逐字节匹配原四个类。审批目录下 `writer-guard/` 保存 `build.json`、主类和注册清单，`plan.json.writerGuardBuildSha256` 固定构建回执。只在窗口中按已摘流节点阶段安装新主类与清单，保留原权限和连接约束，在审批计划登记的 V78 或 V84 按实际 ExecStartPre 的账号、环境和工作目录对 A API、B API、B Worker 逐一验证。
4. **quiesce-writers 与 migration-and-replica。** 暂停新业务写入，排空 API 请求和 Worker 租约、回调处理及其他写入器。核对支付暂停和既有记录，保留恢复所需的队列与回执。现场是 V78 时，DBA 在 A 唯一写主按候选原 SQL 顺序验证已装版本，再迁移 V79–V84 六份脚本、校验最终历史和业务数据。现场已是规范 V84 时，A 只读核验现有迁移历史和 GTID，回传空的 `migratedVersions`，不运行 Flyway 或 DDL。账户、订单、会员与积分表使用稳定编号和摘要核对，V82 对既有 `CANCEL_REQUESTED` 的取消意图回填单列。MySQL DDL 会隐式提交，遇到部分迁移、超时或回执缺失时保持写入冻结和互斥，保存现场交 DBA 核对，按实际已应用语句确定恢复步骤。保留 V79–V83 启动拒绝。保留 A 实际 GTID 水位；B 只等同一水位、核对只读身份和完整 Flyway 历史，由 DBA 确认双端收敛。
5. **verify-post-migration-guards 与滚动。** 用 V84 再跑三个实际角色守卫。先保持写入冻结和支付暂停，核对每个 API/Worker 的实际生效歌词模型为 `gpt-6.1-sol`，再执行启动切换。交替摘流并确认在途请求及后台租约排空，验证候选和兼容回退包读取订单、作品、有效积分和历史记录。每次恢复流量前核对线上进程打开的 JAR、健康组和控制面副本。达到批准的恢复条件后再开放非支付写入，重新核对已确认流水。
**双节点制品。** 上传已验收的 JAR、契约、站点资源及适用的后台资源至 /data/qf-release-staging/<完整 SHA>/，逐一核 SHA-256。使用独立版本目录，重用当前角色的有效配置、服务账户与所有 ExecStartPre 检查。对网站并存的 site、served 和运营素材逐文件核对，保留旧资源路径。生成并留存每台节点的回退清单。A/B 的 Nginx 配置摘要可不同。
**滚动与验收。** ALB 确认两端健康，先将 A 摘至 0，B 维持 100。A 更新 API 和站点，复核进程制品、守卫、本地健康组、实际公网 Host 的首页、只读 API、静态资源哈希和 Core Web 路径。A 权重 1 后先从官网完成登录、创作、刷新、播放、下载和扣分核对。由 A 的活动 JAR 及同一验收请求的日志核对归属后方能切换至 A100/B0。排空 B Worker 的在途调度，切换且单独核验，再切换 B API；验证两台和 Worker 后恢复 B100。通过域名复验中英文首页、无缓存和已有缓存资源、登录、创作恢复、作品读取、下载及告警。保留每一步的 UTC、活动哈希、权重与结果。新购开放范围由独立批准的配置控制。

已在 V84 的节点可沿用已在对应 JAR 和数据库角色下实测的现役守卫。窗口额外核对完整 Flyway 历史。V82 对应 membership_recovery_intents，V83 对应 wechat_month_pass_quotes，V84 对应 annual_membership_credit_windows。

在三个角色的窗口清单同时登记 `candidateJar` 和本节下方的回退项。在每台机器的 `/data/qf-release-staging/<候选 SHA>/activate/<api 或 worker>/<文件名>` 准备候选 drop-in 及适用的 Nginx 配置，文件所有者、权限和摘要须符合该角色的部署要求。API 的站点根路径应指向先期校验完成的独立目录。`switch-api-a`、`switch-worker-b`、`switch-api-b` 和三个回退切换阶段均由入口内建执行，其他节点阶段采用经过校验的窗口脚本。切换前验证摘流、原快照、候选及兼容配置和制品；切换后核对服务持有的 JAR，再由相应验收阶段复核实际路由与角色就绪状态。


### V84 窗口回执

每个回执必须由对应实际检查生成，并附 UTC、源站身份与候选指纹。Flyway `history` 按版本升序记录 `version`（字符串）、`script`、`checksum`（整数）、`type` 和 `success`（布尔值）。字段如下。

| 阶段 | observations 的必需证据 |
| --- | --- |
| `baseline` | 现场对应于已批准 `observedSchemaVersion` 的 `history` |
| `verify-writer-guards` | 与已批准基线相同的 `history`、`guardSha256`、`guardManifestSha256`、A 的 `verifiedRoles=["api"]` 或 B 的 `["api","worker"]`、`paymentPaused=true`、`lyricsModel="gpt-6.1-sol"` |
| `quiesce-writers` | 两节点测得 `writesPaused=true`、`newWorkIntakePaused=true`、`inFlightWrites=0`、`paymentPaused=true` |
| `migration-and-replica` | 两节点 V78–V84 完整 `history`。A 为 `readOnly=false`，给出本次实际执行版本（既成 V84 为空）及实际水位 `primaryGtidSha256`。B 为 `readOnly=true`、`gtidCaughtUp=true`、`migratedVersions=[]`，并回传同一 `primaryGtidSha256` |
| `verify-post-migration-guards`、`verify-rollback-compatibility` | 除改为 V78–V84 完整 `history` 外，同 `verify-writer-guards` |
| 逐角色验证与 `accept` | 活动版本对应角色实测 `paymentPaused=true` 和 `lyricsModel="gpt-6.1-sol"` |

回退窗口固定 `observedSchemaVersion="84"`。同窗口的回退证明额外绑定 `schemaVersion="84"`、`paymentPaused=true` 和 `guardSha256`。V82 候选、守卫、窗口脚本和回执不能混用于本轮。实际服务器脚本需在批准环境生成并按原规范逐项固定摘要。
## 首访与登录资源缓存检查

前端构建自动生成 `.vite/manifest.json`，随站点进入 JAR。发布入口在取得生产锁和执行任何节点操作前，遍历现代浏览器入口、中英文首页共用页面、发现页及按需登录组件的静态 JS/CSS 依赖，检查文件确实存在，并与 ESA 的精确缓存名单和成功响应头名单同时比较。其他按需路由及 legacy 资源不在本项新增检查范围。

窗口目录必须提供 `esa-cache-snapshot.json`，在独立评审的 `plan.json` 中登记 `esaCacheSnapshotSha256`。快照结构为 `{"siteId":192562614474880,"observedAt":"<UTC ISO 时间>","listSiteFunctions":<ListSiteFunctions 完整响应>}`；必须完整取得单页配置、距检查时间不超过 30 分钟。由现有受控云凭据入口实时导出，禁止手填通过材料。可提前独立检查：

```sh
python3 scripts/entry_cache.py --jar "$PKG/app.jar" --esa-snapshot "$WINDOW/esa-cache-snapshot.json"
```

检查只读，不自动修改云配置；缺文件、缺名单、规则被禁用或放宽、状态码缓存或优先级改变都会阻止部署并列出原因。新增文件须先在两台源站暂存并核对实际字节，再按既有精确名单流程更新缓存规则、重新导出并评审快照。检查配置快照不能代替发布后的公网文件哈希、响应头、命中与错误状态码验收。旧资源及可回退名单继续保留。

## 暂停与停止条件

告警使用项目 `scripts/media_health_check.py` 既有 QQ 收件人。若本地邮件服务没有中继，可以将 `QF_ALERT_SMTP_CONFIG` 指向已授权的项目私有 JSON，字段为 `host`、`username`、`passwordFile`，可选 `sender`、`port`、`starttls`。默认使用证书验证的 TLS 465，`starttls: true` 使用 STARTTLS 587。SMTP 口令或服务授权码存于 `passwordFile` 指向的私有文件。测试消息使用独立事件编号，核对一次异常、重复抑制、一次恢复及收件箱时间；系统命令退出和中继接收回执各自单列。

```sh
python3 scripts/singer-release.py pause --repo "$REPO" --package "$PKG" --contract-sha256 "$CONTRACT" --plan "$WINDOW/plan.json" --plan-sha256 "$PLAN"
```

两台实际源站均为 qf-singer-us-origin.service，配置为 /etc/nginx/qf-singer-us-origin-v1/nginx.conf。将经过专项回归的 HTTP 级 map 和 server 级规则安装到本窗口的受控配置，验证目标 server_name、API 子域与后端端口。每台先用实际 nginx 二进制 -t -c 校验，再 reload 该单元。核对新生成请求被拒、已有作品读取、SSE、在途任务复核和业务回调继续处理。暂停新生成还需管理后台已有队列；根据运行角色验证取单开关及在途任务数。

主库角色/UUID、运行 SHA、制品或任一配置摘要不符，隔离恢复失败，迁移错误或复制落后，已摘流节点的对端不健康，模型成本额度未设置，旧版对新数据的业务语义不兼容，或无法收到关键告警时，中止对应窗口并留存现场。连接中断时先查询实际云任务、节点和数据库状态，保持本轮互斥和摘流状态。

## 应用回退

```sh
python3 scripts/singer-release.py rollback --repo "$REPO" --package "$PKG" --contract-sha256 "$CONTRACT" --plan "$WINDOW/plan.json" --plan-sha256 "$PLAN"
```

部署或回退前，入口先核验窗口目录的 rollback-proof.json 及 plan.json 中的 rollbackProofSha256。证明文件绑定 candidateJarSha256、rollbackJarSha256、beforeRecordsSha256、afterRecordsSha256、activeWindowCredits、candidateBalance、rollbackBalance 及 futureAndExpiredExcluded；这些字段从隔离库新订单、流水、作品及有效/未来/过期积分的差分实测回执生成。仅能启动的旧包无法通过权益核验。

rollback 在相同互斥下先暂停新操作，复核当前 schema、旧业务语义、启动守卫及已产生的业务记录。以只读证据记录上线以来的有效订单、积分流水、作品与媒体引用。确认两台处在已声明的起始权重，逐台摘流回退。失败中途产生的混合版本必须按 PID、配置和 ALB 权重重新绑定恢复方案。

API 和 Worker 的实际回退由随候选提交发布的 singer_rollback_node.py 执行。在 plan.json 的 rollback.A.api、rollback.B.api、rollback.B.worker 中指定 previousJar、previousJarSha256 和 files。每项含 path、candidateSha256、beforeSha256。对本轮新增的 drop-in，beforeSha256 为 null。其余旧字节在服务端 `/data/qf-release-staging/<候选 SHA>/rollback/<api 或 worker>/<文件名>`。运行时只允许恢复相应 unit 的 .conf 和 API 的指定 Nginx 配置。所有指纹先核对，已有独立改动会中止。回退后检查实际打开的旧 JAR、节点实测路由和健康，再恢复流量，逐笔确认上述业务记录和余额语义。保持迁移后的数据库与上线后的新增记录，数据库备份仅供隔离恢复及另行批准的灾难恢复。

V84 使用专用兼容回退包，先将该包放入独立版本目录，生成给服务账号校验的制品清单，以同版本守卫在隔离库演练。原配置及原包留存取证。为 A API、B API、B Worker 准备沿用各自有效启动参数、守卫及权限的兼容 drop-in，将回退 JAR 和校验清单路径指向这个独立目录。把文件放入上述节点快照的 `compatible/<文件名>`，在对应 files 项另外登记 `rollbackSha256`，在三个角色登记相同的兼容 JAR 哈希。协调器保持适合本次 schema、且已与兼容包合验的写入守卫在线，先核对原快照、兼容文件和当前配置，再替换本次发布管理的文件。Nginx 使用基于原快照并已签发的停购、暂停生成配置。回退前预验两个包在迁移后可启动，保留有效月段的可用与消费语义。

失败锁不会随超时释放。确认后台操作均结束、两端权重/服务状态与 DBA 状态已登记，且接手人已接管窗口后，使用控制台显示的原持有者提交关闭残留锁。并发者的锁会被拒绝。

```sh
python3 scripts/singer-release.py close-settled-window --repo "$REPO" --owner "$SETTLED_OWNER"
```
