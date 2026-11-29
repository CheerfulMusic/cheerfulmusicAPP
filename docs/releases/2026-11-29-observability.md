# 2026-11-29 主分支整合与发布准备

用户已明确授权部署上线。准备时固定线上及远端基线 `0d53b6691011f850b964477bed2a0cac3c66f42d`，当前 JAR SHA-256 为 `75be9fb6726bb3e87039fb11d8a215a1c725d1ce4fcaee4fc664bafc81525301`。整合本地 `2d9a6731` 的已提交开发，保留远端的发行、运营、峰会与定稿行为，在 D 盘独立工作树验证。

用户追踪的 5% 性能门槛尚未通过，本次保持 `qingfeng.observability.enabled=false` 和 `qingfeng.tracing.enabled=false`，不安装或启用生产采集链路。用户筛选和充值国家列随应用发布。前端请求封装同时保留管理员独立 API／CSRF 与创作者报价确认，管理员请求不携带用户诊断授权。

发布守卫单独固定诊断元数据迁移资源的内容，兼容不含该资源的已批准旧版 JAR，以保证应用可回退。打包该资源不代表执行迁移，本次不创建生产诊断表。

## 数据库版本

线上 V61 `image_moderation` 的 Flyway 校验和为 `581648522`；V62 `summit_check_in` 为 `-781792966`。两者沿用线上原始文件，不修复或重写已应用记录。原本未上线的 V62 报价迁移顺延为 V63 `creation_quotes`，为新报价表及任务报价标识读取既有 quick_creation.work_id 的字符集与排序规则并逐一对齐，支持新建库、旧库及变更过默认排序规则的库，防止与数据库较新的默认排序规则混用；校验和为 `1006055991`，归一化 SHA-256 为 `a8d6432a538ef62b52c8e19f8610cd02926b1454d3c3c22ad50a344ee40c4fff`。

V63 新建 `creation_quote`、`creation_quote_use`，为 `quick_creation` 增加可空的 `quote_id`。不回填、不修改余额、账本、支付结果或现有订单。自动化验证仅使用 23316／57346 专用 MySQL；主库只在实际授权发布期间执行备份、迁移与健康核验，不写夹具或模拟付款。

`CreationQuoteSchemaTool` 不启动 Spring 或业务任务，默认只读。显式 `--apply` 才执行固定 V63，先核对库名、数据库本机端口和服务器 UUID，以及已成功应用的 V61／V62。Flyway 校验现有迁移后升级，不提供 repair、clean 或历史金融迁移入口。参数模板：

```text
java -Xmx256m -Dloader.main=com.qingfeng.music.server.config.CreationQuoteSchemaTool \
  -cp app.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  --config /private/migration.properties --database qingfeng_music \
  --server-uuid <本次核对的UUID> --port=3306 [--apply]
```

## 发布门槛与回滚

固定提交后重新执行 npm test、前端构建和 mvn clean verify，构建契约与 JAR 内嵌提交必须一致。上线前备份当前版本、启动守卫、批准策略、配置和数据库，在独立网络与专用数据目录实际恢复备份，先核对历史与表清单，再验证 V62→V63 和重复执行。

只在备份、恢复与迁移验证通过后执行主库 V63、批准新产物并原子切换 current。失败时恢复旧 JAR、配置与批准策略，核对服务健康。V63 为增量结构，应用回退保留新表和可空列，不逆向删除已产生的数据。恢复记录和切换回执保存在服务器本次发布目录；本文件仅记录发布计划，实际结果以回执为准。
