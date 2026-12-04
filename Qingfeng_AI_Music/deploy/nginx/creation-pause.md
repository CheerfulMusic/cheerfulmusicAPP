# 紧急暂停新创作

部署包中的 `creation-pause-http.conf` 和 `creation-pause-server.conf` 可在已批准的维护窗口关闭新创作入口。维护会同时暂停草稿修改、首次下载解锁等写入。已取得下载权的文件、任务状态、会话 SSE 和渠道回调可继续经原应用鉴权。收款渠道是否接受新订单仍由各渠道的开关决定。

## 启用与解除

1. 持有覆盖两台源站的同一发布锁。核对 A、B 节点 `systemctl show qf-singer-us-origin.service -p MainPID -p ExecStart -p ExecReload`、监听端口和活动配置。验收时两台均为 `/usr/sbin/nginx` 1.24.0，配置为 `/etc/nginx/qf-singer-us-origin-v1/nginx.conf`。将 `nginx -T` 的完整输出保存在服务器私有备份内。核对负载均衡的全部源站、站点与独立 API 域名、移动客户端连接地址，以及 Java 端口仅受信入口可达。
2. 在两台服务器各自备份当前完整 NGINX 配置树和运行中配置的摘要。将两个片段按下面的绝对路径安装。若目标已有文件，先比对摘要并保存原文件。保留各节点自己的站点、证书和上游配置。在活动配置的 `http {}` 中加入 `include /etc/nginx/qf-singer-us-origin-v1/creation-pause-http.conf;`，在所有对外应用及 API 的 `server {}` 开头加入 `include /etc/nginx/qf-singer-us-origin-v1/creation-pause-server.conf;`。避免将生产全量配置复制到代码仓库。
3. 在 A、B 分别使用上述服务的原有启动前缀参数运行 `/usr/sbin/nginx -t -c /etc/nginx/qf-singer-us-origin-v1/nginx.conf`，两台均通过后分别执行 `systemctl reload qf-singer-us-origin.service`。核对两台 `systemctl is-active qf-singer-us-origin.service`，并在原日志确认新 worker 已启动。某节点重载不成功时停止放量，让已确认的维护节点继续承接访问，核对故障节点配置和访问路径。
4. 使用既有受控的测试身份，在每个源站和公网域名逐项核验。新对话、歌词、Quick、音乐、封面及编辑提交应为 HTTP 503。使用已存在的作品、任务和对话，核对查询、SSE、音频 Range 与拥有下载权的文件。支付及封面回调由认证后的原处理器接收。签名、身份和结算仍须分别核对。在公网核对维护 503 的 CDN 缓存策略。在隔离环境回放渠道官方沙盒签名通知。生产使用已有的真实回执对账。
5. 保留已接收任务的 worker、队列、原凭据、支付 inbox/outbox 和核对任务。从库内读取新旧任务数、最近提交与归档结果，对照每台源站的入口日志。入站维护期间，先前已接收的 Quick、封面、歌词和音乐仍可能按原约处理并产生费用。需要额外暂停音乐派发时，在所有派发角色配置 `qingfeng.generation.max-in-flight=0`，同时保留当前 `generation.enabled`、`scheduler-enabled` 和查询/归档 worker。按本项目角色滚动加载配置。在实际运行的所有接单进程配置 `qingfeng.quick.accept-enabled=false` 可暂停新增 Quick 与用户主动重试，已接收的 Quick 仍会由原 worker 推进。任何时候都保留原渠道任务 ID 与账务记录。
6. 解除前先取得已批准的供应商账户预算、单价、每日额度与在途核对证据，并确认原阻断已处理。使用同一把锁，从两台节点的 `server {}` 移除本次添加的 include，再移除本次添加的 `http {}` include，保留并发期间经批准的其他配置。两台分别重新执行语法验证、服务 reload 和访问核验。按实际变更前记录分别恢复 Quick 和派发额度。应用回退、维护规则解除分别记入回执。

## 离线验证

用构建目录内的独立目录执行以下命令。测试在两个回环虚拟主机与一个回环假上游运行。通过项验证请求交给原上游，维护项验证请求在 NGINX 返回 503，脚本将每一项和片段的 SHA-256 写到标准输出。支付沙盒回执及真实用户文件验权另行验证。

```sh
python3 scripts/tests/check_creation_pause.py --nginx /usr/sbin/nginx --scratch "$RC_SCRATCH"
```

已取得供应商编号且自动查询用尽的音乐工单按[音乐任务人工复核](music-receipt-review.md)处理。
