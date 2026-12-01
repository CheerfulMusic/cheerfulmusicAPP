# 青风音乐 Java 后端

当前支持匿名会话与一次性作品找回、草稿、GPT 或千问根据故事写词、手动歌词版本与确认、KIE Suno 歌曲生成适配、音频归档/播放/下载、礼物分享及撤销。写词提供方由后端私有配置控制；AI 改写、Agent 对话与参考分析统一调用千问。点击相应按钮才发起模型请求。支持本地与 OSS 存储适配。历史接入记录见上级 docs/DeepSeek歌词接入.md，当前配置示例见 config/local.properties.example。

## 启动

IDEA直接运行MusicApplication默认启用mysql模式，从后端config/local.properties读取数据库配置。无需手动填写Active profiles。也可选用工程内置的MusicApplication - MySQL运行配置，它明确固定mysql及后端根目录。修改默认配置后，已启动的旧进程需要在IDEA重新运行一次。无数据库浏览演示请显式选择local或使用run-local.ps1。

本机JDK17、Maven3.6.3；Spring Boot4.1.2、MyBatis4.0.0、Flyway版本迁移。

```powershell
cd Qingfeng_AI_Music
.\scripts\build.ps1
.\scripts\run-mysql.ps1
```

先填写 `config/local.properties` 并准备独立 `qingfeng_music` 库，配置不能指向其他业务库。凭据不进入代码库或日志。详情见上级 `docs/本地配置与API接入.md`。

MySQL 模式启动执行 Flyway V1—V23，包含身份、作品、歌词、媒体、分享、任务、积分、支付、OIDC 等表；不会自动创建数据库。日常本地运行统一连接线上生产主库（见上级 AGENTS.md），不再使用独立开发库或无数据库演示模式。音频默认写入后端工作目录的 `data/audio`，可配置绝对路径；生产私有 OSS 对象以 `oss:` 前缀登记。上级 `scripts/start-main.ps1` 是唯一启停入口，`start-local.ps1` 仅为转发壳。

### 全球发行本机验收

在本机的 `config/local.properties` 设置 `qingfeng.distribution.local-acceptance.enabled=true`，在 IDEA 直接运行平时的 **MusicApplication**。沿用本机 MySQL 配置与现有账号、作品，后端监听 `127.0.0.1:8080`，同级前端继续使用 `127.0.0.1:5173`。

用已有账号打开「全球发行」，选自己的录音版本和平台。勾选确认后点「模拟支付并验证回调」，填写资料并提交审核，在「我的发行」核对同一笔订单。只选 Apple Music 且用美元支付方式时，本机验收价为 US$0.01。

订单、文件副本、支付回调和审核申请只保存在同一 Java 进程内，停止后清空。发行验收会走现有的回调核对和记账代码，支付服务商由本机模拟。关闭本机开关后重新运行 **MusicApplication** 即可结束验收。

## 歌词模型分入口切换

在服务端私有属性中配置 `GEMINI_API_KEY`（也可使用 `qingfeng.providers.gemini.api-key`）、`qingfeng.ai.capacity.enabled=true`，并按 Google 项目实际额度设置 `qingfeng.ai.capacity.text.gemini.rpm`、`tpm` 和 `daily-requests`。启用该配置的写词任务由现有队列处理，记录每次供应商请求的额度。Gemini 首选模型默认是 `gemini-4-hydrogen`，可通过 `qingfeng.providers.gemini.primary-model` 覆盖。JAVA 需要经代理连接 Google 时，可单独配置 `qingfeng.providers.gemini.proxy-url`，格式为 `http://host:port`。

| 创作入口 | 独立开关 | 启用后的调用顺序 |
| --- | --- | --- |
| 快速生成 | `qingfeng.lyrics.quick.gemini-primary-enabled` | Gemini → GPT → 千问 |
| 自定义创作 | `qingfeng.lyrics.custom.gemini-primary-enabled` | Gemini → GPT → 千问 |
| 用照片写一首歌 | `qingfeng.lyrics.photo.gemini-primary-enabled` | Gemini → 豆包 → 千问 |

开关默认为 `false`，单独设为 `true` 并重启对应后端即可切换。快速生成和自定义创作验证后，再用样例验证照片写歌的识图、歌词段落和粤语口语后开启照片入口。照片入口还需启用 `qingfeng.lyrics.photo.enabled`。明确未受理的失败或额度不足时，同一次写词请求会尝试已配置的备选模型。请求结果未知时按原任务状态处理。

本机 8080 可在私有配置中使用以下选项直接执行本机收到的写词请求。写词仍保留请求状态和模型额度记录，快速生成由现有本机执行器处理。

```properties
server.address=127.0.0.1
qingfeng.lyrics.local-execution-enabled=true
qingfeng.ai.capacity.enabled=false
qingfeng.quick.scheduler-enabled=false
qingfeng.quick.local-execution-enabled=true
qingfeng.agent.legacy-pending.enabled=false
```

此模式使用上面的三个入口开关与额度设置。共享 AI 队列与本机写词模式互斥。可通过 `qingfeng.providers.gemini.low-reasoning-enabled=true` 为三个入口的首选 Gemini 启用低推理档。

## 艺名和简介审核

应用文字审核所需的 V65 迁移后，可在后端配置 `qingfeng.text-review.enabled=true`。审核覆盖艺名、个人简介与广场歌曲的当前版本简介，待复审的文字在运营后台「文字审核」处理。已公开字段在新内容通过后更新。

文本审核默认沿用现有图片审核的阿里云凭据和端点。也可通过 `qingfeng.text-review.aliyun.access-key-id`、`access-key-secret` 及 `endpoint` 单独配置。调用方须有 `yundun-greenweb:TextModeration` 权限。图片复审授权也用于文字复审。

## 业务入口

- GET /actuator/health：进程健康。
- GET /api/public/system/info：真实能力状态，MySQL模式分享可用，歌词/音乐生成关闭。
- GET /api/public/csrf：获取CSRF令牌。
- POST /api/public/session：带CSRF建立/恢复匿名创建者HttpOnly Cookie。
- POST /api/app/works：创建自己的草稿。
- GET /api/app/works?page=0：每页20条，只读取本人。
- GET /api/app/works/{id}：读取本人作品，跨创建者为404。
- PUT /api/app/works/{id}：带expectedVersion更新，版本冲突409。
- GET/POST /api/app/works/{id}/lyrics：历史/保存新的手动歌词版本；POST /{revision}/confirm确认。
- GET/POST /api/app/works/{id}/audio：列出/上传MP3或WAV（20MB）；GET /{asset}授权播放，?download=true下载。
- GET/POST /api/app/works/{id}/generations：任务历史/幂等提交。当前供应商关闭时返回503且不创建任务。
- POST /api/app/works/{id}/generations/{task}/retry-archive：只重试失败音频保存，不重新生成。
- POST/DELETE /api/app/works/{id}/shares：创建7天礼物链接/撤销本作品全部链接。
- GET /api/public/gifts/{token}及/audio：持有效链接免登录读取白名单信息和音频，撤销/过期返回404。


## 工程边界

server→business、infrastructure；infrastructure→business；business→common。Web类型在server，领域API/端口在business，数据库与供应商对象在infrastructure。业务模块为studio、identity、work、lyrics、generation、media、sharing、catalog。

## 验证状态



### Airwallex Sandbox 创建失败的恢复

明确的供应商请求校验拒绝（HTTP 400/422）会把本地订单标记为 FAILED，允许重新发起购买。超时、连接中断和其他未知结果保留 CREATING，禁止盲目新建或自动过期，避免远端已创建订单时重复付款。

对于未知结果，从 Airwallex 商户后台按本地 orderId（reference）核对原支付链接。由订单所属账号携带正常会话和 CSRF 令牌调用 `POST /api/app/payments/orders/{id}/recover`，JSON 为 `{"providerLinkId":"原链接ID"}`。服务端重新向供应商读取链接，核对订单归属、reference、金额、币种和非复用属性后绑定原链接；已支付则幂等入账，未支付则恢复为 PENDING。继续使用商户后台核实的原链接付款，不创建替代订单。无法找到或无法确认的订单继续保留供人工核对，不能仅凭超时清除。

### 反向代理信任边界

部署模板假定 Nginx 是公网第一层可信入口：覆盖 X-Forwarded-For 为连接来源地址，并清除客户端 Forwarded，覆盖转发 Host、Port、Proto。若增加 CDN/负载均衡，须单独配置可信代理 real_ip 来源，不能直接恢复为透传客户端转发链。配置变更需后续明确上线后才生效。


### 运营后台员工授权

应用 db/operations/V7__employee_rbac.sql 后，首次启用需配置
qingfeng.operations.rbac.bootstrap-staff-id 为已登记、已启用的公司账号对应的 ops_staff.id。
该员工首次读取后台会话时会获得内置管理员角色并留下初始化记录，后续不再从该配置授予角色。
旧员工在首次通过新界面保存前沿用原授权，保存后由所选角色和个人授权决定访问权限。
