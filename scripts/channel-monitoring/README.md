# 外部渠道监控

运营后台「系统 → 外部渠道监控」按渠道显示额度、用量、余额、数据来源和核对时间。拥有员工管理权限的员工可查看。采集器独立运行，后台接口只读快照，因此浏览器刷新不会触发供应商请求。

| 渠道 | 模板数据 |
| --- | --- |
| KIE 主账号、B、C | 分账号积分查询、Prometheus 在途占用、手工登记并发与新建/查询额度 |
| Google、Logto、原生登录 | 应用 HTTP 请求和 429，Logto 租户额度手工维护。原生发码指标合计邮箱和手机 |
| GPT | 直连 OpenAI 项目 RPM/TPM、当天 UTC 已报告用量和费用、应用侧歌词调用 |
| Dola、Gemini、方舟、千问 | 已有应用指标按实际采集覆盖，项目额度由运营核对 |
| 邮箱 | 确认实际用 DirectMail 后查询日/月额度。其他邮件商先手工维护 |
| 短信 | 阿里云账号级国内验证码、国际总量的前日计费条数及成功回执量。英国专属额度独立登记 |
| Stripe、PayPal、Airwallex | 指定币种和商户的可用余额。Stripe 为辅币单位，PayPal/Airwallex 为主币单位 |
| 内容审核、OSS、CDN、ESA、YouTube、公众号、Redis、MySQL、ALB、RabbitMQ、Qdrant | 额度台账，可将已有的聚合 Prometheus 指标绑定为自动更新项 |

## 本地验证及配置

使用 Python 3.11+，无需额外 Python 依赖。先复制 `config.example.json` 到受管目录。模板账户、项目、区域、币种和 Prometheus 地址需按实际环境绑定。未启用的产品可以删行，未接 API 的额度可保留 `null`。手工值使用 `value` 与含时区的 ISO 8601 `observedAt`。例如写入每天 1000 条的已核实额度时，同时填写后台核对时间。

```text
python -B scripts/channel-monitoring/collect.py --config scripts/channel-monitoring/config.example.json
python -B -m unittest discover -s scripts/channel-monitoring
```

默认仅验证配置和打印指标数量。实际采集用单个调度任务定期执行一次，初始间隔可以用 15 分钟。凭据通过专用进程环境注入，配置只填变量名。Prometheus 按实例正确聚合，集群共库的 KIE 和模型占用用 `max`，独立 API 流量用 `sum`。空查询结果保持未确认。支付余额可能延迟，也不反映渠道营业额。OpenAI 项目用量、费用和限额需要相应管理权限，GPT 如走代理，应由代理的数据接口或人工台账提供。PayPal 需报表访问权，Airwallex 需余额读取权限。

```text
python -B /opt/qingfeng/scripts/channel-monitoring/collect.py --config /etc/qingfeng/channel-monitor.json --collect --output /var/lib/qingfeng-monitor/channel-snapshot.json
```

在 API 的私有配置中加入：

```properties
qingfeng.operations.channel-monitoring.snapshot=/var/lib/qingfeng-monitor/channel-snapshot.json
```

两个后台 API 如都可服务，给两端提供同一快照文件或同步同一原子版本。调度任务使用单写者、禁止重叠执行，避免把进程凭据放进命令参数。Linux 上快照目录应设为采集账号所有、应用服务可读组，并为目录设置 setgid，使采集器原子替换出来的 `0640` 文件继承该组。Windows 按对应目录设置继承 ACL。失败会保留同一配置绑定的上次值及原时间，换账号或查询配置后不会冒用旧数据。若同一个环境变量换绑到另一个实际账号，更新其变量名或清除对应旧快照再采集。

可用 systemd timer 配置 `OnBootSec=2min` 和 `OnUnitInactiveSec=15min`。对应 oneshot service 设为专用采集用户，使用受限权限的 `EnvironmentFile`，`ExecStart` 使用上述命令，`TimeoutStartSec=5min`。测试环境可手动运行一次后检查快照，再启用定时器。

首次启用用实际账户的只读接口逐项核对返回值、权限和账户归属。各提供商的实际额度、API 返回及生产监控端口需在部署环境验收。邮件送达日志、英国专属发送数据、上游每个 KIE 账号的创建/查询速率和 429、以及未暴露到现有 Prometheus 的指标仍须接入对应来源。所有配置只保存聚合数据，不存收件人、交易详情或密钥。

## 对照后台的三块内容

`onlineChannels` 记录生产启用状态。只有 `enabled` 的渠道才采集、进入主表或参与告警。已核对关闭的渠道填写 `disabled`，页面附「线上未开启」和最后核对时间。缺少配置或 `unverified` 会显示「启用状态待核对」。模板对 API A/B、Worker、MySQL、应用 Redis、RabbitMQ、Qdrant、YouTube 发布采用 2026-12-04 生产核验快照，部署前按现网复核。Redis 服务进程在运行与应用启用 Redis 是两回事。模板未把 KIE 各账户、短信等待复核配置当作已开启。

- **服务器是否正常**从监控系统读取每个服务的健康结果。模板查询 `qingfeng-service-health` 任务的 `probe_success`，使用 `service` 标签区分 `api-a`、`api-b`、`worker-b`、`mysql`、`redis`。在 Prometheus 中对接已有探针，或把模板查询换成现有的等价聚合。查询须返回单个 1（正常）或 0（异常）。探针采集失败、没有序列、或数据过期时待核对。两台 API 应检查各自的实际就绪接口，Worker 查独立进程健康，数据库和 Redis 查各自可用性，单独的采集器或 TCP 可达不足以证明整个业务正常。
- **需要充值或续包**只比较有效的剩余积分、预付余额、套餐条数或剩余流量和运营设定的提醒线。对相应指标配置同单位的 `rechargeBelow`，例如在积分余额行设置 `"rechargeBelow": 300`。默认提醒线为空，过期、查询失败时待核对。可结算货款余额与每分钟请求限额不参与判断。
- **各平台还剩多少**显示供应商提供或后台核对过的余量。每日额度、每分钟上限和今日费用展开查看，不能用当日费用代替预付余额，也不能把总额度填进剩余额度字段。
