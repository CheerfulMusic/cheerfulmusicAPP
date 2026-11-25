# 青风音乐运营后台

独立构建的员工应用。正式入口预留为 admin.cheerfulmusic.com，管理 API 复用 Java 服务。首次接管一个推荐位前，须先保存原有曲目和顺序并预览。

## 本地界面

在 D 盘工作树的本目录运行 `npm ci`、`npm test`、`npm run build`。运行 `npm run dev -- --mode demo` 打开 http://127.0.0.1:5174/。演示只用当前浏览器的数据，生产构建不会打包演示入口。Vite 的普通开发模式将请求转发至本机 Java 服务。

## Java 接入

- 运营模块默认关闭。获准启用时核对主库基线，再单独执行 `db/operations/V1__editorial.sql` 准备运营表，再配置 `qingfeng.operations.enabled=true`。
- 在员工身份平台登记独立 OIDC 客户端，Spring 注册名为 `operations`，回调地址为 `https://admin.cheerfulmusic.com/api/admin/auth/callback/operations`。公司身份平台负责多因素认证。员工首次开通时，在 `ops_staff` 登记其稳定标识。identity_key 是 UTF-8 编码的 issuer、换行符和 subject 拼接后的 SHA-256 小写十六进制。
- 反向代理将后台域名下的 `/api/admin/**` 及试听所需的公开媒体路由转给 Java。用户域名只公开用户端和公共配置接口。员工应用使用后台同源 API。
- 运营发布在一个事务中记录不可变版本和操作者。未发布过的栏目继续使用现有展示规则。已发布的空栏目保留其版本，公开接口按空配置返回。
- 发行审核和渠道处理可在本地演示中操作。真实申请接口待与创作者发行流程联调。正式收款、退款执行、渠道定价，以及后台生产账号开通依赖单独确认。支付查询读取现有订单状态。
