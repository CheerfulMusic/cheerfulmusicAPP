# 美国后台修复及发布交接

本次只在本地修改、验证和构建；未发布、重启服务或修改生产数据库授权。

## 积分扣减权限

生产 MySQL 8.0.46 的 API/worker 账号对 `membership_period` 只有
`invoice_ref,starts_at,ends_at` 三列的 SELECT 权限。原积分分配查询的 `FOR UPDATE`
同时锁定积分批次与会员周期，报 MySQL 1142。

修复为 `FOR UPDATE OF b FOR SHARE OF p`。积分批次仍独占锁定，周期边界仍使用当前读及共享锁，
保留 creator 先行的锁顺序，不增加会员周期写权限。H2 保持原兼容查询。

`MembershipReadOnlyGrantsMySqlTest` 在全新隔离 MySQL 8.0.46 实例复现原权限错误，
核验新查询扣减、过期/未来权益排除、失败回滚、共享锁阻止并发周期更新及提交后过期生效。
测试必须显式提供专用 23443 端口、测试库、server UUID 和数据目录；不能连接主库隧道。

## PayPal 对账

在美国 worker 使用当前 Live 商户只读核验：OAuth 200，24 笔未捕获订单的订单查询均为
404 / RESOURCE_NOT_FOUND / INVALID_RESOURCE_ID，其中本地 CANCELLED 22 笔、PENDING 2 笔。
这证明当前商户查询不到这些远端资源，不能据此认定未付款，也不能据此判断最初创建失败或订单已过期。

修复后，仅超过 24 小时、没有 capture、仍是 PENDING/CANCELLED 且远端订单号未变的 404，
自动扫描改为 24 小时后重试。近期订单、401/403、429/5xx 保持原扫描节奏。
用户主动查询绕过扫描时间限制。保留待核验状态与原记录，不作取消、补单、捕获或积分记账。
聚合告警增加 HTTP 状态码，不记录供应商响应正文、订单号、身份或凭证。

## 后台静态包与封面表

核验时两个节点 Nginx 实际后台目录均为 `/var/www/qf-singer-admin-95b856d0c84b3bf9`，
入口加载 `index-DvgLiHAQ.js`，缺少已在代码中的 WAV/MP3/时间轴 TXT 下载入口。
本地重新构建 `Qingfeng_AI_Music_ADMIN`，发布时必须独立更新后台静态目录，不能只替换 JAR。
不能从目录名字推断当前版本；核验 index 及其实际引用脚本的 SHA-256。

当前生产 API/worker 查询 `distribution_cover_source` 返回 1142。
由于 information_schema 也按账号权限过滤，不能据此判断表不存在。
发布前由数据库管理员确认 `db/distribution/V7__cover_sources.sql` 是否已经应用；
不存在时先备份并应用该脚本，已存在时核对字段、主键、外键，不能清表或覆盖原记录。
API 两个业务账号需要该表的 SELECT/INSERT/UPDATE，会员周期仍保持原只读权限。
待审核的最小授权语句在同目录 `us-admin-repair-20261203-grants.sql`，本次未执行。

## 获得上线授权后的顺序

1. 重新 fetch 并固定将发布的提交；若 main 更新，重新合并并执行相应测试与构建。
2. 前端 npm test、后台 npm test/build、后端 mvn verify 均通过后，构建匹配的前台、后台与 JAR，记录提交与摘要。
3. 备份两个节点当前 JAR、实际生效的 Nginx/应用配置、前台/后台静态目录、数据库结构与授权；保留可回滚版本。
4. 核对封面原图表和授权。迁移/授权失败时停止，不通过给会员周期授予写权限绕过代码问题。
5. 部署匹配提交的后台静态包及 Java；保持现有 API 双节点、单 worker 架构。按现有发布流程切换和健康检查。
6. 核验公开后台实际引用新脚本，WAV/MP3/TXT 入口、真实授权账号的下载、3000×3000 封面保存、积分事务及 PayPal 告警。
   支付状态仅依据真实供应商结果，不模拟成功；生产验证使用已授权账号和真实业务操作。
7. 出错按备份回滚应用与静态包；新增保留原图表不自动删除，保留用户新增数据。
