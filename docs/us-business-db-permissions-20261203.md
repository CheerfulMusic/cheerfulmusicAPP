# 美国业务数据库权限

2026-12-03 按用户确认的方案 2 调整美国生产 `qingfeng_music` 权限。
保留 API A、API B、Worker B 三个业务账号，统一普通业务权限。
未发布应用或执行服务重启命令，未写入测试业务数据或调用付费生成。

## 清单与保护范围

`scripts/us-business-db-policy.json` 首次执行覆盖 157 张表，收尾检查纳入新增峰会证书表后显式列出 158 张表。
71 张普通业务表通过锁定、无登录凭据的角色 `qf_us_business_rw_v1` 获得
SELECT / INSERT / UPDATE / DELETE；没有库级、全局权限或转授权权限。
87 张支付、积分、会员、身份权限、审核审计及峰会证书等关键表保留专门的表级及字段级授权。
数据库复制账号、本机账号、触发器和主从只读设置未调整。

角色被设为三个账号的默认角色。现有连接池不会自动激活新角色，
因此同一清单也向三个账号补齐缺失的直接表权限，令现有连接下次请求即可使用。
后续同步权限必须同时维护角色与直接表权限，不能只更新角色。

## 执行与发布检查

脚本只能在美国 writer 上以既有管理员配置运行，固定 writer UUID、三个账号和库名。
执行时持有发布锁，拒绝缺失或未分类的新表，不自动授予未来所有表权限。
仓库没有数据库密码。授权脚本和清单不属于 Flyway 自动迁移，不在应用启动时自动运行。

```sh
# 只读预览
python3 scripts/us-business-db-permissions.py --policy scripts/us-business-db-policy.json
# 新增授权，仅首次执行；必须有对应用户授权
python3 scripts/us-business-db-permissions.py --policy scripts/us-business-db-policy.json --apply
# 发布前只读检查，缺表、未知表、缺权限、角色异常时返回失败
python3 scripts/us-business-db-permissions.py --policy scripts/us-business-db-policy.json --verify
```

`--apply` 拒绝覆盖已存在的角色及先前回滚状态。以后新增表应先分类、评审增量授权，
更新清单后通过 `--verify`，不能删除角色或重跑初始化来绕过检查。
修订普通表权限时必须检查两个 API 账号和 worker，不能只使用管理员账号测试。

## 本次备份与验证

美国 writer 备份 `/data/qf-us-business-acl-20261203T071342Z/` 权限为 0700，
保存 `before.json`、完整表结构 `schema.json`、`policy.json`、`apply.sql`、
`rollback.sql` 和 `after.json`。回滚前需核对是否存在后续授权变更，避免覆盖其他任务的修改。
本次授权水位 `32d266cb-ee34-11f1-8307-00163e0e799a:1-8442` 已在副本确认应用。

使用三个实际 Java 服务的数据库连接配置，每个账号对 71 张普通表执行四类 EXPLAIN，
合计 852 项全部通过。先 SET ROLE NONE 验证直接授权，随后恢复默认角色验证角色激活。
每个账号对 credit_ledger、p0_credit_batch、ops_access_audit 的 DELETE 均被拒绝。
86 张关键表的原授权以及触发器保持不变。验证没有执行 INSERT、UPDATE 或 DELETE 业务语句。
这些结果验证数据库权限，不代表三条音乐生成入口的端到端付费生成已经完成回归。

本地验证证据位于 `D:/qf-us-business-acl-20261203/`。

MySQL 8.0 官方参考：[角色](https://dev.mysql.com/doc/refman/8.0/en/roles.html)、
[授权生效时机](https://dev.mysql.com/doc/refman/8.0/en/privilege-changes.html)。

收尾检查检测到其他数据库变更新增 `summit_creator_certificate`，因未分类而正确失败。
核对其颁发/查看字段后归入保护清单，保留已有专门授权，未向共同角色增加证书表权限。
