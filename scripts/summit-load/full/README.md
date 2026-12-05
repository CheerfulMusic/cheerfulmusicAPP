# Windows 完整场景运行说明

该编排来自脱敏交接 ZIP。仓库保留驱动、模拟服务、浏览器首播采集、Redis 探针、离线评分和编译及初始化源码。历史与当前源码摘要分别见 `SOURCE-PROVENANCE.json` 和 `SOURCE-PINS.json`。

## 依赖

| 组件 | 要求 |
| --- | --- |
| Windows | PowerShell、CurrentUser DPAPI、Win32 Job Object、NTFS 私有 ACL、WSL2。完整编排在 Windows 执行。 |
| Python | 原环境 Python 3.12。PyMySQL 1.2.0、cryptography 50.0.2、Playwright 1.64.1、crcmod 1.7 见 [requirements.txt](requirements.txt)。 |
| Chromium | 使用已核对的本机可执行文件及独立 SHA-256。另记录浏览器构建、实际解析的依赖和 wheel 摘要。 |
| Java | JDK 17 的 `java`、`javac`、`keytool`。使用发布 JAR 的 BOOT-INF 依赖，初始化源码还使用该提交后端所选 JUnit API。 |
| 数据库 | MySQL 8.0.46，回环监听，Flyway V78，三个受限角色访问同一专用执行库。 |
| Redis | 独立 Alpine 3.23.8 x86_64 WSL 注册、Redis 8.2.11 TLS/ACL、cgroup v2。根文件系统和源码 pins 见 `redis/rootfs/SOURCE-PINS.json`。 |

在实际 D 盘工作树使用仓库源码，另选同盘固定工作根目录保存 `input-claims`、`runs`、`capacity-runs`、依赖缓存和 WSL 资料。核对映射与 ACL，运行至少需要 2 GiB 可用内存和 1 GiB 空闲盘。WSL 导入与启动分别检查更高的安全余量。真实生产、支付、邮件和付费生成使用另外批准的场景。

## 准备新批次

所有输入引用采用 `{"path":"<绝对路径>","sha256":"<独立核对的 64 位小写十六进制>"}`。在程序外核对实际文件和摘要。

1. **制品。** 确认候选提交与 JAR 的实际 SHA-256。使用下方编译入口，从 JAR 解包依赖并分别编译媒体适配器、AUTH11 和增强 13，输出新 `COMPILE-RECEIPT.json`。编译与运行均使用相同候选制品。
2. **MySQL。** 记录新库、真实实例 UUID、回环端口及目录，取得空库创建回执。使用 `bootstrap-reference/FreshV78Bootstrap.java`，位置参数依次为 descriptor、descriptor SHA-256、JAR、JAR SHA-256 和隔离工作根，最后可加 `--execute`。入口会先验零表、预先创建一次性意图，再执行 V78 激活。保留空库、激活、真实 grants 和表可见性回执。使用 `bootstrap-reference/SummitPopulationInitializer.java` 的计划核对参数后生成新合成会话。需提供经审核的角色最小授权和本轮真实元数据回执。保持 5,000 个会话，其中 3,300 正式、200 预热。三个 DPAPI 条目的 `kind` 分别为 `execution-api`、`execution-api-b`、`execution-worker`，各自具有新机器 CurrentUser 保护的 `passwordDpapi`。会话和角色私配仅存隔离环境。
3. **Redis。** 用 `redis/rootfs/prepare_rootfs.py --prepare-local-rootfs`，传入 `--work-root`、新的 `--run-id`、`--rootfs` 和 `--redis-source`。owner 形如 `r` 加 12 位小写十六进制。用 `redis/import_probe.py --run-dir … --owner … --prepared-sha256 …` 检查计划，显式加 `--execute-import-probe` 才导入独立 WSL。完成 cgroup 委派能力审查后，在该 WSL 受控构建 Redis，放置仓库的增强 fixture 和委派守卫。记录 rootfs、已注册的实际 GUID、已构建 Redis server/client 和 nsenter 的独立摘要。执行时每批重新验证增强 13 组。代理及合成证书属于应用层证明，真实出网隔离由专用环境独立核对。
4. **烟测。** 为单笔合成烟测准备它自己的 run ID、population 及数据库，设外层 `smokeOnly: true`。正式批次用另外的新数据。已用的 population、初始化证据和 claims 留在原处。

```powershell
& $Python -B .\runtime\prepare_artifact.py --jar $Jar --jar-sha256 $JarSha256 --commit $Commit --source-pins-sha256 $SourcePinsSha256 --java-bin $JavaBin --output $NewCompileDirectory
```

### Redis 描述 `qf-owned-redis-fixture-v2`

| 字段 | 本轮绑定 |
| --- | --- |
| `runId`、`runDir` | 新 Redis owner 和与 owner 同名的目录 |
| `preparedRootfsSha256`、`registrationGuid` | 实际 `prepared-rootfs.tar` 及当前独立 WSL 的注册 GUID |
| `serverSha256`、`clientSha256`、`nsenterSha256` | 专用 WSL 内实际 Redis 与 nsenter 制品 |

### 栈清单 `qf-summit-stack-v2`

| 字段 | 本轮绑定 |
| --- | --- |
| `format`、`runId`、`profileId` | `qf-summit-stack-v2`、新 ID、`application-capacity-ceiling-v1` |
| `candidate` | `commit` 和独立核验的 `jar` 引用 |
| `workRoot`、`javaBin` | 工作根目录及 JDK bin 绝对路径 |
| `sourcePins`、`compileReceipt` | 仓库源文件清单和新编译回执的引用 |
| `rolePorts` | `API-A`、`API-B`、`Worker-B` 三个高位回环端口 |
| `fixturePorts`、`redisPort` | `musicProxy`、`musicTls`、`textTls`、`textProxy`、`oss`、`cdn`、`negativeTls` 和 Redis TLS 端口。端口互异 |
| `databaseReceipt` | `qf-summit-stack-database-v1`。绑定真实实例、V78、三角色、127 张表、17 条触发器。`bootstrap` 包含 `descriptor`、`created`、`activated`、`grants`、`visibility` 的独立引用 |
| `initializationReceipt` | `qf-summit-load-initialization-v1`，含会话及订单规模、合成资金和人口摘要 |
| `supplierContract`、`maximumSeconds` | 模拟供应商契约引用及 1,800–3,300 秒上限。固定场景采用创建 250 ms、查询 50 ms、作曲 1,000 ms、音频 120 ms、轮询 15 秒 |

外层容量输入的 `format` 为 `qf-summit-capacity-launch-v2`，包含 `stackManifest`、`population`、`chromium`、`redisFixture` 四个引用和 `readRps`，例如 530。可选 `smokeOnly` 默认为 false。

```powershell
.\runtime\launch_capacity.ps1 -Python $Python -Spec $CapacityInput -SpecSha256 $CapacityInputSha256
.\runtime\launch_capacity.ps1 -Python $Python -Spec $CapacityInput -SpecSha256 $CapacityInputSha256 -ActorPath $PrivateActorFile -Execute
```

默认只核对新版清单结构与源码 pins 并打印计划。可另用 `python -B runtime/stack_runner.py --manifest … --manifest-sha256 …` 核对完整制品和回执。正式执行时重新检查监听器、实际 JAR、库 UUID、配额和一次性 claims。结果未知的 POST 保留原请求键与记录，按原键核对结果。

## 计分和退出

保留本轮固定窗口、计划与实际开始时间、预热、请求日志与至少 480 秒尾随。归档 `B-DESCRIPTOR.json`、`orders.csv`、`plays.csv`、`reads.csv`、私有请求日志以及进程和 WSL 回收回执。只结束本轮进程或已经重新核对身份的 WSL。

媒体适配器、浏览器和 TLS 对照使用清单中同一组本轮回环端口。新 `plays.csv` 记录浏览器实际收到的音频内容类型，可直接用于 `scripts/check-summit-playback.py --require-admission`。评分前按 `cohort` 取正式订单与首播行，输入本轮第一窗起点和 480 秒尾随结束时间。

```powershell
& $Python -B .\scoring\score_capacity.py --input $PrivateOutput --output $NewScore --require-read-rate
```

评分按实际开始归窗，任一 300 秒窗口少于 150,000 次成功时严格选项返回非零。账本与供应商、首播证据独立逐单核对。锁指标使用本轮起止快照差值。现有 Windows 完整场景压测历史结果继续保留。仓库只提交脱敏工具、依赖及摘要。

本次在 macOS 验证语法、无服务计划、依赖导入、Java 编译和离线评分。Windows/WSL 上的新完整生成场景仍待独立运行验收。
