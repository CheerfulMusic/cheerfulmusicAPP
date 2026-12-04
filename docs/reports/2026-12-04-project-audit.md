# 青妙音乐项目审计与修复方案

2026 年 12 月 4 日审计了用户端、管理端、后端支付和会员权益，以及依赖、构建、迁移校验和日常发布脚本。审计起点是本地 `main` 的 `e8a780770`，包含此次拉取的 `origin/main`（`692eaaedd`）和另外 18 个本地提交。下文保留审计起点的影响说明，并记录后续代码修复与验证。线上历史收款差异仍需独立核对；本次代码收尾未操作线上账单或发布服务。

## PayPal 跨账期对账可能漏记已付款账单

**影响。** 对账从订阅的 `last_payment` 取最近付款，只查询该时刻前后一秒的交易。历史复核再从本地已入账的交易出发。若两个付费周期积压，迟到的旧收款通知也只会触发订阅级对账。隔离 H2 实验中，模拟渠道保存了两笔已完成交易。执行两轮对账并重放第一笔的已验证通知后，处理器返回已处理，本地只有第二笔付款和一个账期。实际商户需通过独立对账确定受影响的订单数。[订阅对账实现](../../Qingfeng_AI_Music/qf-server/src/main/java/com/qingfeng/music/server/payment/PayPalMemberships.java)

**修复方案。** 按商户、环境和订阅保存已核对的时间范围，分段读取渠道交易，逐笔核验归属、金额、币种和账期。使用现有交易唯一键写入付款与权益，整段成功后推进游标。迟到通知按交易编号复核，无法归属的记录进入人工核对。历史补记保留原始账期和到期时间。[PayPal 订阅交易查询](https://developer.paypal.com/docs/api/subscriptions/v1/#subscriptions_transactions)

**验收。** 在隔离库覆盖漏过两期、通知倒序、重复通知和中途失败后重试。每笔真实收款恰有一条账单和一个对应账期，已到期积分不会变成当前可用余额。既有订单先生成逐笔差异清单，再处理经确认的差异。

**修复结果。** 复用现有付款记录保存补记进度，按已验证的固定月付计划，从订阅原始日期逐月读取缺失的已结束账期。每段核对交易身份、金额、币种和完整响应，在账户锁及版本核验下原子写入账单、原账期与权益；空段、失败段会再次查询。重复或分页不完整的交易证据不能入账。已确认的新收款与取消状态先落库，旧账查询失败不会撤销它们。完成通知对应的交易尚未入账时抛出异常，收件箱沿用现有重试机制。月末日期始终从原始订阅日期推算，不累积短月份偏移。本次无需新增数据库迁移。

**补充验证。** `PayPalMembershipsTest` 从 16 项增至 23 项，覆盖三期积压、通知倒序及重复、重启后续查、旧账查询中断、月末及查询边界、金额与币种不符、重复及分页证据、并发版本变化、退款保留。支付和会员相关 Maven `verify` 共 219 项：218 项通过，1 项 `MembershipReadOnlyGrantsMySqlTest` 因未配置隔离 MySQL 跳过，失败和错误均为零。模拟渠道与隔离 H2 确认历史补记不会恢复已过期积分。

## 后端 JAR 携带命中严重和高危通告的运行依赖

对本次生成的 JAR 内 164 个第三方库按实际字节识别 Maven 坐标，再按确切版本查询 OSV。3 个库共命中 17 条通告，其中 2 条严重、6 条高危、8 条中危、1 条低危。两条严重通告均来自 Bouncy Castle，分别涉及特定加密模式与证书名称约束。已确认相关库进入制品，业务请求能否触发这两个路径尚待验证。[加密模式通告](https://github.com/advisories/GHSA-574f-3g2m-x479) · [证书约束通告](https://github.com/advisories/GHSA-9pwp-9qqc-pr26)

| 随包版本 | 项目中的用途 | 修复方案与验收 |
| --- | --- | --- |
| Bouncy Castle `bcprov-jdk18on 1.79` | 阿里云 SDK 的 `aliyun-java-sdk-core` 和 `openapiutil` 都声明了此依赖 | 优先通过兼容的 SDK 版本统一到 1.85 或后续已修复版。在隔离环境验证 OSS 签名上传下载、内容审核签名及证书校验。 |
| RabbitMQ Java 客户端 `5.30.0` | Spring AMQP 引入。启用 `qingfeng.events.rabbit.enabled` 时，任务和支付通知经过该队列 | 协同升级到兼容的 5.36.1 或后续已修复版，用本地消息代理验证收发、确认、重试和死信处理。 |
| OpenTelemetry API `1.57.0` | 服务端直接依赖，诊断扩展也按 1.57.0 编译 | 对齐服务端 API、诊断扩展的 SDK 与运行代理，验证 1.67.0 或后续已修复版的链路传播、指标和诊断开关。 |

表中三个目标版本对本次通告的 OSV 复查均为零。升级后须对新 JAR 重新识别构件并复扫，同时运行上述集成测试和后端全量验证。[基础设施依赖](../../Qingfeng_AI_Music/qf-infrastructure/pom.xml) · [服务端依赖](../../Qingfeng_AI_Music/qf-server/pom.xml) · [RabbitMQ 上游通告](https://github.com/advisories/GHSA-68mj-5wr7-6fgg) · [OpenTelemetry 1.67.0](https://github.com/open-telemetry/opentelemetry-java/releases/tag/v1.67.0)

### 修复结果（2026-12-04）

**版本落点。** `bcprov-jdk18on 1.85.2`、`amqp-client 5.37.1`、`opentelemetry-api/context/common 1.67.0`，运行代理同步到 `2.33.1`（该版本内置 SDK 1.67.0）。原建议的 `5.36.1` 在 Maven Central 不存在；`5.36.0` 仍命中 JSON-RPC 解析 DoS（GHSA-cqgh-8p3p-mx4m），因此取 `5.37.1`。

**实现。** 根 POM 固定 `bouncycastle.version`、覆盖 `rabbit-amqp-client.version` 并导入 OTel BOM；服务端移除硬编码的 1.57.0；诊断扩展改用 `ExplicitBucketHistogramOptions`（`recordMinMax=false`，与旧行为一致）；代理下载脚本、隔离启动脚本、`agent.properties` 与可观测文档同步到 2.33.1 及新 SHA-256。

**可达性核对。** JAR 只含 `bcprov-jdk18on`，不含 `bcpkix`/`bcutil`；项目代码无 BC 引用，实际调用点仅为阿里云 `HmacSM3Signer`（`HMac`+`SM3Digest`+`KeyParameter`）和 `openapiutil.Client`（`BouncyCastleProvider`+SM3）。证书名称约束通告走 PKIX 路径，本站未使用，判定不可达。

**验证。**

- 全量 `mvn clean verify`：2707 项通过、119 项按环境跳过、0 失败（合并最新 `main` 后复跑）。排除 11 个 `*MySql*`（本机无专用 MySQL 8 实例）和 3 个已在基线提交复现同样失败的环境用例（`OperationsWorkflowHttpTest`、`RabbitRoleIntegrationTest`、`RabbitApiRoleIntegrationTest`）。
- 新增 `BouncyCastleSm3Test`：SM3 标准向量与阿里云 HMAC-SM3 签名 2/2 通过；`StorageBoundaryTest` 的 OSS 签名与 Range 请求随全量通过。
- 真实 RabbitMQ 4.4.1（本机 15673）：`RabbitTaskIntegrationTest` 2/2；新增 `RabbitDeadLetterIntegrationTest` 1/1，验证 nack 后进入死信队列、正文与路由键保留。
- 代理 2.33.1 通过 `-javaagent` 加载诊断扩展成功（debug 日志确认 extension jar 已加载），探针 span 正常生成。
- 新 JAR 复扫：167 个构件、0 条通告（升级前 3 个库共 17 条）。扫描脚本为 `scripts/scan-jar-dependencies.py`。

**未执行。** OTel 隔离链路（Collector / Data Prepper / OpenSearch）未运行，本机无 Docker；11 个 MySQL 专项用例未运行；未部署、未修改线上配置。另需注意：SDK 1.67 起未注册 SpanProcessor 时 Tracer 退化为 no-op，生产代理始终带 processor，但若显式设置 `otel.traces.exporter=none`，诊断将不再记录。

### 扫描器复核与修复

原脚本只识别 JAR 内的 `pom.properties`，在旧制品上漏识别 74 个构件；同时直接使用只含通告编号的 OSV 批量结果，已知告警全部显示 `UNKNOWN`，退出码仍为 0。现在通过 Maven 缓存中完全相同的 SHA-256 字节补全缺失坐标，兼容 Spring Boot 嵌套的 jarmode 工具；随后读取通告详情及完整分页。严重或高危返回 1，构件未识别或严重性未知返回 2，查询失败也不能通过。

7 项新增回归通过。对旧 JAR 的实测结果为 167 个构件全部识别、3 个库命中 17 条通告（严重 2、高危 6、中危 8、低危 1），退出码 1。对本次构建 JAR 的实测结果为 167 个构件全部识别、0 条通告，退出码 0。自定义 Maven 缓存通过 `--maven-repository` 指定。[扫描器回归](../../scripts/test_scan_jar_dependencies.py)

## 日常发布候选可能带入未推送的提交

**影响。** 发布器合并本地和远端 `main` 来计算候选，正式模式在验证后还会推送主分支。本次只读计算返回 `e8a780770`，项目约定应选中此次拉取的 `692eaaedd`。另一个来源差异在于服务端发布脚本取自运行器工作树，与候选代码可能不同。[项目上线约定](../../AGENTS.md) · [发布候选与打包流程](../../scripts/daily-release.py)

**修复方案。** 拉取后立即记录远端 SHA，从该 SHA 提取源码和服务端脚本，使用同一份制品完成测试、校验和发布。移除发布器内合并及推送开发分支的职责，保留部署前对远端版本的复核。

**验收。** 用临时 Git 仓库覆盖本地领先、本地落后、双方分叉和验证期间远端前移。前三种情况下候选都等于拉取时的远端 SHA，开发分支保持原状。最后一种情况下停止切换并要求重新验证新候选。

**修复结果。** 候选固定与同源打包修复已在本地 `main`。补充复核发现构建期间远端前移仍会先上传，之后停止部署但留下发布锁。本次在锁内增加上传前复核，并将上传及上传后复核作为部署启动前的准备阶段；该阶段异常会按持有者身份释放锁。远端部署命令一旦尝试启动，结果不明时仍保留锁。完整发布流程与互斥锁共 13 项回归通过，包含构建期间前移、上传期间前移、上传失败、部署结果不明和双客户端争锁。

## 生产发布校验依赖 Python 断言

**影响。** 服务端发布脚本有 27 处 `assert`，涉及制品摘要、迁移历史、恢复库身份和切换前的当前版本。Python 优化模式会移除这些断言。例如，恢复证明中的 `migrationHistoryMatches` 写为真，依赖此前的断言实际执行。该风险取决于启动解释器的配置。[服务端发布脚本](../../scripts/daily-server-release.py) · [Python 断言语义](https://docs.python.org/3.11/reference/simple_stmts.html#the-assert-statement)

**修复方案与验收。** 将这些检查改为条件不符即抛出带检查名称的异常，恢复证明只在全部比对成功后写入。用临时目录和模拟进程测试摘要、恢复历史或基线不符，在普通和优化模式下均须退出失败，且不能切换版本或重启服务。

**修复结果。** 原工作区的发布校验修复、18 项回归和协作记录已提交到本地 `main`（`4888fe8be`）。27 处断言均改为显式命名检查。独立核验普通、`-O`、`-OO` 三种模式各 18 项通过，本次脚本全套 144 项回归全部通过。

## 用户端开发工具链的 7 项告警已修复

审计起点的用户端锁文件有 1 项严重、3 项高危和 3 项中危告警。严重项 `cross-spawn 7.0.6` 由 Capacitor CLI 间接引入，通告涉及 Windows 子进程参数。[cross-spawn 安全通告](https://github.com/advisories/GHSA-ghv9-86vm-4v8m)

**修复与复查。** 锁文件更新了 `cross-spawn 7.1.2`、`tar 8.1.2`、`glob 14.0.7`、`minimatch 11.0.10` 和 `ws 8.23.1`。Capacitor CLI 8.6.0 仍声明依赖 `tar 7`，因此仅为 CLI 指定 `tar 8`。新锁文件的全依赖和生产依赖 npm 审计均为 0，147 条生产依赖记录与修复前一致。[用户端依赖声明](../../Qingfeng_AI_Music_VUE/package.json) · [用户端锁文件](../../Qingfeng_AI_Music_VUE/package-lock.json)

**验证。** 用户端 1,728 项测试全部通过，包括新增的真实 CLI 建立 Android 工程、解包模板和同步网页的回归。在 macOS 完成 Web 和原生资源构建、Android 工程同步及 iOS 资源复制。Windows x64 通过按目标平台安装锁文件的检查，仍缺 Windows 主机上的同步验证。iOS 完整同步受本机 CocoaPods 和 Xcode 工具链限制。[原生模板回归](../../Qingfeng_AI_Music_VUE/tests/capacitor-templates.test.ts)

## 已修复的小问题

- 两端锁文件共有 327 个包地址固定到另一镜像，npm 12 默认策略会拒绝安装。现使用规范注册表地址，可沿用安装环境配置的镜像。单独将 `terser` 从 5.51.2 升至修复源映射问题的 5.51.3。其余包的版本及完整性摘要均已逐项比对。[npm 注册表策略](https://docs.npmjs.com/cli/v12/using-npm/config/#allow-remote) · [Terser 修复通告](https://github.com/advisories/GHSA-6jpm-p5cq-9q44)
- 歌曲结果页、服务端提示和管理端资金复核改用涵盖月付及年付的会员文案。原账单金额按整个账期展示。
- 迁移回归改为核对已登记的完整文件集合，覆盖当前 V1 至 V82。积分包用例分开验证 PayPal 在 V70 的条件和 Stripe 在 V81 的请求记录前置条件。并发额度用例按配置的业务时区核对落库日期。
- 音频用例覆盖启用 CDN、关闭游客片段的测试配置，验证有效分享返回签名地址、撤销后入口返回 404。模型取消测试让本地模拟服务持续观察连接关闭，避免一次写入被套接字缓冲区接纳时误报。

## 本地验证

| 范围 | 结果 |
| --- | --- |
| 用户端 | npm 12 可从锁文件完成安装。180 个测试文件、1,727 项测试全部通过。Web 与原生端的前端资源构建通过。 |
| 管理端 | 22 项测试全部通过，生产构建通过。 |
| 后端 | Maven 全模块 `clean verify` 成功。共 3,232 项，2,915 项通过，317 项按环境条件跳过，失败和错误均为零。数据库验证使用本地 H2 和隔离的 MySQL 8.0.46 实例。 |
| 仓库脚本与制品 | 102 项 Python 回归通过。制品嵌入的源码提交为 `31de123f9`，JAR 中的 V1 至 V82 迁移与模块迁移匹配源码，静态资源匹配本次前端构建。 |

PayPal 实验使用模拟渠道和隔离账本。线上账单、线上运行配置和已部署制品未纳入本次核验。
