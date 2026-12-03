# 峰会创作的账号、进程与验收

本次候选新增 V67 模型调用记录（校验和 453297063），SQL 内容保持不变；原候选 V65 编号已由文字审核使用，V66 用于峰会奖励，因此模型调用记录顺延至 V67。持久队列沿用 V59。当前迁移链依次为 V60 定稿（校验和 318142657）、V61 图片审核（581648522）、V62 峰会签到（-781792966）、V63 创作报价（1006055991）、V64 歌词回退候选（-1145691598）、V65 文字审核和 V66 峰会奖励。V63 会沿用旧表字段的排序规则。曾以 V62 登记报价的实验库保留作历史复现。验收新版本须在独立恢复库运行原始迁移，并补齐目标环境已单独发布的音频备注表 db/optional/audio_version_annotations.sql。2026 年 11 月 29 日复验时，缺少该表会使新建一键创作在读取关联任务时返回 500。主库变更走单独发布授权；部署前须重新核对目标库迁移历史，不能把代码合并视为数据库已迁移。参见[迁移核对与回滚说明](releases/2026-11-29-observability.md)。

## 配置四个账号

峰会作曲只使用 KIE。四个账号分摊账号级额度，共用 KIE 平台的可用性。整个平台降级时，已受理的一键创作显示排队状态，按剩余创作时限恢复。已可能受理的调用留在原账号核对回执，运营按待核对数量和最老任务年龄通知用户。歌词供应商只承担文本步骤。

使用 [创作配置示例](../Qingfeng_AI_Music/deploy/summit-creation.properties.example) 作为外部属性。保留原 `qingfeng.providers.kie.api-key` 或 `KIE_API_KEY` 以及原账号限流 scope。三个新账号注册后，在所有创作 API 和 Worker 的私有配置中提供 `KIE_MUSIC_B_API_KEY`、`KIE_MUSIC_C_API_KEY`、`KIE_MUSIC_D_API_KEY`。验证各自的账户、活动余额、在途额度和查询预算后，再将 `KIE_MUSIC_EXTRA_ACCOUNTS` 设为 `b,c,d`。空列表继续使用历史主账号。缺失凭据、重复凭据、重复别名会使多账号初始化失败。同一账户的多把不同密钥需要通过供应商账号后台识别。

将四把密钥注入终端环境后，在仓库根目录运行 `python scripts/check-summit-kie.py`，可逐号查询余额。活动日预算确定后使用 `--min-credits-per-account` 核查每个账号的最低余额。工具返回缺失、重复、余额不足和供应商响应状态。四个账号的独立身份、共享限额和在途上限需在账号后台核实。[KIE 余额接口](https://docs.kie.ai/common-api/get-account-credits)

服务按本地任务 ID 为新单选账号，事务把账号写入已有 `generation_task.provider`。历史队列名 `kie-suno` 属于原账号。新增账号有独立队列，例如 `kie-suno:b`。所有角色使用相同的别名、顺序、在途总数和主账号 scope。新账号可以在末尾追加。别名永久对应同一供应商账户。轮换同一账户的密钥时保留别名，以便之后修复音频或编辑旧歌。

按账号在 MySQL 协调提交和查询，相同账号的普通生成、片段编辑和时间轴按请求类型共用相应速率预算。音乐与唱法调整合算同一账号在途数。回执超时、5xx、发送后断线保留为待核对。明确未受理的临时故障可在多账号模式退回原队列，保留任务和原扣费。账号冷却写入共享锁表，其他实例可见。将某个 `ACCEPT_NEW` 设为 `false` 可停止为该账号分配新歌，已有歌仍可查单、归档或恢复。不要删除历史账号的读凭据。

## 进程职责

所有角色使用相同的已校验数据源和共享 OSS。API 只接纳峰会写词、作曲请求，后台采用已存在的 V59 持久队列。启用原有 `qingfeng.lyrics.enabled`、`qingfeng.generation.enabled` 和对应业务凭据。普通 API 和各 Worker 分开运行。外部属性的优先级须高于环境中旧的本机执行和调度开关。

| 角色 | 关键配置 | 初始用途 |
| --- | --- | --- |
| API | 空 `SUMMIT_AI_WORKER_LANES`，各创作 Worker 开关关闭，`qingfeng.scheduling.enabled=false` | 持久接单、作者鉴权和读进度。关闭本机 Quick 直跑。峰会以外的同步 AI 工具入口需另外分流。 |
| 一键编排、写词 | `SUMMIT_QUICK_WORKER=true`，`SUMMIT_AI_WORKER_LANES=lyrics` | 每实例 40 个写词位置，4 个实例共 160。Quick 入队即释放工位，再按原写词键恢复。 |
| 音乐提交、查单 | `SUMMIT_MUSIC_WORKER=true`，每实例 `SUMMIT_SUBMIT_THREADS=4`、`SUMMIT_QUERY_THREADS=8`、归档为 0 | 多实例分摊查单；每个阶段允许独立缩到 0。 |
| 音频归档 | `SUMMIT_MUSIC_WORKER=true`，仅设置 `SUMMIT_ARCHIVE_THREADS` | 每实例支持 1–64 个归档位置。跨进程按任务、候选和精确 URL 恢复授权。作者可在第一条音频入库后试听。 |
| Outbox 发布 | `qingfeng.scheduling.enabled=true`、`qingfeng.events.dispatcher-enabled=true`、`qingfeng.events.rabbit.enabled=true` | 从 MySQL 领取已提交事件，收到 RabbitMQ 路由确认后登记送达。仅发布的进程关闭业务 Worker 与 Rabbit 消费者，用回环地址监听。 |
| 自动封面 | 保留 `qingfeng.cover.automatic.enabled=true`，仅封面角色设 `SUMMIT_COVER_WORKER=true` | 使用现有 Seedream，控每分钟提交和每天支出。达到每日上限可延后到下一 UTC 日。已送达结果不明时保留核对。 |

专用 Worker 仅监听内网或回环端口，沿用现有生产入口单独运行支付、助手、头像、MV 和歌词时间轴等后台任务。启用 `qingfeng.events.workflow-queues-enabled` 后，写词、编排、作曲提交、查单和归档都在业务事务中写入 Outbox。API 关闭 Spring 调度时，至少一个健康实例须同时开启上表的三个发布设置。各 Worker 消费自己启用的阶段，数据库到期扫描负责补领。MySQL 保存资金账本和最终状态。保留原通用 Outbox 的消费角色。

歌词执行额度和等待额度各自最多为 1000。峰会示例为 160 个执行位置和 1000 个等待位置。达到总数 1160 后，后续一键创作保留在编排队列。API 和 Worker 都在启动时验证各通道容量，超过支持范围的配置会阻止进程启动。

## 真实额度与上线判据

- 1000 个创作者在 300 秒发起一次，对应平均 200 单/分。四个独立 KIE 账号各 20 次新建/10 秒名义合计 480 次/分，示例以 18 次/10 秒留余量，约 432 次/分。两条返回候选仍是一次普通创建。35 秒写词和 120 秒作曲的假设分别需要约 117 和 400 个在途。调整 `SUMMIT_MUSIC_ADMISSION=1000`、`SUMMIT_MUSIC_INFLIGHT=400` 前，先核四号各自可持续的在途数。400 个位置、平均 120 秒时，满载产能正好 200 单/分。若需保留 20% 空间，同样时长需要 500 个位置，或把 400 个位置的平均占用压到 96 秒以内。400 个运行任务每 20 秒查一次平均约 20 次/秒，另给编辑、时间轴和重查留量。一个账号停止接新后，实际供给按剩余在途和时长重算。[KIE 官方限制](https://docs.kie.ai/getting-started)
- GPT 采用项目提供的 100 万 TPM、5000 RPM、135 万 TPD。活动日 1000 首全走 GPT 时，按全天额度折合每首最多 1350 token，其他业务还会占用余量。写词含初稿和复核。Gemini 备用使用 `gemini-3.8-flash`，独立记录分钟和日用量。取得真实项目 RPM、TPM、RPD、费用额度及 `GEMINI_API_KEY` 后才开启 `SUMMIT_GEMINI_ENABLED`。同项目多 key 共用额度。程序保守计入输入和输出 token。外部调用结果未知或已取得待复核初稿时，保留原请求，避免切换后重复消费。[Gemini 模型](https://ai.google.dev/gemini-api/docs/models/gemini-3.8-flash) · [项目限额](https://ai.google.dev/gemini-api/docs/rate-limits)
- 封面 500 IPM 是供应商预算，示例给自动封面留 400 IPM。若每个活动作品都承诺独立封面，需另行确定活动日上限及其他共用账号流量。11 月 28 日深圳七天样本中，83 次成功归档共占用 3616.04 秒，3 次重试共占用 179.87 秒，折合每个成功任务 45.73 个归档线程秒。按该耗时和 80% 占用率推算，200 单/分约需 191 个位置。若采用 4×12 个位置，同一目标要求每单平均占用降至 11.52 秒以内。两者都需在带宽、OSS 和连接池预算下验证。需要分别测首条可播放、全部候选归档、纽约公网首播。
- 单独记录 5000 在线背景下的首次注册、API P95/P99、持久接单延迟、按队列和账号的最老待办、未知回执、实际模型 token、首条与全部音频耗时、重扣和退款差额。跨区真实供给和全部端到端提前量需要真实账号和经授权预算验收。活动最后一分钟发起的歌可自然跨过五分钟窗口。
- 旧 Worker 只认识原队列。先升级可排空所有队列的 Worker，再允许 API 分配新别名。回退时先把额外账号设为只排空，然后切换新入口；保留兼容 Worker、原密钥和共享队列直至已受理任务终结。历史歌曲时间轴、局部编辑与修复仍需原账号，以兼容版本承接这些入口。回滚不清理账本或已受理任务。

## 本地真实 MySQL 验证

`SummitSchedulingMySqlTest` 只连接回环 57xxx 端口的指定空库，并校验服务器 UUID。使用同版 MySQL 8.0.46，执行对应 Git 版本自带的 Flyway 迁移；不启动供应商，不向生产库写入夹具。Maven 只选此专项以遵守本轮禁用 Mock 的要求。覆盖重复接单、多个 Worker 竞争、未知回执围栏、明确拒绝后的延后、账号速率、每日文本限额及音频地址授权。请在新建的隔离空库中设置 `qf.summit.mysql-port`、`qf.summit.mysql-schema` 与 `qf.summit.mysql-uuid`，再执行 `mvn -Dtest=SummitSchedulingMySqlTest -Dsurefire.failIfNoSpecifiedTests=false verify`。

## 音频归档

归档进程按任务租约领取 `SAVING` 状态的任务。领取和写入本次 `ARCHIVE` 尝试处于同一事务。Worker 中断后，下一个领取者标记前次尝试为 `UNKNOWN / WORKER_INTERRUPTED`，再核对已登记候选的长度和 SHA-256。任务完成或重试与本次尝试的结算在同一事务内提交。已登记的候选按 `(generation_task_id, candidate_key)` 复用，容量按实际落盘字节随资产登记一次提交。数据库提交结果不明时保留可能已引用的私有文件供恢复。

`SUMMIT_ARCHIVE_PREFETCH_WORKERS` 默认为 0。在归档 Worker 上设为 1 至 16 可在保存主候选时提前下载第二个候选。每个预读占用最多 20 MiB 临时空间。池满时回到顺序下载。暂存目录使用 `qingfeng.media.staging-directory`。候选按原顺序登记，每个成品保留完整性校验。扩容时同时查看最老待归档任务的年龄、成功归档速率、源站下载、OSS 上传与完整性回读的带宽，以及暂存磁盘余量。在同规格 Worker 上做对照后再扩大启用范围。回退时可把预读设为 0，并让原 Worker 退出或交还租约。

2026 年 11 月 29 日已按授权收紧音频源站，核对了单域名私有 OSS 回源和 600 秒 CDN 签名链接。活动验收时，用自有作品分别覆盖作者播放、匿名源站、CDN 冷缓存及公开作品首播。

首次归档直接下载整文件。为中断重试配置 SUMMIT_ARCHIVE_RANGE_BYTES 后，Worker 在源站支持强 ETag 时分段复读，并核对每段的字节位置、总长和 ETag。SUMMIT_ARCHIVE_OSS_PART_BYTES 可在归档节点单独启用私有分片上传。两项参数设为 0 可退回整文件路径。封面达到分钟或日预算时分批延后尚未提交的记录，已经取得图片地址的作品仍可归档。

## 峰会容量配置与实测

四个账号均已核实后，在基础创作配置之后加载[峰会容量配置](../Qingfeng_AI_Music/deploy/summit-throughput.properties.example)。该配置固定使用原账号和 b、c、d，把音乐准入调到 1000，并要求显式提供 `SUMMIT_VERIFIED_MUSIC_INFLIGHT`。四个账号须分别承受分配给自己的份额。按历史归档耗时 45.73 秒估算，4 个专用归档进程各 48 个位置共 192 个，200 单/分钟时占用率约 79%。若按单实例中断规划，4×64 减去一个实例仍有 192 个位置。该算式假设 OSS 连接、供应商下载、CPU、暂存空间和带宽能随并行度供给。活动验证应使用实际歌曲长度、线上归档格式及两条候选的字节数。

MySQL 归档领取使用已有 `idx_task_scan` 按到期时间跳过被锁住的任务，同一事务写入租约和归档尝试。峰会配置启用 `SUMMIT_ARCHIVE_VERIFY_UPLOAD_CRC`。Worker 对实际上传字节计算 SHA-256 和 CRC64，随后用 OSS HEAD 核对对象长度、类型、元数据与服务端 CRC64。缺少证明、重复登记复用其他对象、历史音频、恢复与修复走整文件 SHA-256。设为 `false` 可恢复完整回读。观察日志里的 `VERIFY_UPLOAD` 与 `VERIFY_READBACK` 即可区分。[OSS 数据校验](https://www.alibabacloud.com/help/en/oss/user-guide/data-verification/)

**现场播放计数。** 固定预热结束时间，在 5000 会话背景下连续观测三个五分钟窗口，从最后一个窗口结束再观察至少八分钟。所有客户端使用有时区且同步的时钟。只导出该轮订单和预热订单。纽约客户端在作者授权音频返回有效字节且播放器实际开始播放时记录时间。

- `orders.csv` 每次创作确认一行，字段为 `request_id,creator_id,submitted_at,accepted_at,order_id`。请求键稳定，时间从原始提交算起。未拿到回执也保留，最后两列留空。
- `plays.csv` 字段为 `order_id,creator_id,played_at,http_status,content_type,bytes_received`。同一订单多条音轨、重播或网络重试只计第一次成功播放。两个文件都只需匿名标识和测量值。
- 运行 `python scripts/check-summit-playback.py --orders orders.csv --plays plays.csv --start <预先选定的带时区时间> --observed-through <观测结束时间> --require-admission`。每个五分钟窗口至少 1000 位不同创作者取得回执，提交到回执的 P95 ≤ 1 秒、P99 ≤ 2 秒，所有受测请求都要有回执。缺失的回执保留在分母，报告显示每窗缺失数。
- 每窗还需至少 1000 位不同创作者的订单首次可播。按提交窗口计算到首播的 P95 ≤ 300 秒、P99 ≤ 480 秒。结果分别列出接单和播放是否达标。指定 `--require-admission` 时，退出码 0 表示三窗两项均达标；省略时沿用原有首播退出规则。退出码 1 表示指标未达到，2 表示输入无效。登录、真实供应商回执及账本核对另留证据。

## 活动写词和封面 Worker

基础配置之后加载 `Qingfeng_AI_Music/deploy/summit-model-workers.properties.example`，可以独立于 KIE 四账号配置使用。V67 新增五张表，积分继续用原账本结算。部署前在独立恢复库验证迁移与工作进程，生产切换另行审批。

两台服务器都可运行 API 和独立 Worker 进程。API 进程只接单和查询。写词 Worker 启用 `LYRICS` lane，初稿和复核分别由 `SUMMIT_LYRICS_DRAFT_THREADS`、`SUMMIT_LYRICS_REVIEW_THREADS` 配置。全体 Worker 共用主库和同一组账户额度，总执行数受 `SUMMIT_LYRICS_RUNNING` 限制。封面模型提交和归档分别用 `SUMMIT_COVER_THREADS`、`SUMMIT_COVER_ARCHIVE_THREADS` 配置，每个进程的各阶段可设 0–256 个位置，至少启用一个阶段。没有方舟凭据的纯归档进程只领取已取得现代纯画面结果的任务。旧版艺术字结果需要保留一个配置了视觉核对凭据的归档进程。集群模型在途数由 `SUMMIT_COVER_MAX_IN_FLIGHT` 控制。按单机故障后剩余的 HTTP 连接、CPU、内存、数据库占用和实测速率选择线程数。

每个完整新写词订单先预留两次请求及每日 token。初稿有独立分钟上限，给复核留出 RPM 和 TPM。Gemini 需要注入项目已启用的模型、RPM、TPM 和 RPD。按订单分流的百分比作用于长期分布。只有明确未获接收、且尚无成功或在途调用的订单可以换账号。初稿落库后固定原模型，复核进程复用已保存的回执。断线或租约交接时无法确认提交结果的订单进入人工对账。照片写词和修改已有歌词使用原有多模态或改写模型。启用 `qingfeng.ai.capacity.lyrics.separate-variants` 后，这两类订单使用独立的 `VARIANT` 线程池。每个写词进程通过 `SUMMIT_LYRICS_VARIANT_THREADS` 配置线程数，账号与初稿或复核共用时计入初稿分钟预算。新建、重放和个人在途限制共用原数据库记录。租约移交后，旧进程不能写版本或结算，已经发送且结果不明的请求留待核对。

封面的生成、修图及重试分别记入图片预算。可识别的供应商临时 429 会释放线程并遵守 Retry-After，已取得链接的封面继续归档。`SUMMIT_COVER_APPROVED_ATTEMPTS` 需覆盖活动全日批次、修图、重试及其他业务占用。按五分钟 1000 单安排，每分钟平均需完成 200 单，应分别记录已复核歌词和已归档封面，并核对同一批订单的完成时延与积压。

归档领取使用 MySQL 行租约和 `SKIP LOCKED`。下载与 OSS 上传使用自己的有界执行池。作品和归档候选共同决定私有对象名。进程在上传后退出时，接手者可凭相同的对象名继续登记，即使供应商图片地址已失效。对象登记和创建者存储字节在同一 MySQL 事务提交，重复处理同一回执只登记一次。用户已选封面时不会覆盖其选择。达到容量上限或数据库永久拒绝登记时，已落入存储的对象可按原候选定位并核对，核对前保留。

监控每 15 秒读取主库。`qingfeng.summit.provider.calls.last.minute` 按供应商、阶段、尝试状态统计。`qingfeng.summit.lyrics.finished.last.minute` 的 SUCCEEDED、`qingfeng.summit.covers.finished.last.minute` 的 COVER_DONE 对应已落库的成品。多个实例共享数据库时按标签取最大值。实际用量与差错从 `summit_lyric_call.actual_tokens`、`ai_capacity_model_usage` 和 `summit_cover_attempt` 核对。首次可播使用上文客户端口径。

回退前暂停入口接收新的活动订单，保留 V67 Worker 处理已领取的工作。单独关闭 `SUMMIT_LYRICS_ACCEPT_NEW` 会让新订单走常规路径。先升级所有读写队列的进程，再启用照片和改写分池。回退时先关闭 `separate-variants`，保留分阶段写词 Worker 直到活动的 `VARIANT` 行归零。待两阶段任务、封面重试及归档队列排空，导出 UNKNOWN 的工作 ID、尝试 ID 与供应商回执，再回退进程。成功或已确认失败的订单会清除模型回复正文，UNKNOWN 保留对账凭据。
