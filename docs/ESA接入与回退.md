# cheerfulmusic.com ESA 接入与回退

变更日期：2026-12-04。范围为现有 ESA 基础版的 DNS 托管和官网代理接入，不发布应用、不执行数据库迁移、不触发真实付款、发信或付费生成。

## 现场核实及接入状态

| 项目 | 现场结果 |
| --- | --- |
| ESA 站点 | `192562614474880`，`cheerfulmusic.com` |
| 已有套餐 | `basic`，实例 `esa-site-bzot0yufxerk` |
| 实际加速区域 | 当前为 `global`（全球）；初次接入为 `domestic`，2026-12-04 09:23 PST 纽约优化时切换，沿用原基础套餐，见文末记录 |
| 原接入方式 | CNAME；归属 TXT 已实际存在并通过验证 |
| 新接入方式 | NS；注册商任务成功，ESA `VerifySite.Passed=true` |
| 注册商／原权威 DNS | 阿里云／万网、AliDNS |
| 旧 NS | `dns17.hichina.com`、`dns18.hichina.com` |
| 新 NS | `rainier.ns.atrustdns.com`、`michigan.ns.atrustdns.com` |
| 注册商变更时间 | 2026-12-04 09:15:54 UTC 提交，09:15:55 UTC 成功 |
| DNSSEC | 迁移前 AliDNS OFF，`.com` 父域无 DS；未开启新 DNSSEC |
| 传播情况 | `.com` 父域、1.1.1.1、8.8.8.8、223.5.5.5 已返回新 NS；119.29.29.29 本轮仍有旧 NS 缓存 |
| 代理验收 | 根域与 www 均已开启；两个新权威 NS 均已返回 ESA 节点；边缘直连 HTTPS 和 HTTP 验收通过 |

已先读本仓库 `AGENTS.md`、`docs/主库日常运行.md`、`docs/本机线上主库入口.md` 和 `docs/跨地域只读验证.md`。本次 fetch 后的 `origin/main` 为 `bf6d489adbfccb048ef8a0d7df0805b6b80c4a11`；该提交及本地 main 都不存在 `docs/collaboration/ledger.md`，不将缺失台账当作已读取。本地另有此前的 BytePlus 提交，本次没有推送或发布它们。

## DNS 迁移清单

原 AliDNS 共 25 条：24 条启用、1 条停用。默认／境外线路的根域及 www 记录值、TTL 完全相同，迁为等效单组；根域两个 A 合并在 ESA 的一条 A/AAAA 记录中。ESA 共 20 条有效记录，全部先以“仅 DNS”迁入，新旧四个权威服务器的 25 组查询共 100 项比对通过后才修改注册商 NS。

| 主机／类型 | 目标或处理方式 |
| --- | --- |
| `@` A | `43.112.127.109`、`47.85.92.28`；来自当前 ALB API，不沿用历史机器 IP |
| `www` CNAME | `alb-ye7v5lyu4w9nczbrsh.us-east-1.alb.aliyuncsslbintl.com` |
| `admin`、`payments`、`id` CNAME | 同一 ALB，保持仅 DNS |
| `auth` CNAME | `domains.logto.app`，保持仅 DNS |
| `media` CNAME | `media.cheerfulmusic.com.queniuaa.com`，保持仅 DNS，不叠加 ESA 代理 |
| Bing 验证 CNAME | 原值完整保留 |
| 根域、`_acme-challenge`、`_acme-challenge.www`、`_esaauth`、`_dnsauth.media`、`verification` TXT | 完整保留；验证值在私有快照，不在文档重复 |
| `login` MX | 优先级 1，`mx01.dm.aliyun.com` |
| `login` SPF、`_dmarc.login`、两种 DKIM 主机 TXT | 完整保留；2048 位 DKIM 主机原有两条不同 TXT 均保留 |
| 停用的 `app` CNAME | 原记录为 `cname.vercel-dns.com`，留在旧 DNS 和私有归档，未意外启用 |
| 根域 MX、CAA、AAAA、泛解析、子域 NS 委派 | 原配置不存在；迁移没有新增此类记录 |

原业务记录 TTL 为 600 秒；旧 NS / 父域委派 TTL 最长为 172800 秒。传播期间保留原 AliDNS 全部记录，不删除旧区，也不假定本机解析已代表全网。

## 真实源站、证书和媒体链路

源站是美国东部 ALB `alb-ye7v5lyu4w9nczbrsh`，仅发现 HTTPS 443 监听 `lsn-jcdzyfco4vcud47hmp`。两区公网地址为上表两个 A，后端继续使用原美国 A/B；没有改成深圳或直接绕过 ALB。

ESA 对根域、www 分别使用原主机名作为回源 Host 与 SNI，HTTPS 443 回源，证书验证开启。两个 IP × 两个主机名的源站 TLS 验证通过。

复用已有 CAS 证书 `28895476`（cn-hangzhou），ESA 证书 ID `baba145d81974075acad03b3ae9aa834`，覆盖根域和 www，API 状态 OK。证书有效期至 **2027-03-01 16:36:19 UTC**；后续续期需要同时核实 ALB 与 ESA 上的新证书，不能假定导入动作已建立自动续期同步。

媒体原 CDN 为 online / global，仍回源 `cheerfulmusic-singer-us-media-qf261201.oss-us-east-1.aliyuncs.com:443`。保留原媒体签名、跳转和 OSS 鉴权；不把媒体 CDN 当作根域源站，不更改存储权限。

## ESA 配置位置及语义

在 ESA 控制台选择上述站点：

| 位置／规则 | 配置 |
| --- | --- |
| DNS → 记录 | 根域记录 ID `192566296510596`；www `192566311678076`；仅这两个主机已开启代理，其余 18 条保持仅 DNS |
| SSL/TLS | 已有证书导入；TLS 1.0/1.1 关闭，TLS 1.2/1.3、HTTP/2、HTTP/3 开启 |
| 规则 → 缓存：`qf-private-and-dynamic-bypass` | 除根域/www 的 GET/HEAD `/assets/` 外全部绕过缓存；`no_cache`、POST 缓存关闭、过期缓存关闭、查询参数全部保留 |
| 规则 → 缓存：`qf-public-assets-cache` | 仅根域/www GET/HEAD `/assets/`；遵守源站禁止缓存指令，缺少源站 TTL 时 86400 秒；3xx/4xx/5xx TTL=0；浏览器遵守源站 |
| 规则 → 回源：`qf-https-origin-0/1` | 分别固定根域/www Host、SNI，HTTPS 443、校验证书、读超时 180 秒、Range 开启、不跟随 302 |
| 规则 → HTTPS：`qf-website-https` | 根域/www HTTP 308 到 HTTPS |
| 规则 → 压缩：`qf-public-assets-compression` | 只压缩 `/assets/` 的 GET/HEAD，gzip/Brotli 开启，避免处理动态 SSE |
| 规则 → 修改出站请求头：`qf-origin-client-ip` | 仅根域/www；添加并覆盖 `X-Forwarded-For=ip.src`，不信任客户端提供的转发头 |
| 网络优化 | WebSocket 开启；收费智能路由保持关闭 |
| 安全 → 源站防护 | 基础功能已开启用于取得当前回源 IP 清单；自动确认新 IP 关闭。额外 `OriginConverge=on` 请求被套餐配额拒绝，未开启、未升级套餐 |

动态绕缓存范围包括 `/api/`、登录、支付、OAuth 回调、账户页面、个人数据及站内媒体 URL。缓存规则互斥，不靠规则覆盖顺序保护个人数据。不新增跨境加速、GA、日志投递、存储或其他收费产品。

## 美国源站访客 IP 兼容

原 Nginx 只信任 ALB 六个私网地址、`real_ip_recursive off`。新增 ESA 后需要剥离已验证的代理链，避免把 ESA 节点 IP 当作所有用户的 IP。

仅根域/www 的 server 增加 `esa-realip-20261204.conf`：重申原 ALB 六个地址，加上本次 API 返回的 146 段 IPv4 和 105 段 IPv6，使用 X-Forwarded-For 并启用递归解析。其它 server 保持原规则；`$realip_remote_addr` 入站白名单不变；没有放宽防火墙或暴露数据库。

两台文件位置均为 `/etc/nginx/qf-singer-us-origin-v1/nginx.conf`，备份均为 `/var/backups/qf-esa-20261204/nginx.before.conf`。每台修改前核对完整 SHA-256，候选 `nginx -t` 通过后平滑 reload，不重启 API 或 worker。

最终完整文件比对确认：仅根域/www server 多出上述 include，没有其它配置差异。A 最终 SHA-256 为 `1e781a810bedaa177ac01940e778df21914e09d4bb7593d9debda5788a63da01`；B 为 `12a94a2922fde7bae689cd6ed386ebedbb01994ba19c54537cbcd82005aee0af`。A/B API 均 active，唯一 worker 仍在 B，A worker 保持 inactive。

通过四个实际 ESA 边缘 IP，分别测试根域/www（共 8 次），源站还原的访客 IP 与直连时相同；伪造的 X-Forwarded-For 没有成为访客 IP。临时随机诊断路由已从两台删除，边缘复查该路径返回 404，不留调试入口或新增访客日志。以后收到 ESA IP 清单更新通知，应先更新两台信任清单、检查配置和访问，再在 ESA 确认新清单；不自动信任所有公网地址。

## 验收记录

- 迁移前新旧权威 DNS：100 / 100 通过，包括完整 DKIM TXT、MX、SPF、DMARC、验证值，以及不存在记录的核对。
- 直接源站基线：首页、中文首页、账户、创作入口 200；公开发现 API 200；公开封面 200；公开音频 Range 0–65535 返回 206 / 65536 字节。
- 未认证 API（基线所用三个路径）返回 403 且 no-store。它们只是切换前后拒绝行为基线，不代表已认证业务或 SSE 全链路通过。
- 原媒体 CDN 的签名跳转后 Range 返回 206、缓存 HIT；仍保持独立 CDN。
- 原 ALB 没有 HTTP 80 监听，直连 HTTP 在基线超时；ESA HTTP 请求已实际验证返回 HTTPS 308。
- 实际边缘证书验证通过，根域 17 项 HTTP 检查通过：除 HTTP 现按规则返回 308 外，其余响应状态及完整解压后正文 SHA-256 与源站基线一致。样本包括两个首页、账户/创作入口、公开 API、封面、音频 Range、静态 JS、www 页面和原媒体 CDN 跳转。
- 两个静态 JS 重复请求均出现边缘缓存 HIT（Via 的 H、Age），gzip 生效，TTL 86400；首页、API、不同测试 Cookie 下的邀请码状态均 no-store / 动态透传，无缓存命中。缺失静态文件连续两次 404，缓存 TTL=0。
- HTTP → HTTPS 为 308；www 首页的原 301 保留；无授权码的 Google/Logto 回调保持 302 和 no-store，没有跟随重定向缓存登录页面。
- 原 CDN 的有效签名媒体 Range 返回 206；去掉签名的同一媒体资源返回 403。没有取消鉴权或把源站私有资源变成公开资源。
- 仅 DNS 的 admin / payments / id / auth 均通过 TLS 校验，入口分别返回 200 / 404 / 302 / 204；没有向支付回调发送请求。
- **SSE 核对边界**：本轮读取的 `origin/main` 代码中 SSE 响应设置 `Cache-Control: no-store` 与 `X-Accel-Buffering: no`；ESA 全 `/api/` 绕缓存，压缩规则仅 `/assets/`，读超时 180 秒；原 ALB idle/request 为 15/60 秒，本次未改。没有可用的已认证验收会话，因此未实测登录后长连接、事件恢复或真实交易回调，不能把未认证的 403 检查或 main 的代码审查视为线上这些功能通过。
- 上述登录状态接口的 403 正文为原有 `INVITE_REQUIRED`，切换前后相同，源于现有内测邀请码门禁；没有为了验收放宽门禁。

### 待传播与待验证

根域与 www 的新权威 DNS 已完成下发，切换后的四个权威服务器合计 **100 / 100** 检查通过（旧区保留原值，新区根域/www 为 ESA 节点，其余原值一致）。`.com` 父域确认新 NS，仍无 DS。1.1.1.1 已返回根域/www 的 ESA 节点，8.8.8.8 已查到根域边缘 IP；对这些实际返回的不同节点再次绑定验证 HTTPS，通过且返回 `Server: ESA`。

递归缓存尚未全部更新：119.29.29.29 仍曾返回旧 NS；223.5.5.5 一轮仍有数秒旧业务缓存；本机不绑定 IP 的普通访问仍走原站但响应和 TLS 正常。部分 8.8.8.8 UDP 查询在本机超时，不将超时当作解析已通过。最终时间和逐项结果在 `dns-authoritative-after.json`、`public-dns-after.json`、`public-http-after.json`；全网传播仍可能需要 0–48 小时，不能凭控制台或一个解析器判定全部完成。

已认证登录及 SSE 是后续真实会话验收项；真实付款、发信、付费生成不在本轮允许的验证范围。既有基础版范围为中国内地，本轮样本不构成全国多运营商或海外性能承诺。

本轮云 API、注册商和源站操作无剩余权限阻塞。没有请求用户额外登录阿里云。当前对话无法接管本机浏览器，不把用户已有官网会话视为可自动访问的验收凭据。

## 私有备份与凭据

本机工作区 `work/esa-onboarding/private/`（目录 0700、文件 0600）保存全部原 AliDNS 记录、完整 TXT 值、域名注册商查询、DNSSEC/DS、ESA 前后配置、证书元数据、原 Nginx 压缩快照、迁移计划、比对结果和 HTTP 检查。此目录位于应用仓库之外，不提交 Git。

复用现有 `work/aliyun-wb/operate.py provider` 和私有连接引用 `.secrets/collaboration/connections.json`；不在本文复制 AccessKey、Secret、TXT 验证值、证书私钥或个人注册资料。Workbench 会话凭据只在本机既有安全位置加载。

## 回退

1. **优先回退代理**：在 ESA → DNS → 记录，把根域与 www 改为“仅 DNS”，保留原 ALB 值。这样已使用新 NS 的客户端仍可直接访问原站。检查两个权威 NS 的答案及 HTTPS；注意已有边缘 DNS 缓存不会立即消失。
2. **需要回退托管时**：先完成上一步，再在阿里云域名控制台的“DNS 服务器 / Nameservers”恢复 `dns17.hichina.com`、`dns18.hichina.com`。也可使用 Domain `SaveBatchTaskForModifyingDomainDns`，`AliyunDns=false`，显式传这两个 NS。核实任务成功及 `.com` 父域 NS，不删除 ESA 区和旧 AliDNS 区，覆盖传播期间两边请求。
3. 原 DNSSEC 为关闭，无旧 DS 需要恢复。不要在传播期间直接添加新 DS；以后启用须另走完整 DNSSEC 链验证。
4. 如需回退源站 IP 兼容配置，先确认代理关闭并考虑尚未过期的边缘连接。逐台比较现配置与本次最终快照，确认没有同事后续变更，再恢复 `/var/backups/qf-esa-20261204/nginx.before.conf`，运行 `nginx -t -c /etc/nginx/qf-singer-us-origin-v1/nginx.conf`，通过后 `nginx -c /etc/nginx/qf-singer-us-origin-v1/nginx.conf -s reload`。不要重启 Java 或 worker，不覆盖同事新配置。
5. 复查首页/API/媒体 Range、邮箱 DNS、回调域名解析。不能通过伪造付款成功、发送测试邮件或付费生成来做回退验收。

## 官方依据

- [NS/CNAME 接入方式转换](https://help.aliyun.com/zh/edge-security-acceleration/esa/user-guide/convert-dns-setup)
- [NS 接入与传播验证](https://help.aliyun.com/zh/edge-security-acceleration/esa/getting-started/add-your-website-to-esa)
- [ESA 修改回源请求头](https://help.aliyun.com/zh/edge-security-acceleration/esa/user-guide/modify-outgoing-request-header)
- [ESA 源站防护及 IP 清单确认](https://help.aliyun.com/zh/edge-security-acceleration/esa/user-guide/origin-protection)
- [Nginx realip 信任链和递归行为](https://nginx.org/en/docs/http/ngx_http_realip_module.html)

## 中国大陆专项验收（2026-12-04 02:02 PST）

本轮只读验证，没有变更境外配置、生产数据或应用版本。权威 DNS 100/100 通过；普通系统解析和绑定实际 ESA 节点两轮各 17 项状态/TLS 验证通过。普通访问现已返回 Server: ESA。页面入口、公开 API、封面、音频 Range 正常；静态脚本命中缓存，动态接口 no-store。114 DNS 返回的其他节点 HTTPS 也通过。

判定：加速基础链路通过，全业务验收尚未完成。阿里/114 DNS 已指向 ESA；腾讯 DNS 根域仍返回旧美国源站，www 已返回 ESA。登录、个人歌曲、实际创作及登录后 SSE 缺可用的已认证官网验收会话；未发送短信或触发付费生成，403 邀请码门禁不算业务成功。需要在有访问权限的官网会话中补验，不需要阿里云管理员登录。

本轮私有证据：china-acceptance-dns.json、http-china-acceptance.json、http-china-acceptance-edge.json、china-acceptance-extra-edges.json。公共 DNS 查询不等同于全国多运营商终端测速。

## ESA-20261204-01 接入收尾

2026-12-04 02:23（PST）采样。注册商、两个 `.com` 父域服务器和 ESA 控制面均确认新 NS 为 `rainier.ns.atrustdns.com`、`michigan.ns.atrustdns.com`，父域委派 TTL 172800 秒，DS 无记录。新旧四个权威服务器 100/100 检查通过。ESA 保留 20 条记录，其中根域和 www 代理开启，其余仅 DNS。旧 AliDNS 的 25 条记录与切换前的记录 ID 和业务值一致。抽样的 `login` MX 均为优先级 1 `mx01.dm.aliyun.com`，SPF、DKIM、DMARC 与其余业务记录通过权威比对。

| 查询对象 | NS 结果及 TTL | 根域 A 结果及 TTL | www 结果及 TTL |
| --- | --- | --- | --- |
| ESA 两台权威 | 新 NS，3600 秒 | `113.96.140.99`、`113.96.140.100`、`113.96.181.22`、`113.96.181.43`，60–180 秒 | `113.96.181.12`、`113.96.140.97`、`113.96.140.106`、`113.96.140.107`，180 秒 |
| 旧 AliDNS 两台权威 | 旧 NS，86400 秒 | 美国 ALB `43.112.127.109`、`47.85.92.28`，600 秒 | 原 ALB CNAME，600 秒 |
| 腾讯 `119.29.29.29` | 旧 NS，3600 秒 | 原 ALB 两个 A，548 秒 | 原 ALB CNAME 600 秒、终端 A 60 秒 |
| 腾讯 `182.254.116.116` | 新 NS，3600 秒 | ESA `113.96.*` 地址，180 秒 | 原 ALB CNAME 600 秒、终端 A 60 秒 |
| 阿里 `223.5.5.5` | 新 NS，2283 秒 | ESA `113.96.*` 地址，180 秒 | ESA `113.96.*` 地址，180 秒 |
| 114 DNS `114.114.114.114` | 新 NS，1851 秒 | ESA `122.228.243.*`、`117.68.90.163`，606 秒 | ESA `117.68.90.166`、`122.228.243.*`，606 秒 |
| Cloudflare `1.1.1.1` | 新 NS，3600 秒 | `220.181.141.186`，60 秒 | `220.181.141.159`，180 秒 |
| Google `8.8.8.8` | 本轮超时 | ESA `113.96.*` 地址，180 秒 | ESA `113.96.*` 地址，180 秒 |

腾讯样本中出现旧 NS 和旧业务记录，也观察到新 NS、根域新 A 与 www 旧 CNAME 并存。新权威配置和父域委派一致，旧答案来自递归缓存继续使用原委派或原记录的过渡期行为。旧区作为过渡与回退保留；下一复查窗口为 12 月 4 日 03:30 PST（北京时间 19:30），检查两台腾讯解析器。如果仍有旧委派，在 12 月 6 日 01:16 PST（北京时间 17:16，距父域变更约 48 小时）复查两个父域、腾讯两个端点和所在网络，届时若继续返回旧答案，带查询时刻和 TTL 向解析服务方定位。TTL 是回答当时的值，同一解析 IP 可能有不同缓存节点，不能据此保证所有地区同时生效。[阿里云 DNS 服务器变更说明](https://help.aliyun.com/zh/dws/user-guide/modify-dns-server)

02:30 PST 再查，腾讯 `119.29.29.29` 仍见旧 NS，TTL 3473 秒；根域仍是旧 ALB，TTL 98 秒；www 返回旧 ALB CNAME，TTL 600 秒。腾讯 `182.254.116.116` 的两个域名均已返回 ESA A 记录，TTL 60 秒，NS 为 ESA，TTL 3150 秒。补充证据为 `closeout-20261204-dns-tencent-recheck.json`。

测试 C 独立采样确认腾讯旧缓存，官网根域经 ESA 返回 200、www 返回 301。公开歌曲 `Range: bytes=0-65535` 返回 206、`Content-Range: bytes 0-65535/4332692` 及 65536 字节。独立回执为工作区 `work/esa-onboarding/qa-c/ESA-20261204-01-C/report.txt`。

登录后验收在原生 Safari 进行。账户页已加载并显示 `Log in / Sign up`，等待用户在同一标签页完成登录。账户列表、个人歌曲实际播放、一次创作及 SSE 终态分别登记；公开接口和未登录门禁检查只作为排障基线。使用已有明确的测试额度，若只能用付费额度，先核实并报告最小报价。

两台美国 API 的实际运行 JAR 均为 `US-short-cover-bf6d489a/app.jar`，对应源码 `bf6d489adbfccb048ef8a0d7df0805b6b80c4a11`。Nginx 现役配置哈希与接入后快照一致。ESA 与 Nginx 的回源读超时均为 180 秒，ALB 配置为空闲 15 秒、请求 60 秒。匿名事件请求通过边缘与直连源站均返回原有 `403 INVITE_REQUIRED`；已认证 SSE 仍需独立验证。

运行版本的 `useAgentConversation.ts` 在创作提交的响应到达后关闭 SSE，并通过轮询跟进异步音乐任务。此前能看到音乐任务结束的页面结果不足以证明终态由 SSE 传送。此问题交全栈 A 在隔离分支修复，由测试 C 回归。新写歌词可走 Agent 本次报价 0 积分的路径，仍须核对页面报价；完整音乐生成单独看当前会话的实时报价和测试额度。

修复及回归已完成本地集成。SSE 会在排队后继续观察，支持刷新恢复、按最新游标续连和连续异常时的有界轮询回退，旧提交响应不会覆盖已收到的终态。C 独立回归 68 项通过。以当时生产 SHA 为基础重建的候选 `c0a72cdd3f4c0f28bb058cae70d42a5e26870abe` 通过前端 1,621 项测试、构建和隔离 MySQL 的 Maven `verify`；JAR SHA-256 为 `fbbe55cd4dcbaed663bc414521e0e59527a73af9b294af482c9d9e824b8b0b89`。

用户告知同事正在部署，主对话暂停上传、推送和线上切换。以上是交接前的验证结果。交接后先重新获取 A/B API、唯一 B Worker、站点静态入口和 ALB 的现役指纹，再基于同事实际部署版本生成只含本项修复的候选。首次发布预检已确认两节点的 `/agent` HTML 由 API JAR 提供，`/assets/` 由 Nginx 独立目录提供，须先对两端补齐并校验对应内容寻址资源。现役后端与本机重建制品存在字节差异，后续发布前须对新基线重新核对差异。原营销页面覆层和历史静态资源纳入备份与回退。

本轮 DNS 及控制面原始证据保存在既有私有目录，文件分别为 `closeout-20261204-dns.json` 和 `closeout-20261204-control-plane.json`。任务分工、缺陷、提交及证据索引见[协作台账](collaboration/ledger.md)。

2026-12-04 02:49 PST，在用户已登录的 Safari 官网会话中确认 Google 登录、我的音乐列表和实际播放。抽样歌曲时长 03:27，进度从 00:04 前进到 00:29，随后暂停成功。创作任务及 SSE 终态等待发布交接。

## ESA-20261204-02 中国大陆静态资源优化

2026-12-04 06:36 PST 完成上线和复测。继续使用 ESA 站点 `192562614474880` 的基础版。仅根域和 www 的中国大陆 GET/HEAD 请求匹配此次规则，带查询参数的请求使用原来的缓存策略。

| ESA 配置位置 | 规则和实际行为 |
| --- | --- |
| 规则 → 缓存 | `qf-cn-verified-browser-cache`（`533701333153792`）仅匹配 12 个已核对内容哈希的 JS/CSS。缓存键含客户端所属国家，边缘 TTL 沿用 86400 秒，源站异常时允许使用已缓存的过期文件。 |
| 规则 → 转换规则 → 源站到 ESA | `qf-cn-versioned-success-cache-control`（`533702086037504`）仅在上述文件获源站 HTTP 200 时加入 `Cache-Control: public, max-age=86400, immutable`。灰度发现直接覆盖浏览器 TTL 也会影响 404，现役规则按响应状态处理。 |
| 规则 → 缓存 | `qf-cn-public-small-assets`（`533701672884224`）缓存首页引用的 4 个公开品牌图标和脚本。无源站 TTL 时边缘缓存 300 秒，浏览器遵循源站，错误响应不进入边缘缓存。 |

两个域名、两个 ALB 地址共 64 项文件哈希核对通过，与 `a8eed46a` 制品一致。深圳最终 44 项请求和美国 3 项对照请求通过。深圳抽测的 12 个版本化文件均命中，404 绕过缓存，13 项首页、账户、公开 API、支付入口、OAuth 回调或媒体重定向保持 `no-store`。签名音频 Range 为 206 和 4096 字节，移除签名后为 403。公开品牌资源在同一抽样节点的首字节中位数从 1.197 秒降至 0.235 秒。美国对照沿用原策略。登录、支付入口采用匿名 GET 核对。

原 DNS、回源、压缩、网络优化和分层缓存的控制面快照已比对。腾讯两个 DNS 抽样端点均返回 ESA 的新 NS，个别根域或 www 答案仍为旧 ALB，旧记录 TTL 样本为 600 秒，继续保留旧区供传播和回退。06:01–06:31 PST 的 721 项 ESA 请求中没有 5xx。此前偶发错误已提交 `000EASXDA7`，阿里云判断与从大陆节点回美国源站的跨境链路有关。

回退浏览器缓存时，先停用 `qf-cn-versioned-success-cache-control`，再停用 `qf-cn-verified-browser-cache`，让请求恢复使用原缓存键。已下载的版本化资源在浏览器内按既有 TTL 自然到期。公开品牌边缘缓存可单独停用 `qf-cn-public-small-assets`。以后如需为新制品启用同样的浏览器策略，同步更新两条版本化规则的文件清单。验收摘要、带时间戳的实测和修改前备份分别见工作区 `work/china-origin-followup/static-caching-20261204/acceptance.json`、`confirm-shenzhen.json`、`confirm-us.json` 和 `before.json`。

## ESA-20261204-03 纽约访问链路优化

用户要求立即优化纽约访问。2026-12-04 09:23:11 PST（17:23:11 UTC），通过 `UpdateSiteCoverage` 将站点 `192562614474880` 从 `domestic` 切为 `global`，控制面返回 active。原因是原区域仅分配中国内地节点，纽约请求也解析到 `220.181.141.*` 并经过国内边缘；调整后纽约抽样接入 `155.102.130.*` 的美国节点（响应头 `us37`）。

此次只修改加速区域。套餐仍为 `basic`，实例仍为 `esa-site-bzot0yufxerk`，没有购买套餐或增值功能。缓存、安全、TLS、压缩、回源及动态绕缓存规则全量比对一致。20 条 DNS 业务记录的值和开关保持一致，仅根域/www 的更新时间由平台更新；源站防护现用及最新 IP 清单均未改变（IPv4 146 段、IPv6 105 段）。没有发布 JAR、修改数据库或重启应用。

### 纽约复测

从纽约 DigitalOcean、Contabo、MASSIVEGRID 三个网络，使用 Globalping 公共 HTTPS 测点检查，同一域名、同一公开页面和版本化脚本：

| 请求 | 优化前 | 优化后 |
| --- | --- | --- |
| 根首页 HTML，优化前两轮、优化后三轮，每轮 3 个请求 | 1289–3291 ms，中位数 1765.5 ms | 93–902 ms，中位数 293 ms，降低约 83% |
| 主脚本 `/assets/index-GDnQA0PW.js`，优化前 3 个、优化后 6 个 HIT 样本 | 834–946 ms，中位数 927 ms | 56–1291 ms，中位数 195 ms，均命中美国边缘缓存 |

上表为包含 DNS、TCP、TLS 和下载的独立 HTTP 请求耗时，不是整页渲染时间，也不代表登录、创作或连续播放完整链路。切换后的早期采样仍有个别请求使用旧国内 DNS 答案；各递归缓存需要按 TTL 更新，不能保证所有访客立即切换。存在网络建连抖动，保留全部样本而不只记录最快值。最后一轮首页、主脚本和匿名状态接口共 9 个请求均解析至美国边缘；主脚本的一次 1291 ms 样本中 TCP 建连占 1008 ms，首字节等待仅 22 ms，未将该慢样本剔除。

首页返回 200，与变更前正文一致，保持 `Cache-Control: no-store` / `DYNAMIC`。匿名状态接口仍为原有 `403 INVITE_REQUIRED`，正文一致且 no-store；这只验证匿名门禁没有变化，不作为已登录业务成功的证据。www 保持原 301 且 no-store，缺失脚本保持 404 / BYPASS。

### 国内回归

广州和长沙的中文首页均返回 200 / DYNAMIC / no-store；上海和广州的主脚本均返回 200 / HIT。静态缓存样本耗时分别为 353 ms 和 71 ms。现有中国内地专项缓存规则未变；以上只是抽样，不等于全国运营商性能承诺。

### 本次备份和回滚

完整变更前后快照、控制面回执、DNS/规则一致性核验、原始拨测结果和摘要保存在 `/Users/itit/Documents/CodexBuilds/CheerfulMusic/operations/new-york-20261204/`，目录权限 0700、敏感快照权限 0600，不提交仓库。授权通过已有本机私有凭据加载，没有复制密钥到源码。

回滚仅需把该站点 Coverage 恢复为 `domestic`。`rollback.json` 记录原参数；`rollback-coverage.py` 已准备并通过语法检查，执行前会核对站点名、套餐实例和当前 global 状态，避免覆盖后续变更。本次没有执行回滚。只恢复区域无需改 DNS 记录、缓存规则、应用或数据库；回滚后同样需要等待 DNS 缓存更新。


## ESA-20261204-04 中国大陆入口缓存补齐与静态回源收敛

用户在查看具体更新和回退清单后明确要求“立即优化”。2026-12-04 10:39:15 PST，补齐当前线上现代浏览器入口 JS/CSS 的缓存规则；10:44:24 PST，将多级缓存从 `edge_regional` 切为 `edge_smart`。继续使用站点 `192562614474880` 的 basic 套餐，global 区域保持开启，未订购增值功能。

### 配置与内容核验

- `qf-cn-verified-browser-cache`（`533701333153792`）和 `qf-cn-versioned-success-cache-control`（`533702086037504`）的版本化文件清单由 12 项扩为 14 项，新增 `/assets/index-GDnQA0PW.js`、`/assets/index-Ci0RrUxt.css`。原文件保留，国家、域名、GET/HEAD、完整 URI 匹配和 HTTP 200 限制均保留。
- 两个新增文件的根域/www 完整正文 SHA-256 一致，变更前均无明确的浏览器 Cache-Control。JS 为 `1806a8e6487dba2c8296caef88fa083a049ae7464cadc27373484b1035edc7db`，CSS 为 `0d664c769a12fbbed9c8bc5d6fe8d2e2af12ad295bea24796923fbcd9b6dd8ca`。压缩响应合计约 160 KB，正常重复访问可按 `public, max-age=86400, immutable` 复用浏览器缓存。
- 未将当前 legacy 入口加入本轮增量清单。该入口一次未命中的响应额外携带 `SERVERID`/`SERVERCORSID`，留待单独核对；没有删除 Cookie、关闭 WAF 或改变登录相关策略。
- 第一阶段全量站点功能比较，仅上述两条规则的文件清单变化。首轮冷请求在北京、郑州复现 `525 / proxy-status: esa; error=tls_timeout`，定位到国内区域上层缓存回美国源站。错误响应没有获得 immutable，后续复测仍保留异常记录。
- 将区域上层缓存改为靠近源站的智能缓存层，避免每个国内区域分别建立跨境源站 TLS 连接。该模式属于基础版现有能力；动态绕缓存规则、回源 Host/SNI/证书校验、套餐及智能路由付费开关保持原值。[多级缓存说明](https://help.aliyun.com/zh/edge-security-acceleration/esa/user-guide/multi-level-cache)
- 根域/www 的两个新增文件共 4 个 URL 已完成即时预热，任务 `1782003015876615`，四项状态均为 Complete / 100%。

### 验收与边界

本轮不更换应用 JAR 或写入业务数据。公开首页、账户页、歌单读取及匿名门禁按只读请求核对；匿名 403 仅验证门禁，不视为登录业务通过。Globalping 返回的 JS 正文可能截断，完整文件指纹以变更前四次完整 HTTP 下载为准。未将合成 HTTP 请求时间表述为整页可交互或音频起播时间。

### 复测结果

2026-12-04 11:00:50 PST 完成专项验收。八城测点为北京、上海、广州、成都、郑州、武汉、长沙、西安，覆盖电信、联通和移动的城市/ASN 组合。最终两份入口文件 16 次请求均为 HTTP 200，全部获得 `public, max-age=86400, immutable`；15 次边缘 HIT、1 次 MISS。四次完整下载再次确认根域/www 的文件 SHA-256 与变更前一致。

| 最终请求组 | 有效响应 | 单请求中位数 | 最大值 |
| --- | --- | --- | --- |
| 新主 JS，八城 | 8/8 HTTP 200 | 175.5 ms | 618 ms |
| 新 CSS，八城 | 8/8 HTTP 200 | 85.5 ms | 449 ms |
| 新查询键主 JS，北京/上海/郑州 | 3/3 HTTP 200 | 920 ms | 1297 ms |
| 新查询键 CSS，北京/上海/郑州 | 3/3 HTTP 200 | 1046 ms | 1313 ms |

最后一组新查询键用于检查首次回源/填充，六次响应的 Via 均出现美国 `l2us4` 上层，未再出现 TLS 错误。北京、上海此前带参主脚本样本为 6431/6434 ms，最后同城市/ASN 样本为 612/920 ms。以上不是严格固定物理探针的 A/B 测试；同组请求可以共享上层缓存，不能把六次客户端请求视为六次独立源站 TLS 握手。保留了传播阶段慢请求、525 和 DNS 失败，没有从原始记录剔除。

北京、上海、广州的中文首页、账户页、公开歌单及匿名门禁共 12 项均保留 no-store；匿名门禁仍为原有 403。带查询参数的 JS 不获得本轮 immutable，纽约 JS/CSS 对照也不匹配中国大陆专项规则。根域/www 新资源的缓存头通过；北京缺失文件最终复测为 404 / BYPASS。期间复现的 525 同样 BYPASS，未获长期缓存。

全量站点功能最终比对，只变化两条规则的文件集合和多级缓存模式；其他缓存、安全、回源、TLS、压缩、网络优化等设置保持原值。最终状态 active / global / basic。没有打开按量付费智能路由或购买新产品。现役发布脚本未改；今后每次应用发版仍须同步版本化清单并核验缓存头，本轮没有将清单自动接入该发布脚本。

验收结构化摘要为本轮 `acceptance.json`，逐点记录为 `http-samples.csv`，原始阶段结果及四项预热回执一并保留。这次低峰合成样本不能替代全国高峰或真实登录、创作、播放链路验收。

### 备份与回退

本机证据位于 `/Users/itit/Documents/CodexBuilds/CheerfulMusic/operations/latency-optimization-20261204/execution-20261204T183752Z/`，配置快照和原始拨测结果权限为 0600，目录为 0700。执行前重新核对两条完整配置、首页正文及文件指纹，执行后比较全部站点功能，避免覆盖同事变更。

两条规则的原始表达式保存在上级目录 `cache-update-plan.json` 的 rollback 项；智能缓存原模式和条件记录在本轮 `tiered-rollback.json`。恢复前先比对当前设置，保留后续同事变更；仅恢复本次修改项。浏览器已下载的不可变文件可保留至 24 小时 TTL 到期，不能通过恢复 CDN 规则清除客户端缓存。内容哈希文件名不得复用为不同内容。
