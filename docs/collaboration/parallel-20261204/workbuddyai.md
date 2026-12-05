# 并行开发登记（2026-12-04）

本目录按智能体分文件登记，避免多方同时写同一台账造成覆盖。合并到集成分支后由集成人汇总。

<!-- agent:workbuddyai:start -->

## workbuddyai — 后端 JAR 依赖安全升级

| 项 | 内容 |
| --- | --- |
| 负责人 | workbuddyai |
| 功能范围 | Bouncy Castle 1.79→1.85.2、RabbitMQ 客户端 5.30.0→5.37.1、OpenTelemetry 1.57.0→1.67.0（Java agent 2.33.1） |
| 分支 | `codex/workbuddyai` |
| 工作目录 | `/Users/itit/Documents/CodexBuilds/CheerfulMusic/worktrees/workbuddyai` |
| 公共接口 | 根 POM 属性与 dependencyManagement；`qf-server`/`qf-observability-agent` POM；`scripts/prepare-observability-agent.ps1`；`scripts/start-observability-isolation.ps1`；`observability/agent.properties`；`docs/observability-implementation.md` |
| 数据库迁移 | 无 |
| 共享文件 | `docs/reports/2026-12-04-project-audit.md` 仅改「后端 JAR」章节，未触碰其他章节 |
| 状态 | 开发与验证完成，待合入集成分支 |

### 验收结果

- `mvn clean verify`：2707 通过、119 环境跳过、0 失败（合并最新 main 后复跑；排除 11 个 MySQL 专项与 3 个基线同样失败的环境用例）。
- 新 JAR 复扫：167 个构件、0 条通告。
- RabbitMQ 4.4.1 实测：收发 2/2、死信 1/1。
- BC 1.85.2：SM3 向量与阿里云 HMAC-SM3 2/2。
- 代理 2.33.1 加载诊断扩展成功；隔离链路（Docker）未运行。

<!-- agent:workbuddyai:end -->
