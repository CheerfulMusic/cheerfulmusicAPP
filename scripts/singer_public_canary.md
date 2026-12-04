# 官网 A 节点核心验收

在发布协调器持有窗口锁、A 灰度已建立、支付新单已关闭时运行。操作者须有受邀的项目正式验收账号、可用音乐会员、足够的生成和下载积分。打开的独立浏览器中完成官网邀请及正常登录，在账号自己的界面输入密码或验证码。脚本使用仓库 `scripts/summit-load/full/requirements.txt` 已声明的 Python Playwright 版本及 Chromium。

```sh
"$CANARY_PYTHON" scripts/singer_public_canary.py \
  --package "$PKG" --owner "$OWNER" --request-id "$REQUEST_ID" \
  --a-routing-token-file "$WINDOW/a-routing-token" \
  --route-receipt "$WINDOW/a-begin-route.json" \
  --isolation-evidence "$EVIDENCE/core/$FINAL_BROWSER_RUN/manifest.json" \
  --receipt "$WINDOW/public-canary-a.json" --max-credits "$APPROVED_CREDITS" \
  --timeout-seconds 600
```

`PKG` 包含 `app.jar` 和 `source-commit.txt`。浏览器包已独立安装时可传 `--chromium-executable`。路由令牌使用权限为 0600 的临时文件，只作用于 `https://cheerfulmusic.com`。使用官网匿名访问签发的当前 ALB 粘滞值时，将令牌参数替换为 `--a-affinity-file "$WINDOW/anonymous-serverid"`，文件中只写一行 `SERVERID=<值>`。使用证书在浏览器信任链中有效的 A 隧道时，可选择 `--a-tunnel-port <本机端口>`。浏览器始终校验正式域名的 HTTPS 证书。

协调器在 A 的实际访问日志观察到 `GET /api/app/credits?rc_request_id=<UUID>&rc_phase=begin` 成功后，以原子替换写入 `a-begin-route.json`，内容包含 `status=PASS`、`node=A`、`phase=begin` 和相符的 `requestId`、`sourceCommit`、`jarSha256`、`owner`。此后脚本保存私有歌词草稿，以服务端报价创建一首歌，在刷新后播放并下载作品，核验归档字节和积分变化。套餐、月付和年付渠道状态从登录后的只读接口获取。两名登录用户各自查看作品库的验收凭据来自与灰度同一提交和 JAR 的隔离浏览器运行。

回执按步骤更新。成功退出码为 0，文件及标准输出最后一行含完整 JSON，包含 `status=PASS`、`mode=live`、`officialHost`、`node`、`owner`、`sourceCommit`、`jarSha256`、`startedAt`、`completedAt`、`requestId`、`creationId`、`workId` 和 `steps`。协调器还须在窗口期限内核对 A 的任务路径 `/api/app/works/<workId>/generations?rc_request_id=<UUID>&rc_phase=task` 和收尾路径 `/api/app/credits?rc_request_id=<UUID>&rc_phase=end`，再决定是否切 B。

回执缺失、状态为 `UNVERIFIED`、日志缺失、路由不符、到达费用或时限条件时，暂停切 B。回到原窗口、原账号、原路径读取已有回执。生成及作品草稿的幂等键按窗口 owner 固定。发送后结果未确认时只查询原任务，核验后保留已产生的真实作品、积分和订单。实时会话、账户凭据、邀请值和路由令牌均只留在浏览器会话或窗口私有输入中。
