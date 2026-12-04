# KIE 与 ACE 维护窗口容量验收

真实满载须在另行批准的生产维护窗口执行。窗口复用经账户所有者确认的现有账户。待审批时，本机验收使用隔离 MySQL 和供应商替身，保留各轮实际峰值、排空记录和源码提交。

## 窗口前

1. 值班人与账单所有者一起确认 KIE 三个独立账单账户、ACE 一个 API 账户及其维护授权。为每路保存脱敏账户指纹、控制台的账户标识、配额截图、模型价格、测试前余额与 UTC 时间。对照每个在用 writer、API 与 worker 的实际账号和共享冷却库。KIE 同一账户的多把 key 共享限额，ACE 同账户多 key 共享余额和并发。保留真实业务容量的措施及变更窗口需获批准。[KIE 账户说明](https://docs.kie.ai/1973359m0)、[ACE 账户说明](https://acemusic.ai/api-docs/authentication/)
2. KIE V6 全曲公开价每次 12 服务商积分，约 USD 0.06。每轮 300 次、三轮共 900 次，预算估算 10,800 服务商积分、USD 54。ACE 候选使用 `acemusic1.0`，公开价 USD 0.12/首。若三轮各触发五项 ACE，另计 USD 1.80。运营批准实际总金额、复测留额及停止阈值，设置每把 KIE key 的小时、日和累计限额，核对 ACE 实际 API 余额、账户并发档位及自动充值。额外预热、重试、封面、歌词与时间轴单独计价。ACE 五并发的公开档位对应最高单笔 USD 1,000 充值，个别合同以账户控制台为准。无需为验收自动购额。[KIE 音乐价格](https://kie.ai/music-api)、[KIE key 限额](https://kie.ai/api-key)、[ACE 价格及档位](https://acemusic.ai/api-docs/pricing/)
3. 记录本轮提交 SHA、JAR 摘要、入口维护规则、调度角色、所有队列原配置、队列深度、钱款与作品基线。使用两站发布锁。按[入口维护说明](nginx/creation-pause.md)安排公开新创作入口，保留原已接任务、归档、支付回调与原编号查询。用受控验收入口和独立合成测试身份创建歌曲，只使用有权测试的歌词和素材。已有业务流量或后台工作未排空、供应商限制或小额预热无法观测，都停止新增测试。
4. 检查 `qingfeng.generation.kie-first-overflow-enabled`、`qingfeng.generation.kie-first-overflow-intake-enabled`、`qingfeng.generation.kie-max-in-flight-per-account=100`、`qingfeng.generation.ace-max-in-flight=5` 及三个实际 KIE 账户。启用公共待派队列的实例需使用持久音乐额度锁。核对进程 `qingfeng.generation.max-in-flight` 大于零、三路共用同一主写库、每账户单独速率标识、购得的 ACE 并发档。所有新建角色都须使用支持 Retry-After 的版本。KIE 默认每账户每 10 秒最多接收 20 次新建，本站通常平滑限制为 18 次，查询按本站 8 次/秒与账户规则中较低值执行。ACE 原任务默认约每五秒或更慢查询。[KIE 限制](https://docs.kie.ai/1973359m0)、[ACE 限制](https://acemusic.ai/api-docs/rate-limits/)

## 三轮与停止条件

每轮从小批开始，将同一轮的已批准任务逐步送入正常创建入口。每个请求使用独立请求 UUID，并绑定初次取得的账户及供应商编号。将小批预热计入当轮 300 个 KIE 请求。每路最多 100 个未完成任务。只有在数据库和服务商回执同时确认三路各 100 个已受理在途时，才允许同轮其余最多五个请求进入 ACE。某个账号冷却、认证失败或记录不明时，按全轮停止条件处理。真实任务较快完成时，在已批准次数内报告实际达到的峰值。

- 每秒记录各账号的新建速率、实际在途数、排队数、本轮累计发送和初次受理、状态码和响应内业务码、延时、归档数与实际费用。为每项保存脱敏的工作 ID、请求 ID、原供应商 ID 和最终账单项。观察正常访问、支付回调及既有作品读取。原始歌词、密钥和带签名的下载地址留在受控业务系统。
- 第一次 429、余额或授权不足、请求结果未知、账户外意外计费、预计下一单将越过硬预算、线上正常业务受影响或对账缺口出现时，立即停止这一轮全部新增，保存 UTC、HTTP 状态、业务码、`Retry-After` 及 ACE `error.retry_after_sec`。保留未知提交的原记录。已有编号的任务按各自账户许可继续查收，已得到文件的任务继续归档。每轮排空并完成对账后才进入下一轮。
- KIE 新建 429 和 ACE 新建 429 会暂停该账号继续接单。若查询自身返回 429，账户的新建和查询分别进入冷却。KIE 的 HTTP 200 也可能在 JSON 中报告 429。候选取响应声明和默认 60 秒中较长的等待时间。ACE 同时给出响应头和正文时取较长值。超过 30 天的等待转人工，自动建单不再重试。受理结果有歧义、从供应商得到 5xx 或网络断开时，按原编号和账单核查。禁止因某账号被限流而将原任务改派、换 key 或另外新建。

## 逐项核账与复原

在 KIE 日志按每个原 task ID 核对模型、消费 credits 和终态。在 ACE Developer Console 核对 API 余额及运行账户的账单，使用原任务详情的 `price_usd` 区分在途预留、成功实扣和失败归零。对照本地创建请求、供应商最终回执、实际归档 WAV/MP3、客户积分流水及账单起止余额。列出失败、未知和退款，不把预估金额记作实际费用。[KIE 任务消费日志](https://kie.ai/logs)、[ACE Developer Console](https://acemusic.ai/developer/)、[ACE 任务回执](https://acemusic.ai/api-docs/get-task/)、[ACE 扣收说明](https://acemusic.ai/api-docs/billing/)

记录每轮停止新增时刻、最后一个在途终态和剩余数。新受理数、各账号最终状态与逐单费用对平后，按变更前清单逐角色恢复额度、接单规则与维护入口，在两个源站验证健康、旧任务继续查询、已有作品和支付回调。使用运营面按[原回执人工复核](nginx/music-receipt-review.md)接管待查工单。确认供应商明确解除超长冷却后，值班 DBA 核对并仅解除该账户在 `generation_worker_lock` 中带 `rate-limit-manual` 的 `kie-health:<queue>` 或 `kie-health:reads:<queue>` 标志，保留其他账号、任务、账本和作品。按授权滚动加载相关 worker 的进程内状态。复原后检查新请求仅按批准配额恢复，并归档本轮收据。
