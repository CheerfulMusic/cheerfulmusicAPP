# cheerfulmusic.com ESA 收尾台账

本文件记录本次授权的 ESA 收尾任务。原通用协作台账和连接手册曾在 `65c61b6f` 移除；读取历史版本使用 `git show c182750e:docs/collaboration/ledger.md` 或 `git show c182750e:docs/collaboration/connections.md`。本次连接、回退及证据位置以 [ESA 运维文档](../ESA接入与回退.md) 为准。

| 编号 | 负责人 | 范围与验收标准 | 状态与交接 |
| --- | --- | --- | --- |
| ESA-20261204-01 | 主对话 | 复核父域、权威 DNS、递归缓存、邮箱解析并集成 A/B 与 C 回执 | 权威验证 100/100，旧区记录完整。腾讯缓存待定时复查。DNS 样本和 TTL 已记录在运维文档。 |
| ESA-20261204-01-A | 全栈 A 职责 | 修复 Agent 创作响应返回后过早关闭 SSE，验证后台任务终态及断线恢复 | 原独立 A 对话已归档，同职责代理负责隔离修复。已确认生产对应源码的关闭路径。应用复核证据 `work/esa-onboarding/private/ESA-20261204-01-A-app-review.md`。 |
| ESA-20261204-01-B | 全栈 B | 核对 ESA、美国 ALB 和 Nginx。确认代理层缺陷后交修复提交及回退证据 | 已验证 Nginx 配置哈希、ALB 超时和实际运行版本。继续核对生产容量模式和 SSE 时序。证据 `work/esa-audit/fullstack-b/`。 |
| ESA-20261204-01-C | 测试 C | 独立复核 DNS、公开网络、音频 Range；对已认证入口及经修复的缺陷独立回归 | 已分派到原独立对话。已认证验收依赖用户在 Safari 完成登录。 |

本地 `main` 基线 `8f61019e207b6c808c6a3b771b6f9e27f04039ad`，本次读取的 `origin/main` 为 `37245d00e10ba0ee85915301a7b16d7477cd495a`。现役生产两台 API 对应 `bf6d489adbfccb048ef8a0d7df0805b6b80c4a11`。本台账和运维文档由主对话单独集成，文档提交可用 `git log -1 -- docs/collaboration/ledger.md` 查询。运行时变更和独立回归结果有证据后在对应行更新。
