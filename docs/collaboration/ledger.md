# cheerfulmusic.com ESA 收尾台账

本文件记录本次授权的 ESA 收尾任务。原通用协作台账和连接手册曾在 `65c61b6f` 移除；读取历史版本使用 `git show c182750e:docs/collaboration/ledger.md` 或 `git show c182750e:docs/collaboration/connections.md`。本次连接、回退及证据位置以 [ESA 运维文档](../ESA接入与回退.md) 为准。

| 编号 | 负责人 | 范围与验收标准 | 状态与交接 |
| --- | --- | --- | --- |
| ESA-20261204-01 | 主对话 | 复核父域、权威 DNS、递归缓存、邮箱解析并集成 A/B 与 C 回执 | 权威验证 100/100，旧区记录完整。腾讯缓存待定时复查。DNS 样本和 TTL 已记录在运维文档。 |
| ESA-20261204-01-A | 全栈 A 职责 | 修复 Agent 创作响应返回后过早关闭 SSE，验证后台任务终态及断线恢复 | 原独立 A 对话已归档，同职责代理交付 `e6ac176a68f31e05799ccd2d715bf3b808785e5f`，1,628 项前端测试及类型检查通过。应用复核证据 `work/esa-onboarding/private/ESA-20261204-01-A-app-review.md`。 |
| ESA-20261204-01-B | 全栈 B | 核对 ESA、美国 ALB 和 Nginx。确认代理层缺陷后交修复提交及回退证据 | 已验证 Nginx 配置哈希、ALB 超时和实际运行版本。继续核对生产容量模式和 SSE 时序。证据 `work/esa-audit/fullstack-b/`。 |
| ESA-20261204-01-C | 测试 C | 独立复核 DNS、公开网络、音频 Range；对已认证入口及经修复的缺陷独立回归 | 公开 DNS、边缘 HTTPS、公开音频 Range 独立验收通过；最终候选 `e6ac176a68f31e05799ccd2d715bf3b808785e5f` 的 68 项独立回归通过，证据 `work/esa-onboarding/qa-c/ESA-20261204-01-C/report.txt`。真实业务等待 Safari 已认证会话。 |
| ESA-20261204-02 | 主对话 | 中国大陆版本化 JS/CSS 浏览器缓存、公开品牌资源边缘缓存、错误响应和动态路径绕缓存 | 已上线。深圳 44 项和美国 3 项对照通过，回执 `work/china-origin-followup/static-caching-20261204/acceptance.json`。跨境偶发回源错误已由工单 `000EASXDA7` 反馈。 |
| REL-20261204-03 | workbuddy | 修复日常发布候选带入未推送本地提交：候选固定为拉取时的 origin/main SHA，移除发布器的合并与推送职责，服务端脚本与源码取自同一候选提交，保留部署前远端版本复核 | 分支 `codex/daily-release-remote-pin`，worktree `/Users/itit/Documents/CodexBuilds/CheerfulMusic/worktrees/daily-release-remote-pin`。起点本地 main `b68fdd5a5`，此时本地领先 origin/main 22 提交。公共接口：`scripts/daily-release.py` 的 `merged_commit`/`sync_and_push`/`main`。状态：已合并本地 main（合并提交 `f81e5fa9a`，零冲突快进；期间其他智能体的 `codex/summit-load-delivery` 已先行合入，逐文件比对无重叠）。四场景临时仓库测试 5 项通过；合并后 main 上我的 5 项与 summit-load 的 5 项测试均通过；Python 全量回归 107 项中 6 项为既有 MySQL 夹具/沙箱失败（原始 main 基线 102 项中同样 6 项，与本次无关）。未发布、未推送远端、未执行迁移、未改动线上。复查补充：新增 `scripts/test_daily_release_flow.py`，以 mock 外部副作用跑通完整 `main()`，确认本地领先时候选=远端 SHA、无 push/merge/commit-tree、远程前移停在部署前；发布相关测试 7 项通过，复查改动已合并 main（`aef319458`）。 |
| ESA-20261204-03 | 主对话 | 修复纽约请求被送入国内节点，保留国内规则并复测 | 用户授权后将加速区域切为 global，沿用原 basic 套餐。纽约首页中位数 1765.5 → 293 ms，主脚本缓存样本 927 → 195 ms；国内首页/脚本抽查正常。DNS 业务值、站点规则和源站白名单核对一致，备份与回滚位于 Mac 专用构建目录的 `operations/new-york-20261204/`。 |
| REL-20261204-04 | agnes | 将 `scripts/daily-server-release.py` 中 27 处 `assert` 门禁改为显式命名 `check()`（新增 `ReleaseCheckFailed(RuntimeError)` 与 `check(name,condition,detail)`），使普通与 `-O`/`-OO` 两种解释器模式下校验失败都抛出带检查名的异常、阻止版本切换与重启；恢复证明 `restore-verification.json` 仅在全部比对成功后写入。新增 `scripts/test_daily_server_release_checks.py`（18 项）覆盖：deploy 侧 source-commit/baseline/摘要不符即阻且 `switch()` 不执行、`current` 不变、`result.json` 记 `PRECHECK_FAILED`；restore 侧迁移历史/表集合不符即阻且不写回执；`check()` 在 `-O`/`-OO` 仍抛而裸 `assert False` 被编译掉；脚本无残留 `assert` 且 27 个命名检查无重名。 | 工作副本 `.cache/agnest-work/scripts/`（沙箱 `.git` 读取被策略拒绝，无法切分支/worktree，改用独立副本开发并仅回写属我职责的 3 文件：脚本、新测试、台账登记行，未整文件覆盖他人改动）。已把修复脚本与测试部署回 `scripts/`。普通/`-O`/`-OO` 三模式各 18 项全部 OK。脚本目标解释器为 `python3.11`（`digest` 用 `hashlib.file_digest`），测试在 3.9 运行器中桩替换 `digest` 与外部命令。已在本地 `main` 收尾提交。Codex 独立复核普通、`-O`、`-OO` 三模式各 18 项通过，修复脚本与测试哈希匹配复核快照。 |

本地 `main` 基线 `8f61019e207b6c808c6a3b771b6f9e27f04039ad`，本次读取的 `origin/main` 为 `37245d00e10ba0ee85915301a7b16d7477cd495a`。现役生产两台 API 对应 `bf6d489adbfccb048ef8a0d7df0805b6b80c4a11`。本台账和运维文档由主对话单独集成，文档提交可用 `git log -1 -- docs/collaboration/ledger.md` 查询。运行时变更和独立回归结果有证据后在对应行更新。

主对话已集成代码到本地 `main` 的 `6fa5d5edb3fe78a79f1aefb0f7123cededbedcf1`。单独从线上源码构建的候选为 `c0a72cdd3f4c0f28bb058cae70d42a5e26870abe`，只包含 SSE 修复和回归测试，前端 1,621 项测试通过且构建成功。生产发布资格由完整门禁及现役配置校验决定。

候选的隔离 MySQL Maven `verify` 已成功，制品 SHA-256 `fbbe55cd4dcbaed663bc414521e0e59527a73af9b294af482c9d9e824b8b0b89`，构建契约保存在 `work/esa-onboarding/private/closeout-hotfix-release-contract.json`。B 的发布预检证据为 `work/esa-audit/fullstack-b/preflight-{a,b}.log` 与 `release-plan.txt`。交接状态为同事正在部署，等待明确交接后重新校验现役制品与静态资源，以新的线上基线判断是否还需发布。主对话未上传候选、推送 Git 或更改生产。用户已在 Safari 登录。主对话已实测个人作品列表和一首已有歌曲播放，进度前进并可暂停。实际创作和 SSE 终态待发布交接。
