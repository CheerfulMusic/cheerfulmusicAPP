# 标准可观测链路实施记录

批准范围：所有业务 API 匿名指标、授权用户 24 小时请求明细、关键业务层级与 SQL、持久任务跨实例关联、独立观测存储、30 天稳定性指标。

固定验证基线：Java agent 2.33.1 / OTel API、SDK 1.67.0 / Collector Contrib 0.145.0 / Data Prepper 2.13.0 / OpenSearch 3.5.0 / Prometheus 3.9.1。锁定版本通过集成验证后才作为运行基线，不使用 latest。（2026-12-04 安全升级：原基线为 Java agent 2.23.0 / OTel 1.57.0，升级后需重新完成隔离链路验证。）

隔离 Compose 明确只供本机测试：OpenSearch 安全插件禁用，端口仅绑定回环地址，容器使用独立项目名与 D 盘数据目录。生产必须启用独立凭据、TLS 和访问控制；这些测试配置不能用于生产。

## 已实现的行为

数据看板的「用户追踪」沿用独立查看白名单，按用户、接口、状态、时间和最低耗时筛选。请求展开后依次显示 Controller、明确列出的业务方法、Mapper、获取数据库连接、JDBC SQL 及外部 HTTP 调用。耗时提供微秒数值和三位小数毫秒显示；SQL 显示经过检查的参数化模板、稳定 SHA-256 指纹及 Mapper 标识。SQL 耗时是 JDBC 客户端执行调用的持续时间，包含调用中的网络等待；流式结果后续读取可能发生在该步骤之外。它不代表数据库服务器内部的 CPU 耗时，也不会自动在主库运行 EXPLAIN。

请求明细只采集单独同意诊断的用户，授权有效期 24 小时。服务端将会话和诊断授权合并查询，不能通过伪造用户 ID 获得授权。没有诊断授权或已撤回的用户不产生新的可关联请求明细；分析分享与诊断授权独立管理。全部业务 API 的匿名请求量、错误率和耗时分布仍独立聚合，包含 401、403、429 和异步 HTTP 完成。公开第三方回调没有登录身份时只计入服务指标。会话和诊断资格确认之前执行的 SQL 不关联到用户明细，请求总耗时仍包含这部分等待。

关键业务方法采用 `observability/agent.properties` 的显式列表，不全量反射每个方法。启用 `jdbc-datasource` 单独采集连接获取；MySQL Connector/J 9.7.0 的 `openTelemetry=DISABLED` 避免与 JDBC agent 重复产生 SQL 步骤。Java agent 不为未授权的子步骤创建录制记录，并在入批处理队列前排除未授权的根请求。授权后的步骤全部记录，不受客户端传入的采样标志影响。出口再次执行字段白名单，去掉 URL、请求正文、SQL 参数、异常消息、事件、链接和进程命令行，同时清除客户端 tracestate。只向第三方传播标准 tracecontext，私有用户授权不通过 baggage 出站。匿名指标强制关闭 trace/span exemplars，避免聚合数据携带单次请求标识；保留看板专用直方图，关闭重复的自动 HTTP/JDBC 直方图。

一键创作任务插入与诊断上下文写入处于同一业务事务。任务执行时重新校验持久授权，并恢复提交请求的父级 trace，支持另一实例执行和双实例重启。显示排队时间、执行次数、任务状态及实例；排队耗时受业务库对应时间戳字段的精度影响。观测失败不会拒绝已批准的业务创作。其他独立队列没有自动获得同一任务的持久关联，需按相同入口接入，不能将其描述为已完成的跨进程覆盖。

明细存于独立 OpenSearch；主业务库只放授权、任务关联和独立迁移版本。查询同时限定服务和环境，以 HTTP 根 span ID 区分共享同一 trace ID 的不同请求；后台任务持久恢复同一请求标识。旧记录缺少请求标识时明确提示只能显示整条 trace，不能声称已按请求拆分。列表采用 PIT / search_after，长请求的步骤每页 200 条，没有 2,000 条截断。快照不包含后续入库的步骤，页面提供刷新入口。读取完成的快照主动关闭，中途放弃的快照由两分钟 TTL 回收。远程响应限制完整响应体大小与总等待时间，包含收到响应头后卡住的情况。撤回会立即使后续查询不可见；远程查询返回前再次核对授权，覆盖撤回竞态。

撤回接口返回 `revoked=true, deleted=false, cleanupStatus=PENDING`，不声称瞬间物理删除。后台每分钟分批扫描，重复删除并处理迟到数据；每批最多 100 个授权，积压时单个授权可能跨多个周期完成。25 小时后必须再完成一次清理才报告当前记录清理完成，撤回标记至少保留 30 天。遇到故障继续显示待确认。清理完成表示当次扫描确认，不能保证未来缓冲区永远不会再投递；迟到记录仍不可查询并继续清除。明细查询限定最近 24 小时，物理过期清理失败时不会展示过期记录。

Prometheus 指标保留 30 天，按配置的服务和环境隔离，可再选版本、实例和 15 分钟／1 小时／24 小时／7 天／30 天窗口。统计范围是应用实际收到的业务 API，请求未到应用的网络失败、静态文件和观测查询本身不计入。窗口请求量通过计数器抓取估算，分位数通过直方图估算，不是逐条审计账本。页面同时显示通道可用性、窗口中断、队列积压、失败投递、拒收及存储访问失败；这些计数不能直接当作最终丢失数。`dropped=null, coverage=UNKNOWN`，不将未知完整性显示为零丢失。超时、部分分片失败、存储不可用都返回 503。

## 隔离运行与复现

在 D 盘独立工作树中操作；所有 Maven target、前端 dist、缓存、日志和运行数据留在 D 盘。日常 8080／5173、主库隧道 13306 不参与验证。

```powershell
# 生成私有测试配置，再准备固定版本镜像。
pwsh -NoProfile -File scripts/start-observability-isolation.ps1 -PrepareOnly
docker compose --env-file D:/it_ai/qf-observability-isolation/.env -f observability/isolation/compose.yml pull
docker pull eclipse-temurin:17.0.18_8-jre
pwsh -NoProfile -File scripts/start-observability-isolation.ps1 -Build
python scripts/verify-observability-isolation.py --restart
python scripts/fault-test-observability-isolation.py
```

首次运行可先执行启动器生成随机私有测试配置；镜像未缓存时按提示 pull 后重试。Java agent 缺失时仅从固定 Maven Central 地址下载，并核对源码中固定的 SHA-256。私有测试密码、会话及令牌仅保存到忽略提交的运行目录。MySQL 端口 13361，只允许固定隔离库；两个应用使用 18081／18082，Search 19210，Prometheus 19091，Collector 14317／14318／18889，均绑定回环地址。测试合成任务不会调用收费模型或支付提供商。

```powershell
# 同一代码和资源预算，B 关闭 agent/新观测，A 完整开启。
pwsh -NoProfile -File scripts/start-observability-isolation.ps1 -Baseline b
python scripts/benchmark-observability-isolation.py --mode both --concurrency 8 --warmup-seconds 20 --block-seconds 10 --report-name benchmark-audit.json
# 完成后恢复双实例，或者只停止本次测试进程；-Services 同时停本次 Compose，保留数据。
pwsh -NoProfile -File scripts/stop-observability-isolation.ps1 -Services
```

压测使用 1,024 个隔离账号，保持连接、预热后按交替顺序执行三个区块对照，不关闭真实限流。匿名指标和授权全量追踪分别测试。开启侧逐次检查关联响应头，防止测到实际上没有采集的实例。每个区块前后等待入库并核对授权请求数及每请求全部六个步骤，防止漏记后得到虚假的性能改善。报告必须同时评估 P95／P99 增长和吞吐下降，原定各不超过 5%；脚本不能把未通过改写成通过。桌面共享资源的短时结果仅是回归线索，正式门槛还需独立业务和观测资源、代表性流量及更长稳定窗口。

## 元数据迁移与生产准备

源 SQL 位于 `Qingfeng_AI_Music/qf-infrastructure/src/main/resources/db/observability/V1__diagnostic_control_metadata.sql`。它不放入核心 `db/migration`，不因诊断功能跨过既有金融 V45 的迁移保护。应用启动在非隔离环境只检查表，不自动创建或迁移。

独立入口 `ObservationSchemaTool` 默认只读，要求明确数据库名、服务器 UUID 和服务器本机端口 3306。显式 `--apply` 后仅运行固定 `db/observability` 的 V1，使用 `diagnostic_schema_history`，保留核心 `flyway_schema_history`。下面只是将来获准上线后的操作模板，本次没有对主库执行：

```text
java -Dloader.main=com.qingfeng.music.server.observability.ObservationSchemaTool \
  -cp application.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  --config /private/production.properties --database qingfeng_music \
  --server-uuid <已核对的服务器UUID> --port=3306
# 建表、配置及数据备份、身份核对和单独迁移授权完成后，才追加 --apply。
```

`observability/production/` 提供 TLS、认证、采集队列、抓取和告警参考配置，不是可直接发布的本机 Compose。应部署独立 Linux 观测资源，Search 开启安全插件，准备签发给对应域名的证书和各自凭据。Collector 的入口要求客户端证书；到 Data Prepper 使用 TLS + Basic；Data Prepper 到 Search 使用 TLS 和写入账号。Prometheus API 使用 TLS + Basic，内部自监控端点通过私网 TLS 代理抓取。私有 CA 导入独立 Java truststore，不关闭证书校验。

应用账号仅授予 `otel-v1-apm-span*` 的搜索、PIT、删除查询和刷新权限；Data Prepper 的索引模板／别名／ISM 初始化由独立维护身份操作，再限制写入账号。业务用户浏览器只能访问固定后端 API，不能提交 OpenSearch DSL、索引名或 PromQL。生产地址、证书、账号、白名单与内存容量要在预发布环境验收，不能将已验证本机语法描述成已验证生产授权。

Prometheus 启动需显式指定 `--storage.tsdb.retention.time=30d` 和 `--web.config.file`。应用需启用 `mysql,observability` 配置，加载私有配置以及 Java agent、扩展 JAR 和固定 agent 配置；开关仍默认 false。启用前先完成性能门槛与健康核验。回退时恢复上一版启动参数和应用 JAR，关闭新观测，保留独立观测数据及元数据表，不逆向删除业务数据。

## 故障边界与隔离环境

Collector 文件队列可跨重启保留，但不是端到端零丢失承诺。Data Prepper 2.13.0 的 trace source 没有端到端确认，进程内缓冲仍可能在崩溃时丢失；SDK 队列满、重试耗尽、磁盘及存储故障也会造成缺失，必须告警并保留 UNKNOWN。后台任务耗时不与 HTTP 请求数量混算，父子步骤并行时不能直接相加。

本机 Docker 只有 2 GB。Windows 共享目录出现过 `DirectoryIteratorException / Cannot allocate memory`；共享文件上的 loop 文件系统也因 9p 写入分配失败而被内核切成只读，因此两种存储方式均未通过最终故障门槛，原数据保留。最终隔离存储使用专用 WSL 2 发行版 `qf-observation-storage` 的原生 ext4 目录，虚拟磁盘直接位于 `D:/it_ai/qf-observability-isolation/linux-vhd/ext4.vhdx`。启动器用已缓存的固定 Temurin 镜像创建根文件系统，关闭该环境的 Windows 盘符自动挂载，并保留隐藏的存储会话。首次绑定核对 UUID，复用时核对文件系统标识、专用标记、卷标签和四个目录，通过 `/mnt/wsl` 的原生 bind 挂载交给 Docker 命名卷。业务数据不经过 Windows 共享目录，也不写回 C 盘。映射记录在 `storage-devices.json`，不改其他发行版、Docker 全局磁盘或全局内存配置，正常准备和复用不需要特权容器。

本次宿主机还出现过内核连续内存分配失败和 WSL 控制连接超时，诊断时做过临时内存整理；没有把这类宿主操作加入应用启动流程。最终完成了专用环境关闭、冷启动恢复、重复身份校验和再次关闭。`stop-observability-isolation.ps1 -Services` 移除本次容器及网络，解除专用挂载后仅终止本次存储发行版，保留虚拟磁盘和测试数据。生产使用独立 Linux 原生存储。文件系统故障期间不能声称数据零损失。

## 2026-11-28 首轮验收（历史记录）

以下为复审前的首轮结果，当前结果见后文复审记录。

| 阶段 | 已获得的证据 |
| --- | --- |
| 1 双实例与持久存储 | 独立 MySQL／Collector／Data Prepper／Search／Prometheus；应用和 Search 重启验证 |
| 2 请求与隐私 | 实际 HTTP／JDBC／外部 HTTP；匿名 401 聚合；SQL 参数、URL、异常事件、命令行未进入存储 |
| 3 业务与 SQL 层级 | 指定业务方法、连接获取、211 次 SQL 的多页读取、稳定指纹、微秒耗时 |
| 4 后台任务 | A 提交后双实例重启，B 执行，仍归属原请求；排队与执行次数验证 |
| 5 查询与撤回 | PIT 列表和步骤分页、账号绑定、撤回后跨实例不可见及实际物理删除 |
| 6 故障与性能 | 最终 48 项端到端检查、14 项断连／队列重启／Search 重启／迟到投递撤回检查通过；性能门槛未通过 |

2026-11-28 完整前端测试 148 文件／1,301 项通过，前端发布构建通过。后端在专用 MySQL 财务和兼容性验证实例上完成 `mvn clean verify`：2,303 项中 2,216 项通过、87 项按条件跳过，失败与错误均为 0。全量验证源码为 `d5f33868`，保留同期主分支的音频归档修复。随后又合入 `6b638e58` 的启动参数校验，最终源码 `17bebaa3` 完成专项 clean verify 和双实例实际启动；Java 业务代码此后未改动。自动化验证没有连接主库。

全量验证修正了一条已有执行器测试：单阶段 0 线程用于停用阶段，非法边界应为负数或所有阶段均为 0，未修改执行器业务行为。另将两条已有 PayPal 场景的测试收件箱处理相互隔离，保留金额、退款及幂等断言，未改支付业务逻辑。独立迁移工具在专用 MySQL 8.4 上验证了默认只读、身份不符拒绝、独立迁移历史、未创建核心迁移历史和重复执行幂等；私有凭据未进入日志或仓库。生产 Collector 配置通过固定版本 validate，Prometheus 配置及 4 条告警规则通过 promtool；这些证据不代表已验证生产 TLS 和账号权限。

最终性能对照使用相同 JAR，A 开启完整采集，B 关闭新观测及 agent，8 并发、每区块 1,000 次空作品列表请求，预热后交替执行三轮。开启侧预热及正式请求共 4,000 条，实际全部入库，`deliveryConfirmed=true`。结果如下：

| 轮次 | P95 关闭→开启（ms） | P99 关闭→开启（ms） | 吞吐关闭→开启（请求／秒） |
| --- | --- | --- | --- |
| 1 | 8.502→15.240（+79.3%） | 10.717→28.099（+162.2%） | 1254.7→831.3（下降 33.7%） |
| 2 | 8.473→9.733（+14.9%） | 13.672→19.051（+39.3%） | 1333.3→1122.3（下降 15.8%） |
| 3 | 7.905→9.349（+18.3%） | 13.232→11.077（−16.3%） | 1524.4→1122.3（下降 26.4%） |

原定 P95／P99 增幅和吞吐下降均不超过 5% 的门槛未达到，`meetsInitialBudget=false`。当前开关保持默认关闭，性能放行条件尚未满足。这个共享桌面上的短时结果不能用来估计生产长期表现；后续须分析授权查询、span 生成与导出成本，并使用独立资源、代表性流量和更长稳定窗口复测，保留授权明细全量采集与匿名指标覆盖。

首轮应用 JAR 的 SHA-256 为 `35c44f4ac5c884d52b2a0906d994f6513d45133aadb38f66c73080622102f089`，扩展 JAR 为 `874d68e7355fec17da352d2d9d9414e7f1432c20fc7e055bd6754ab30f5b1a9d`。本次复审已重新构建，不再使用这两个产物作为当前基线。

运行报告保存在 `D:/it_ai/qf-observability-isolation/` 的 `verification.json`、`fault-verification.json`、`benchmark.json` 和构建验证日志中，不提交令牌及原始诊断数据。

版本配置依据：[Java agent 支持范围](https://opentelemetry.io/docs/zero-code/java/agent/supported-libraries/)、[SDK 1.67.0 自定义接口](https://github.com/open-telemetry/opentelemetry-java/blob/v1.67.0/sdk-extensions/autoconfigure-spi/src/main/java/io/opentelemetry/sdk/autoconfigure/spi/AutoConfigurationCustomizer.java)、[Data Prepper 2.13.0 trace source](https://github.com/opensearch-project/data-prepper/blob/2.13.0/data-prepper-plugins/otel-trace-source/README.md)、[MySQL 驱动追踪开关](https://dev.mysql.com/doc/connector-j/en/connector-j-opentelemetry.html)。

## 2026-11-29 复审修复

复审已修复以下问题：

- 查询收到响应头后，响应体仍可能卡住。现在对完整响应体设置总期限和大小上限，并在超时或中断后取消实际网络交换。
- 多个 HTTP 请求共享客户端传入的 trace ID 时，原来会混合展示步骤。现在按 HTTP 根 span ID 分开查询、分页和恢复后台任务；旧记录明确提示边界未确认。页面切换请求时清除旧的加载状态。
- 诊断授权与查询原来混用 JVM 时间和数据库时间。现在授权、到期、撤回和清理统一使用数据库微秒时钟，并在真实 MySQL 的 UTC、+08:00、-07:00 会话中验证有效期和过期行为。
- 异步超时和错误原来可能过早记录 HTTP 状态。现在只标记事件原因，在最终完成时记录实际状态与总耗时，错误率同时计入非 5xx 的异步失败，避免重复计数。
- 客户端 tracestate 和指标 exemplars 可能携带请求标识。现在清除前者并强制关闭后者。SDK 在创建子步骤前检查进程内的已验证授权；HTTP 根记录只对携带格式正确诊断令牌的请求准备，令牌提示本身不授予授权，且在创建录制记录前替换为空值，出口不允许该字段。网络 baggage 不能设置内部诊断资格。
- 查询和通道健康原来可能混入其他服务／环境。现在请求、步骤和过期清理按配置范围查询，采集通道指标带服务／环境标签。失败投递与拒收告警使用独立条件，任一计数不存在时不再吞掉另一项故障。
- 撤回清理原来逐个账号删除并刷新。现在每批最多 100 个账号，只执行一次删除查询和刷新，确认整批成功后才更新时间。新撤回授权优先清理，旧标记轮询复查；超过 30 天的标记也必须等到 25 小时截止时间后的清理确认，才能删除元数据。部分失败、版本冲突和超时仍保持待确认。
- 启动脚本原来可能复用未刷新的容器配置，或将旧构建标成当前提交。现在按配置内容决定重建本次容器，用实际应用 JAR、扩展 JAR 和 agent 配置的哈希生成版本，并记录独立产物清单。

性能修复还包括关闭重复的自动 HTTP/JDBC 直方图、复用安全资源及 SQL 指纹、缓存 SQL 解析和预编译固定校验模式。授权请求仍保持完整采集，匿名业务指标仍独立聚合，门槛保持 5%。

本轮从本地 `main` 的 `1ebebae5` 开始，修复源码提交为 `8ecdc691`、`23dfc747`。收尾拉取到的 `origin/main` 为 `0d53b669`，与开始时的本地 `main` 各有 95 个独立提交，差异涉及 532 个文件。本次观测审计沿用固定本地基线；报告不表示已验证这批远端更新，也不表示与远端或线上版本相同。完成后只合入本地 `main`，不推送或发布。

最终源码 `23dfc747` 的 `mvn clean verify` 通过：共 2,319 项，2,231 项通过、88 项按条件跳过，失败和错误均为 0。包括真实 MySQL 的三个会话时区用例、完整响应体超时、请求边界、异步最终状态、批量清理部分失败，以及未完成截止时间后清理的旧标记保留。专用财务／兼容性实例使用 23316／57346，诊断实例使用 13361，验证主库连接数为 0。前端 `npm test -- --maxWorkers=2` 为 148 文件／1,302 项通过，`npm run build`（包含 vue-tsc）通过。两项告警规则用例通过固定版本 promtool；三个 Python 和三个 PowerShell 验证／启动脚本通过语法检查。

最终构建的双实例端到端 62 项检查全部通过，包括跨实例重启任务关联、211 次 SQL 的分页、共享 trace ID 的请求隔离、异步最终状态、网络 baggage 伪造无效、令牌／tracestate 不入库、撤回后跨实例隐藏和实际清理。14 项故障恢复检查全部通过，包括 Collector 停机时业务继续、文件队列重启恢复、Search 不可用明确报错、短时存储中断恢复，以及撤回后的迟到数据物理清理。

最终构建版本为 `obs-c610f31db088`，应用 JAR 的 SHA-256 为 `2b09070f07ad1efafdc22df14d0d48069dcb2690a5dcd22215f63f3c66c2307c`，扩展 JAR 为 `77b70d9139bafdf24fffe260a9b9d4199f4b46cdb8f59f8f01148343ba7a40bb`。启动器在对应 `runs/<时间>/artifacts.json` 中同时记录三份文件哈希及源码提交，报告版本基于实际文件。

复审后的性能对照保持 8 并发，同一应用构建和 JVM 预算，每侧预热 20 秒，每轮正式区块 10 秒，执行三轮并交替先后顺序。每个区块前后确认采集排空。匿名模式有正常登录会话但不提供诊断令牌，必须没有新的可关联明细；全量模式逐请求提供有效诊断令牌，要求每请求的六个步骤全部入库。

匿名三轮已完整测量，第三轮吞吐下降 5.45%，未通过 5% 门槛。该次运行随后在全量模式预热时触发脚本的 60,000 次固定计数保护，报告保留 `result=FAIL`，不改成通过。`e7aa99cb` 将计数保护改为按秒数计算，正式 10 秒区块仍保持 60,000 次上限；复用上述已完成的匿名测量，单独重新执行完整全量模式，避免挑选有利轮次。

| 模式 | 轮次 | P95 关闭→开启（ms） | P99 关闭→开启（ms） | 吞吐下降 |
| --- | --- | --- | --- | --- |
| 匿名指标 | 1 | 3.218→3.110（−3.37%） | 4.138→3.807（−7.99%） | 0.63% |
| 匿名指标 | 2 | 3.114→3.128（+0.42%） | 3.821→3.812（−0.23%） | 3.08% |
| 匿名指标 | 3 | 3.074→3.223（+4.84%） | 3.842→4.015（+4.50%） | 5.45% |
| 全量追踪 | 1 | 3.355→5.146（+53.41%） | 4.513→7.050（+56.22%） | 29.28% |
| 全量追踪 | 2 | 3.038→5.371（+76.81%） | 3.804→11.326（+197.71%） | 35.96% |
| 全量追踪 | 3 | 3.068→4.913（+60.15%） | 3.743→6.289（+68.04%） | 32.14% |

全量复测预热及正式区块共 110,849 个授权请求，预期与实际均为 665,094 个步骤，`deliveryConfirmed=true`。完整全量压测流程执行成功，`meetsInitialBudget=false`；流程成功不等于性能放行。匿名与全量模式都未达到三轮 P95／P99 增幅及吞吐下降均不超过 5% 的要求。原有默认关闭开关保持不变，当前不能宣称性能验收已完成。

此结果来自业务 MySQL、采集与索引共同使用桌面资源的环境，Docker 可用内存约 2 GB。结果包含共享资源竞争，现有证据不能把全部开销归因于宿主机。仍需在业务与观测资源独立、配额固定的环境中，针对请求线程与导出线程分析成本，并以代表性流量和更长稳定窗口复测；不能降低门槛、减少授权步骤或挑选有利轮次替代验收。

复审报告位于 `D:/it_ai/qf-observability-isolation/`：`verification.json`（62 项）、`fault-verification.json`（14 项）、`benchmark-final.json`（已完成匿名三轮及随后触发的预热保护错误）、`benchmark-full-final.json`（修正脚本后的全量三轮）。`audit-20261128/` 保留两轮后端完整验证、前端、故障、告警及性能日志；日期沿用本轮审计开始时的目录名。`benchmark-before-final-optimization.json` 保留进一步压缩匿名录制与批量清理之前的对照，不覆盖失败证据。令牌和原始诊断数据不提交。

本轮修复与验证记录合入本地 `main`，保留该工作树原有的 29 个未提交资源删除。未推送远端、未发布线上、未迁移主库、未切换或重启线上服务。日常 8080／5173 未监听，运行清单的 `sourceCommit`／`hotMainCommit` 仍为 `f68ec5ff`；本机日常运行版本未更新。最后停止本次应用、Compose 和专用 WSL 存储会话，测试数据保留，其他 Docker 服务继续运行。
