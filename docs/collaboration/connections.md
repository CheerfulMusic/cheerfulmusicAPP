# 新工作树的连接恢复

## 先做只读核验

在本项目任一已配置角色工作树执行。第一条只查私有文件位置和存在性。后两条用当前 Windows 用户已有的 Workbench `default` 配置，通过 ECS 运维会话执行固定的只读 SQL；无需把配置或密钥复制到工作树。

```powershell
python -B scripts/team_access.py refs
python -B scripts/team_access.py A
python -B scripts/team_access.py B
```

两次服务器检查逐项比对回执实例 ID、库名、登录账号、UUID、server_id、私网绑定、端口、双只读开关和强制安全传输设置。成功返回请求号；缺权限、空回执、错库或角色变化返回非零。这里使用服务器本地 Unix socket。开发机到数据库的 TCP 隧道需另行验收。

| 环境及用途 | 目标和身份 | 可执行的核验 |
| --- | --- | --- |
| 生产 A，弗吉尼亚 `us-east-1` | ECS `i-0xih5o4svh2jansn78nr`，正式主库 `172.30.192.184:3306/qingfeng_music`，UUID `32d266cb-ee34-11f1-8307-00163e0e799a`，server_id 18601，RO/SRO 0/0 | 上述 `A` 检查；Workbench SSH 登录为 root，数据库运维身份为 `root@localhost`。 |
| 生产 B，同区 | ECS `i-0xi1umbdz9rv1wxg1wiq`，副本 `172.23.40.163:3306/qingfeng_music`，UUID `32c86a76-ee34-11f1-8f76-00163e0e732b`，server_id 18602，RO/SRO 1/1 | 上述 `B` 检查。复制通道 `singer_formal_a_to_b`，从 A 经 TLS 复制。 |
| 开发机日常真实联调 | 后端 `127.0.0.1:8080`、前端 `127.0.0.1:5173`；开发客户端连本机 `127.0.0.1:13306`，经 SSH 到 A。其业务数据属于生产。 | 先查共享引用，再按下节验收隧道、TLS、专用 SQL 账号和 A 的身份。 |
| 自动化测试、压力测试 | 各测试入口独立配置的合成实例和账号，使用任务指定的隔离数据目录、端口、库名和数据集。 | 启动前核对测试连接配置和实例身份；确认与 A/B 的 UUID 均不同，且目标确为本次创建的夹具，再执行造数、迁移或清理。 |

### 运维凭据在哪里

- Windows 上 `workbench.exe` 应在 PATH，使用当前用户的 `%USERPROFILE%/.workbench/config.json`。新聊天沿用该用户已授权的配置。需独立会话时执行下方命令，在该会话使用 `/detach` 后，将它自己的 ID 传给探针 `--session-id`。保留其他对话的会话。
- 节点的项目根分别为 `/data/qf-singer-final-20261202-a` 和 `/data/qf-singer-final-20261202-b`。各自的 `admin/my.cnf` 是 root 0600 运维选项文件，配合该根的 `pkg/usr/bin/mysql`、`run/mysql.sock` 使用，留在服务器。
- 正式 API 使用两机各自的 `/etc/qf-singer-formal-app-v1/api/db.env`；只有 B 的 Worker 使用 `/etc/qf-singer-formal-app-v1/worker/db.env`。操作系统服务身份为 `qfsingerapi`、`qfsingerworker`。三个 SQL 身份分别是 `qf_api_a_20261202@172.30.192.184`、`qf_api_b_20261202@172.23.40.163`、`qf_worker_b_20261202@172.23.40.163`，均连 A。只记录引用；开发机使用自己的授权身份。

```powershell
workbench connect --profile default --region us-east-1 --instance-id i-0xih5o4svh2jansn78nr --user-name root --new
```

## 日常联调的固定引用

本机项目共用的 Git 目录位于宿主工作树。每棵角色工作树均可运行下列命令定位唯一私有目录；`team_access.py refs` 遵循同一规则，只检查文件存在性。业务代码工作树、操作系统用户配置、日常实际运行目录是三个不同的位置。仓库忽略 `.secrets/` 和 `.cache/`。

```powershell
$gitCommon = git rev-parse --path-format=absolute --git-common-dir
$singerRuntimeRoot = Split-Path -Parent $gitCommon
$singerPrivate = Join-Path $singerRuntimeRoot '.secrets'
```

本工作站对应 `C:/Users/yth/Documents/ChatGPT/人人是歌手/.secrets/`。其中 `production-main.local.properties` 保存联调参数，`production-main.manifest.json` 绑定制品和区域，`production-main.gateway.json` 是时效性网关配置，`local-hot-update.json` 引用 D 盘工具链。现有启动器按自身所在树查找私配，仅在已安装的日常运行目录调用。A 的 ACCESS-01 负责把共享引用接入启动器。不要将 `.secrets`、受限备份或服务器 `db.env` 拷入角色分支。

**2026-12-03 实查**：257 个已登记工作树中均未找到活动的美东日常 manifest，宿主的联调 properties 仍绑定已退役的深圳 SQL 身份，旧网关配置已过有效期，本机 13306 无监听。旧深圳 manifest 以 `shenzhen-retired` 封存。已在本地 main 运行 `pwsh -NoProfile -File scripts/start-main.ps1 -CheckOnly`，在缺有效清单处退出 1；这个开关只做启动前检查。归档中有 A 主机公钥，美东开发客户端的 SSH 私钥及 SQL 身份交付仍待核实。现有日常入口不能据此签收。

### SSH 和 SQL 分别验收

A 的 SSH 地址为 `8.221.105.131:22`。账号 `qf-local-db` 已存在，允许的本地转发目标只有 `127.0.0.1:3306`。A 的 `qf-local-db-relay.service` 将它转到正式 A 的 Unix socket，已核对同一 inode。B 无此回环中继。A 的归档主机公钥别名为 `qf-singer-cutover-a`，Ed25519 指纹 `SHA256:FQ6QKarZaoJoVn3vifh6fRVTQFFl2TQu2keuA4NTPME`。

服务端普通授权公钥的指纹为 `SHA256:idhPqkqHwIjkT0NHUsWkVgl4yTGCcjbtu3GX/6l7MuI`。本机项目公钥和交接目录未找到匹配项，SSH agent 未运行，`QF_SSH_KEY_PATH` 未设置。向保管人索取已有授权客户端密钥的**受控路径**和美东专用 SQL 身份引用即可；旧深圳密钥的指纹不匹配。服务器另有系统公钥查询机制，本次未调用。

以下是交付美东开发身份后使用的隧道命令。先确认 13306 空闲，若已占用应核对它的归属。由凭据保管人在本机设置 `QF_SSH_KEY_PATH` 为该专用私钥的路径。命令在前台保持隧道，完成后关闭自己启动的 SSH 进程。

```powershell
Get-NetTCPConnection -State Listen -LocalPort 13306 -ErrorAction SilentlyContinue
$hostKeys = 'D:/it_ai/audits/qingfeng-us-migration-20261201/SINGER-CUTOVER-20261202T114212Z/application/relay/known_hosts.singer-cutover'
if (-not $env:QF_SSH_KEY_PATH -or -not (Test-Path -LiteralPath $env:QF_SSH_KEY_PATH -PathType Leaf)) { throw '缺美东联调专用 SSH 私钥引用' }
ssh -F none -N -T -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o GlobalKnownHostsFile=none -o "UserKnownHostsFile=$hostKeys" -o HostKeyAlias=qf-singer-cutover-a -o ExitOnForwardFailure=yes -i $env:QF_SSH_KEY_PATH -L 127.0.0.1:13306:127.0.0.1:3306 qf-local-db@8.221.105.131
```

隧道建立后，使用交付的美东联调 SQL 身份和能校验正式 A 证书的 TLS 客户端。在这个连接中运行下列只读 SQL，验收结果须同时匹配 A 的 UUID、server_id、库名、已交付的专用账号、RO/SRO 为 0/0 及非空 TLS cipher。现场握手的叶证书包含私网 IP `172.30.192.184`，未包含 `127.0.0.1`。ACCESS-01 应验证「TCP 接入本机隧道，同时校验 A 的证书身份」的实现，并覆盖错证书反例，保持 TLS 身份验证开启。开发者不借用运维或线上服务账号。

```sql
START TRANSACTION READ ONLY;
SELECT CURRENT_USER(), DATABASE(), @@server_uuid, @@server_id, @@read_only, @@super_read_only;
SHOW SESSION STATUS LIKE 'Ssl_cipher';
ROLLBACK;
```

## 当次证据

北京时间 12 月 3 日 17:01，A/B 现场回执分别为 `r-1796288472383430000`、`r-1796288472391257500`；两端 MySQL 8.0.46、Flyway V74、失败 0，B 双复制线程运行。A 回环属主核验为 `r-1796288647895726600`，受限 SSH 账号与现役证书核验为 `r-1796288845177832000`。本机完整脱敏回执位于 `D:/it_ai/audits/singer-collaboration-connection-20261203/production/`。工作树若切换主机、发生数据库升主或凭据轮换，按新证据更新本手册和探针，再恢复连接。
