# 2026-12-07 项目回归与线上只读核验

本轮先拉取远端到 `8a84a89f6dbaaff7552cd0ed96bdbb8f6bb49740`，与本地监控提交合并。测试对象为合并树及下述测试修正。全部构建和测试库位于 D 盘独立工作树。生产只读检查完成于北京时间 16:59，未发布本次合并代码。

## 发现并处理

1. 监控接口缺少 Agent API 覆盖清单登记，完整前端测试触发失败。补齐 `ChannelMonitoringController` 的真实路由和员工后台使用路径，单项复测和后续全量前端测试通过。修复提交 `ddfc79e35`。
2. 分享视频集成测试用 `QF_TEST_SHARE_FFMPEG` 决定是否执行，却没有将路径传入实际渲染器，Windows 环境默认查找不到 ffmpeg 时任务变 FAILED。增加测试专用动态配置绑定，真实渲染 8 项复测通过。
3. 游客试听安全集成测试同样依赖默认 PATH 查找 ffmpeg，导致应返回试听片段的请求返回 503。将测试的 `QF_VIDEO_TEST_FFMPEG` 绑定到实际编码器，2 项真实 HTTP 安全测试通过。

初次后端测试还缺前端构建资源、FFmpeg 和隔离财务资源，且 768MiB 测试堆出现 OOM，该轮作为环境失败保留。补齐后的完整 verify 仍有 7 个财务类因夹具目录不在工作树 `.cache/release-gate-cohorts/instances` 下被保护校验拒绝。用符合既有目录要求的新实例补跑，未修改财务保护规则。

## 验证结果

- Vue 应用完整 197 文件、1941 项通过，生产构建通过。
- 运营后台 22 项通过，类型检查与生产构建通过。
- 后端完整测试后对失败类定向修正和补跑，按类去重为 3588 项，3312 实际执行、276 条件跳过、0 剩余失败、0 剩余错误。该计数是多次真实报告汇总；完整 verify 原失败日志保留，没有将它标成一次绿色全量构建。
- 财务及分享定向复验 157 项，155 执行、2 条件跳过，0 失败和错误。游客试听另 2 项通过。
- 独立测试 MySQL 的 23316、57346 在收尾后关闭。后台演示预览由既有任务保留运行。
- 条件跳过的真实 Redis、Rabbit、受限角色、真实供应商等场景没有由本轮覆盖。

## 生产观察

- 英文首页、中文首页、原生登录状态、Logto OIDC discovery 四个公开只读请求均 HTTP 200。
- 两台 API 实际打开的 JAR 提交均为 `9519d10f3a646ca51372efad876edd38162c40f1`，健康 UP。
- B Worker 实际 JAR 提交为 `47d09707cc7a0a8bf1af4353c5d6f7cc0c84ac38`，健康 UP。A Worker 未启动，符合原单 Worker 部署。
- 近 24 小时 A API 日志未发现 ERROR，B API 有 10 条启动失败 ERROR，时间为北京时间 11:45–11:53。调用栈定位到 `QuickCreationConfiguration.quickCreationRepository:23` 的配置读取，关联 quickCreationRepository 初始化。14:04 后的当前 API 已启动正常，核验时近一小时 ERROR 为 0。未改生产配置处理历史日志。
- API 与 Worker 实际版本不同，应在下次发布时确认角色兼容及目标提交，不能用本地合并状态代替线上运行版本。
- Nginx 此次限定范围日志解析没有得到有效请求样本，因此不能给出线上 5xx 总量或错误率结论。未核验轮转日志、认证后真实业务和供应商端到端流程。

## 原始证据位置

本机 `D:/it_ai/qfr/full-audit-1207/` 保留初次失败日志、`verified-retry/` 完整测试及原 XML、`targeted-retry/`、`guest-preview-retry.log`、`AUDIT-COUNTS.json`。节点聚合回执位于 `D:/it_ai/audits/release-merged-20261204/ops/audit-readonly-A-20261207T085940Z.json` 和同目录 B 文件。回执只保存聚合、错误类型、业务类位置与版本信息，未复制敏感原始日志。
