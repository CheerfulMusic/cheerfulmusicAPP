# 新用户注册灰度

经审批的变更窗口内，给两台 API 配置不同的只读策略账户。使用 `render-acl.py --new-registration` 纳入 `registration-read-a.password`、`registration-read-b.password` 和 `registration-operator.password`，三个不同凭据只通过私有渠道部署。读取账户只可读取固定策略键。写入账户仅供值班侧控制扩量，为签署过的私有 Redis TLS 端点提供 CA、客户端证书及私钥。现有状态账户继续使用原认证和分布式锁权限。

`scripts/singer-registration-rollout.py` 的子命令：

- `status` 读取状态、当前比例、修订号和名单数量。
- `set --expect <revision> --percent 0 --allowlist-file <private-file>` 开启验证名单。首个缺失策略使用 `--expect missing`。文件一行一个渠道归一化联系标识的 HMAC，权限为 0600。邮箱在产生 HMAC 前去除前后空白并转为小写，电话号码使用 E.164 表示，沿用 `LogtoAccountRouter.locatorHash` 的域分隔和密钥。人工测试通过后，用最新修订号显式置为 5%。
- `advance --expect <revision> --stats-file <private-file>` 按当前修订号和 A/B 实测数据计算下一步。按 5%→25%→50%→100% 推进，至少累计 20 次成功、覆盖 30 秒，且本观测窗内无待完成请求。发现任何归属拒绝立即暂停；发现至少 3 次供应商失败且占该观察窗请求的 10% 或以上也暂停。值班监控在 100% 后继续评估并可触发暂停。
- `pause` 立即停止所有新注册并替换修订号，以拒绝暂停前已经准备好的扩量操作。重新开放时从当前修订号与已确认名单显式恢复。

`advance` 的文件由值班程序从两节点实际事件采集，使用当前策略写入生效后的观测窗。提供 `revision`、Unix 秒整数 `since` 和 `until`，以及 `nodes.A`、`nodes.B`。两节点对象都必须包含非负整数 `attempts`、`successes`、`providerErrors`、`ownershipRejected`。观测窗结束时间距执行不得超过两分钟，窗长最多一小时。数据缺失或修订号不匹配时保留现有策略。确认没有迟到或跨修订号事件后才提交数据。

策略从共享 Redis 实时读取，单次写入后两台 API 无需重启。键缺失、Redis 超时或数据无效会拒绝新的注册。操作输出不包含名单标识和凭据。只读查询、紧急暂停与逐步扩量均须在获准的生产范围内执行。
