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

## Windows 发布工具

Cloud Assistant 传输在 Windows 使用 Python 3.13 或更新版本，通过系统 PowerShell 读取真实 DACL，确认日志目录仅允许运行用户、LocalSystem 和本机管理员访问。`mkdir(0o700)` 创建新目录；已有目录权限过宽、目录联接或符号链接仍会拒绝，不自动修改旧目录权限。Linux/macOS 保留原来的 POSIX 权限检查。

凭据程序不再绑定开发者个人电脑路径。设置 `QF_CLOUD_CREDENTIAL_PROVIDER` 为已授权的私有 Python 程序；未设置时读取当前代码库内忽略提交的 `.secrets/release-cloud-provider.py`。程序接受 `provider` 参数，向标准输出返回 UTF-8 JSON，包含非空的 `access_key_id` 与 `access_key_secret`；输出只由子进程捕获，失败不回显程序输出。凭据程序和密钥均不得提交。

TLS 使用系统信任证书并保持主机名/证书验证。需要额外 CA 时使用 Python/OpenSSL 的 `SSL_CERT_FILE` 配置，不再依赖 `/etc/ssl/cert.pem`。发布分级读取 Git 文件与输出 JSON 均固定为 UTF-8，无需修改 Windows 全局编码。

此项兼容调整不更改线上音乐策略：三个 KIE/Suno 账号优先、ACE 故障/容量兜底，已受理任务继续绑定原供应商。`singer-music-route-release.py` 仍是绑定旧基线和文件白名单的专项发布器，不能用来发布任意 main 或绕过摘要与基线核验。

## 独立发布已验收的候选

主分支继续推进时，可按本次上线授权发布固定的已验收候选。窗口计划记录完整的 `sourceCommit`、`operatorCommit`、`productionCommit` 和 `releaseMode`，并固定制品与回退证据。控制器核对发布代码的原始文件摘要、包内的源码提交和制品合同摘要。

默认窗口固定当前远端 `main` 的分支头。单独固定的候选和发布器提交可以是远端 `main` 的祖先。取得全局生产锁后，控制器在每个预布置和部署阶段前重新核对。窗口上传钩子取用 `QF_RELEASE_REF`（`refs/heads/main`）、`QF_RELEASE_MAIN_MODE`（`tip` 或 `ancestor`）、`QF_RELEASE_COMMIT`、`QF_RELEASE_OPERATOR_COMMIT` 和 `QF_LOCK_OWNER`，执行对应的提交及锁核验。回退沿用原窗口固定的发布器、回退制品和互斥锁。

## 窗口交接

### V87 升至 V91

V88 为已发布歌名锁定，V89 为分享视频持久任务，V90、V91 分别为图片及文字审核恢复。本批四项 SQL 的名称与规范化摘要均由发布器固定，缺项、撞号、改写及未登记的新迁移仍会拒绝。原有 V1～V87 不变。

首次升级使用 `writerGuardMode=transition-v87-v91`、`observedSchemaVersion=87`，执行完整发布流程；带 DDL 的首次升级不能选择 fast、standard 或连续登录模式。`scripts/singer-writer-gate/build.py` 使用已登记的 V86 源码构建，先复现 V86 四个类，再复现现役 V87 四个类，最后只替换主类中的完整迁移史校验。保留身份、UUID、TLS、GTID 与 31 项积分校验。Windows 归档源码也必须逐类复现相同摘要，不接受任意替代源码。

窗口保留 `writer-guard/baseline/` 的 V87 六件登记、两节点正式角色回执、隔离恢复验证，以及上层 V91 主类、清单、`build.json`、`v91-transition.patch`。计划固定 `installedWriterGuardBuildSha256`、`writerGuardBuildSha256`、`writerGuardTransitionChecksSha256`。`transition-checks.json` 必须绑定本候选和守卫摘要，记录真实隔离库在 V87、V91 上的正式角色校验、缺迁移及错校验值拒绝、31 项积分通过；单独验证驱动不能放行。

先在旧 V87 库验新双版本守卫，暂停新增写入并排空事务，再由 A 持有同一会话的 `qf_singer_schema_migration` 锁依次迁移 V88～V91。B 只确认复制追平 A 的 GTID，不运行 DDL。两端在 V91 重跑各角色守卫后才能切换应用。回退演练保留完整历史、订单、积分及媒体记录，并增加图片审核、文字审核和分享视频队列的行数与摘要；允许新队列表为空，不能缺表或缺回执。

已完成上述升级后的后续同库发布可用 `registered-v91`。旧 V87 制品回退仍使用本窗口已验证的 V87/V91 守卫；不会自动降级数据库。上述说明及本地验证均不代表已执行生产迁移或获得上线授权。

### V91 升至 V93

首次发布使用 `releaseMode=strict`、`writerGuardMode=transition-v91-v93`、`observedSchemaVersion="91"`、`requiresExclusiveDdl=true` 和 `workerBeforePublicA=true`。本次旧版填 `previousLyricsModel=gpt-6.2-sol`，新版填 `expectedLyricsModel=gpt-6.1-sol`，保留 Seed 超时备用。迁移前后尚未切换应用时及恢复旧应用后核对旧模型，切换后逐角色核对新模型。下方通用回执示例以各阶段实际版本为准。

使用已登记 V86 模板复现 V91 类，再生成 V93 守卫和 `v93-transition.patch`。沿用上一节的双节点、三角色、清单与隔离验证要求。守卫只接受完整 V91 或 V93。隔离演练的 `transition-checks.json` 还须证明拒绝 V92，记录 `rejectedIntermediateV92=true`。本地编译探针不能替代正式角色演练。

暂停购买及新任务，排空写事务。A 持有同一连接的迁移锁依次应用 V92 和 V93。V92 保留原人民币报价，新退款表沿用 payment_order.id 的字符集及排序规则。V93 保存 PayPal 首扣计划。B 只等复制追平。若中断在 V92 或部分 DDL，保持暂停，逐表核对并修复，禁止直接恢复流量、跳过校验或删除支付记录。完成后同库发布使用 `registered-v93`。

回退演练的 `retainedRows` 和回退后的行数核验须覆盖 wechat_payment_quote、membership_pass_refund、paypal_renewal_schedule，允许零行。正常回退和 A 灰度失败回退都须在恢复旧应用前取得两端 `verify-rollback-compatibility` 回执。用 `appSha256` 识别当前 API。冻结会员写入（包括回调落账与后台处理），记录 `membershipWritesPaused=true`，核对新增美元报价、预购或赠送转付费订单、季度权益、退款、续费恢复中状态及 PayPal 计划等 V91 无法处理的记录。仅当 `incompatibleMembershipWrites` 为整数 0 才能退回旧应用。存在此类记录时保留数据和暂停状态，改用兼容 V93 的修复版本。完成回退也保留 V93 表及迁移史。

交接文件包含 sourceCommit、jarSha256、contractSha256、topology（us-api-a-b-worker-b）、approvedActions 数组、blockers 数组、profile、timeoutSeconds、workbench 及其 workbenchSha256、albController 及其 albSha256。albController 使用当前 ALB 运维工具 alb-weight.py 的 status、dry-drain、drain、dry-warm、warm、dry-swap、swap、dry-restore、restore 接口。配置中的程序及其依赖放在经校验、仅发布管理员可写的目录。inspect 打印当前版本的有序阶段列表。

每个需要在节点上执行的窗口专用脚本放在 `<窗口目录>/<动作>/<阶段>-A.sh` 或 `-B.sh`，其 SHA-256 放在 plan.json 的 packets 对象中（键取相对路径）。目标节点由入口固定。先在隔离副本审查和演练完整脚本及回执，再登记哈希。每步由本阶段的实际检查产生 PASS 回执，最后一行是含 node、phase、sourceCommit、jarSha256、owner 、status 及非空 observations 对象的 JSON。observations 只保留本步实测的无敏感信息数据。程序提供 QF_RELEASE_NODE、QF_RELEASE_COMMIT、QF_JAR_SHA256、QF_LOCK_OWNER。工作台配置通过现有凭据提供方取值，窗口材料和日志不保存凭据。禁止把手填通过回执当作窗口脚本。

1. **baseline。** 两端复核 API、B Worker 的活动 PID、打开的 JAR inode、内嵌 SHA、JAR 哈希、有效 unit 和启动守卫。核对两端 nginx 活动配置、实际网页根目录和文件哈希，核对 ESA、ALB 成员、健康、权重。用当前授权的本机 socket 只读查询 `SELECT DATABASE(), VERSION(), @@server_uuid, @@port, @@read_only, @@super_read_only`，并核对 Flyway 的版本、脚本、校验值及无失败记录。业务数据的 DBA 操作只允许在确认的唯一写主执行。
2. **backup-and-restore-drill。** A 备份运行制品、Web 树、配置、guard、unit、Nginx、权限及数据库。同阶段在 B 备份其运行制品、静态目录和专属配置，分别核验并回传节点回执；数据库备份与隔离恢复由 A 承担。备份业务库使用与服务兼容的 mysqldump，针对 InnoDB 使用 --single-transaction --quick --hex-blob --routines --events --triggers --set-gtid-purged=OFF。冻结同库并行 DDL。在不同 UUID、回环或专用 socket 的实例上实际恢复，核对全表结构、行内容、触发器和迁移史。把备份、恢复回执、binlog/GTID 坐标与候选 SHA 签入窗口。私有备份留在获准的备份存储。
3. **stage-both 与 verify-writer-guards。** 将 `observedSchemaVersion` 设为 A、B 本次实测版本。候选和两机均为 V86 时选 `writerGuardMode=registered-v86`，保留现役守卫。制品目录提供候选 `app.jar` 和当前三个角色实际打开的 `rollback-app.jar`。窗口的 `writer-guard/` 包含 `build.json`、现场 `jdbc-artifacts.json` 所登记的全部六件、`window-db-A.json`、`window-db-B.json` 和隔离库实跑的 `registered-guard-restore.json`。入口核对可执行守卫及三个角色、两包的内嵌提交和 V1 至 V86 的每条 Flyway 记录。阶段回执的 `history` 包含 V78 至 V86 的九行，同时提供全 86 行的摘要。回退在相同 V86 库上保留订单、积分流水、当前余额、已保存作品和媒体。若审批窗口和候选包均属于历史 V84 环境，按下方历史窗口表验收。V78 至 V84 的升级包通过 `scripts/singer-writer-gate/build.py` 构建并复现原守卫类。
4. **quiesce-writers 与 migration-and-replica。** V86 升 V87 时，计划登记 `writerGuardMode=transition-v86-v87` 与 `observedSchemaVersion=86`。用上一节的 builder、已登记的 V86 源码和候选 JAR 构建双版本守卫。窗口在 `writer-guard/baseline/` 保存完整原始登记，在上层保存新类、清单、构建回执、`v87-transition.patch`、`transition-checks.json`。计划另签入 `installedWriterGuardBuildSha256`、`writerGuardTransitionChecksSha256`。两个节点均须在 V86 上按相应服务身份实际运行新守卫，再关闭新增创作与购入并核对有效业务可读、支付回调可用、队列已排空、连续两次活动写事务为零。
5. **V87 迁移与回退。** A 须在持有 MySQL 命名锁 `qf_singer_schema_migration` 的受控迁移期间执行已核准 V87，并取回锁所属连接编号及 A 的 GTID。B 只读等待该 GTID，再于两机验证全 87 行、三个角色的守卫、支付暂停及 `gpt-6.1-sol` 模型。发现减损订单、退款、积分流水、当前余额、作品或媒体的回退包须暂停发布。回退使用同一批准的计划，以实际 V87 和已安装的双版本守卫校验基线，沿用该守卫和 V87 库运行前版应用。独立的同版本 V87 窗口使用 `registered-v87`，并重新取得其现役三角色、完整回退实物和 V87 测试回执。窗口执行期间任何验证失败均保留跨机互斥，由值班检查线上角色、GTID 和记录后收尾。
**双节点制品。** 上传已验收的 JAR、契约、站点资源及适用的后台资源至 /data/qf-release-staging/<完整 SHA>/，逐一核 SHA-256。使用独立版本目录，重用当前角色的有效配置、服务账户与所有 ExecStartPre 检查。对网站并存的 site、served 和运营素材逐文件核对，保留旧资源路径。生成并留存每台节点的回退清单。A/B 的 Nginx 配置摘要可不同。
**滚动与验收。** ALB 确认两端健康，先将 A 摘至 0，B 维持 100。A 更新 API 和站点，复核进程制品、守卫、本地健康组、实际公网 Host 的首页、只读 API、静态资源哈希和 Core Web 路径。A 权重 1 后先从官网完成登录、创作、刷新、播放、下载和扣分核对。由 A 的活动 JAR 及同一验收请求的日志核对归属后方能切换至 A100/B0。排空 B Worker 的在途调度，切换且单独核验，再切换 B API；验证两台和 Worker 后恢复 B100。通过域名复验中英文首页、无缓存和已有缓存资源、登录、创作恢复、作品读取、下载及告警。保留每一步的 UTC、活动哈希、权重与结果。新购开放范围由独立批准的配置控制。

已在 V84 的节点可沿用已在对应 JAR 和数据库角色下实测的现役守卫。窗口额外核对完整 Flyway 历史。V82 对应 membership_recovery_intents，V83 对应 wechat_month_pass_quotes，V84 对应 annual_membership_credit_windows。

在三个角色的窗口清单同时登记 `candidateJar` 和本节下方的回退项。在每台机器的 `/data/qf-release-staging/<候选 SHA>/activate/<api 或 worker>/<文件名>` 准备候选 drop-in 及适用的 Nginx 配置，文件所有者、权限和摘要须符合该角色的部署要求。API 的站点根路径应指向先期校验完成的独立目录。`switch-api-a`、`switch-worker-b`、`switch-api-b` 和三个回退切换阶段均由入口内建执行，其他节点阶段采用经过校验的窗口脚本。切换前验证摘流、原快照、候选及兼容配置和制品；切换后核对服务持有的 JAR，再由相应验收阶段复核实际路由与角色就绪状态。


### 历史 V84 窗口回执

每个回执必须由对应实际检查生成，并附 UTC、源站身份与候选指纹。Flyway `history` 按版本升序记录 `version`（字符串）、`script`、`checksum`（整数）、`type` 和 `success`（布尔值）。字段如下。

| 阶段 | observations 的必需证据 |
| --- | --- |
| `baseline` | 现场对应于已批准 `observedSchemaVersion` 的 `history` |
| `verify-writer-guards` | 与已批准基线相同的 `history`、`guardSha256`、`guardManifestSha256`、A 的 `verifiedRoles=["api"]` 或 B 的 `["api","worker"]`、`paymentPaused=true`、`lyricsModel="gpt-6.1-sol"` |
| `quiesce-writers` | 两节点测得 `writesPaused=true`、`newWorkIntakePaused=true`、`inFlightWrites=0`、`paymentPaused=true` |
| `migration-and-replica` | 两节点 V78–V84 完整 `history`。A 为 `readOnly=false`，给出本次实际执行版本（既成 V84 为空）及实际水位 `primaryGtidSha256`。B 为 `readOnly=true`、`gtidCaughtUp=true`、`migratedVersions=[]`，并回传同一 `primaryGtidSha256` |
| `verify-post-migration-guards`、`verify-rollback-compatibility` | 除改为 V78–V84 完整 `history` 外，同 `verify-writer-guards` |
| 逐角色验证与 `accept` | 活动版本对应角色实测 `paymentPaused=true` 和 `lyricsModel="gpt-6.1-sol"` |

此历史窗口的回退固定 `observedSchemaVersion="84"`。同窗口的回退证明额外绑定 `schemaVersion="84"`、`paymentPaused=true` 和 `guardSha256`。V82 候选、守卫、窗口脚本和回执不能混用于本轮。实际服务器脚本需在批准环境生成并按原规范逐项固定摘要。
## 首访与登录资源缓存检查

前端构建自动生成 `.vite/manifest.json`，随站点进入 JAR。发布入口在取得生产锁和执行任何节点操作前，遍历现代浏览器入口、中英文首页共用页面、发现页及按需登录组件的静态 JS/CSS 依赖，检查文件确实存在，并与 ESA 的精确缓存名单和成功响应头名单同时比较。其他按需路由及 legacy 资源不在本项新增检查范围。

窗口目录必须提供 `esa-cache-snapshot.json`，在独立评审的 `plan.json` 中登记 `esaCacheSnapshotSha256`。快照结构为 `{"siteId":192562614474880,"observedAt":"<UTC ISO 时间>","listSiteFunctions":<ListSiteFunctions 完整响应>}`；必须完整取得单页配置、距检查时间不超过 30 分钟。由现有受控云凭据入口实时导出，禁止手填通过材料。可提前独立检查：

```sh
python3 scripts/entry_cache.py --jar "$PKG/app.jar" --esa-snapshot "$WINDOW/esa-cache-snapshot.json"
```

检查只读，不自动修改云配置；缺文件、缺名单、规则被禁用或放宽、状态码缓存或优先级改变都会阻止部署并列出原因。新增文件须先在两台源站暂存并核对实际字节，再按既有精确名单流程更新缓存规则、重新导出并评审快照。检查配置快照不能代替发布后的公网文件哈希、响应头、命中与错误状态码验收。旧资源及可回退名单继续保留。

## 暂停与停止条件

正常业务发布可在已批准且固定摘要的计划中设置 `paymentNewOrders: true`。迁移、写入守卫、A 初检及 B Worker 初检仍须实测停购；官网 A 的真实流程验收通过后，B 初检及最终 `accept` 必须实测新购已经恢复。省略该字段沿用限量发布的停购要求。暂停和回退始终要求停购，不因本字段放宽。节点窗口脚本必须保留现有业务配置，并根据实际 Nginx 配置和运行进程生成新购状态回执。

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
## 根据差异选择发布级别

使用生产进程实际打开的 JAR 对应提交作为基线。每次只固定一个候选，在独立工作树运行：

```sh
python3 scripts/release_profile.py --live "$LIVE_SHA" --candidate "$CANDIDATE_SHA"
```

`fast` 用于文案、纯样式和纯展示更新，目标 2–5 分钟。`standard` 用于普通功能更新，目标 5–10 分钟。`strict` 用于认证、支付、积分、数据库、依赖和部署基础设施。自动判断按整次发布的最高风险路径，重命名同时检查旧、新路径。`--mode` 可以作为发布请求的断言，低于自动判定时返回非零。目标时间须以实际发布计时验证。

在美国站窗口设置 `productionCommit` 和 `releaseMode`，入口会对照实际回退制品重新判档。快速和标准窗口只接受已登记且未变化的数据库版本，保留副本追赶确认、运行版本与配置备份、逐台切换和回退。可在窗口明确签入 `verifiedDatabaseBackup` 和 `acceptedBackupSince`，由 A 节点的备份脚本重新核验已通过独立恢复的快照及其完整性，重用该快照。无符合条件快照时应执行原有备份与恢复步骤。已有的未分级窗口继续走严格路径。

快速及标准窗口可选用 `publicCanaryMode: release-smoke`。官网探针须验证公开页面和候选静态资源，节点须见证同一次请求并报告零业务写入。标准窗口在隔离环境覆盖受影响功能。严格窗口按涉及模块验收，并保留对应的生产前置与回退要求。

各阶段输出 `phaseTiming`，含提交、锁、耗时和状态。构建日志单独记录耗时。复用时用制品合同校验提交和 JAR 摘要，同一候选的同一个包分发给 A/B。测试结果只有在测试环境、工具链和测试输入均一致时才可复用。

## 认证专用严格窗口

仅在候选差异属于登录代码和配套文件、数据库结构不变时，使用 `publicCanaryMode: read-only-login`。保留 `strict` 备份、还原证明、发布锁、受保护候选标签、发布前置检查及逐台切换。

窗口计划固定 `canaryMaxCredits: 0`、独立发布标签和操作者提交，并明确 `localGoogleEnabled`。将同一候选源码和 JAR 的隔离登录验收报告放入发布目录的 `evidence/`，在计划固定 `loginAcceptanceEvidencePath` 及 `loginAcceptanceEvidenceSha256`。验收报告为 `environment: isolated`，以 `testLogPath` 和 `testLogSha256` 固定同在 `evidence/` 的真实测试日志，并登记校验器要求的九项结果。只登记实际执行并通过的场景。将官方首页实际引用的候选构建资源路径及 SHA-256 写入 `loginCanaryAsset`。

窗口的 `public-canary.py` 通过协调器提供的 `QF_LOGIN_CANARY_RUNNER` 调用已核对版本的脚本，传入 `WINDOW AFFINITY_FILE`。使用窗口内选定的 A 节点匿名 `SERVERID` 文件，权限需为 0600。探针只访问 HTTPS 和 GET，无真实验证码或 Google 授权写入。A 节点验收报文须核对实际打开的候选 JAR、见证同一请求 ID 的 `begin`、`google`、`hosted`、`protected`、`end`，分别核对官网原生邮箱状态、Google 状态、Cloud 托管状态、受保护积分入口和原生邮箱状态。见证以官方请求及其上游状态为依据。A 和 B 的版本验收报文分别核对共享登录状态、Cloud 分流、自建邮件能力、Google 配置以及 Redis 实际注册比例为 0。

A/B 上线后按授权的测试账号手工完成真实验证码及 Google 授权，独立核对身份归属和幂等后再改变注册比例。首次向新用户开放后，暂停注册须保留支持自建用户继续登录的版本；旧制品回退需要具备同等能力的兼容路径。

本模式只接受双方均已登记 V87、迁移史一致、守卫保持现役且无需 DDL 的窗口。计划固定两端现网的 `paymentNewOrders` 和 `generationNewRequests` 状态。只滚动 API；B Worker 保持原 PID、systemd invocation ID 和原 JAR，不排空或切换。窗口提前固定 `unchangedWorker` 的 `mainPid`、`invocationId` 和 `jarSha256`，同时固定已绑定自建业务身份集合的 `selfHostedOwnerBaselineSha256`。

评审并生成新窗口报文。报文实测 `paymentPaused` 和 `newWorkIntakePaused`，B 同时实测原 Worker 进程、JAR 开启句柄、提交、健康和取单状态。保留 A 的真实隔离数据库恢复、已安装守卫、完整迁移史和两库水位检查，迁移计划为空。A/B 验收确认 Redis 注册比例仍为 0。复用业务回执时重新核对当前窗口和制品，应用切换后的报文禁止替换为旧窗口脚本。

A 验收失败时，只在 B 健康、支付和生成接单保持基线、已绑定自建身份集合未变且注册比例为 0 时恢复 A。已经向新用户开放后，关闭注册比例并保留兼容自建用户的应用。旧版回退报文需实测 Redis 注册比例为 0，且自建身份集合与批准的原快照一致。

## 美东 V89 无迁移滚动发布

`python3 scripts/singer-rolling-v89.py preflight --plan <窗口计划> --plan-sha256 <批准摘要>` 只读核对两台现役 API、B Worker、ALB、注册策略及近期已隔离恢复的数据库备份。生产操作另用同一命令的 `publish`，由既有唯一生产锁串行执行。候选、现网基线和操作者提交均须包含在远端 `main`，并核对制品内嵌提交、正式 JAR 的 89 个迁移文件及精确评审范围。

每台节点在摘流前独立准备并校验配置及旧制品备份、新 JAR、匹配站点和回退材料。先摘 A、核对 A 新进程和站点、将 A 权重升至 1，再切为 A100/B0；依同样步骤更新 B 后恢复双 100。既有数据库结构、Redis 注册比例、连接器和 B Worker 保持现状。公网核验只发 GET 并比对本窗口的静态资源摘要。每步保留 UTC 与阶段耗时。无法确认远端写入结果时保留同一锁并读取该阶段回执，确认未决动作后再恢复。
