# 新用户注册灰度

经审批的变更窗口内，给两台 API 配置不同的只读策略账户。使用 `render-acl.py --new-registration` 纳入 `registration-read-a.password`、`registration-read-b.password` 和 `registration-operator.password`，三个不同凭据只通过私有渠道部署。读取账户只可读取固定策略键。写入账户仅供值班侧控制扩量，为签署过的私有 Redis TLS 端点提供 CA、客户端证书及私钥。现有状态账户继续使用原认证和分布式锁权限。

`scripts/singer-registration-rollout.py` 的子命令：

- `status` 读取状态、当前比例、修订号和名单数量。
- `set --expect <revision> --percent 0 --allowlist-file <private-file>` 开启验证名单。首个缺失策略使用 `--expect missing`。文件一行一个渠道归一化联系标识的 HMAC，权限为 0600。邮箱在产生 HMAC 前去除前后空白并转为小写，电话号码使用 E.164 表示，沿用 `LogtoAccountRouter.locatorHash` 的域分隔和密钥。通知测试者集中验证邮箱和 Google 前，核对 0% 已生效及当前名单数量。人工测试通过后，用最新修订号显式置为 5%，并按本次范围决定是否继续保留同一名单。
- `advance --expect <revision> --stats-file <private-file>` 按当前修订号和 A/B 实测数据计算下一步。按 5%→25%→50%→100% 推进，至少累计 20 次成功、覆盖 30 秒，且本观测窗内无待完成请求。发现任何归属拒绝立即暂停；发现至少 3 次供应商失败且占该观察窗请求的 10% 或以上也暂停。值班监控在 100% 后继续评估并可触发暂停。
- `pause` 立即停止所有新注册并替换修订号，以拒绝暂停前已经准备好的扩量操作。重新开放时从当前修订号与已确认名单显式恢复。

## 值班采集与扩量

1. 在私有控制目录执行 `umask 077`。将每次成功修改策略的命令输出保存为当前修订回执。首次置 5% 可执行 `singer-registration-rollout.py <Redis TLS 参数> set --expect <0%修订> --percent 5 > active.json`。回执包含 `revision` 和 `activatedAt`。
2. 使用已有 AWS Workbench 可执行文件和获准的美东配置名运行 `python3 scripts/singer-registration-rollout-watch.py --workbench <文件路径> --profile <配置名> --receipt active.json > metrics.json`。采集器并行读取两台现有 API 的 systemd 日志。每条事件需包含当前修订号和随机请求标识，采集器对齐两台机器的提交与结果后只输出汇总计数。两台节点的日志时钟应同步。监控期间保留现用认证 API 单元的结构化日志及 INFO 级事件。
3. 执行 `singer-registration-rollout.py <Redis TLS 参数> advance --expect <active.json的修订> --stats-file metrics.json > result.json`。结果为 `advance` 时，将新回执 `result.json` 替换为 `active.json` 后采集下一阶段。结果为 `hold` 时继续用现有 `active.json` 采集。结果为 `pause` 时停止扩量并核对已有用户登录路径。到达 100% 后继续用该修订监控，发现归属拒绝可直接停止新增注册。

观测窗结束时间距执行不得超过两分钟，窗长最多一小时。采集缺失、事件不完整、提交未结束或修订号冲突时禁止扩量。任意节点有确认的归属事件仍立即暂停。首次 0% 阶段只接受本次指定验证名单，`pause` 优先于名单。每次紧急暂停后使用最新修订号恢复有权开放的比例。

策略从共享 Redis 实时读取，单次写入后两台 API 无需重启。键缺失、Redis 超时或数据无效会拒绝新的注册。操作输出不包含名单标识和凭据。只读查询、紧急暂停与逐步扩量均须在获准的生产范围内执行。
