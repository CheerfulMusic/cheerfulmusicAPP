# 广场歌单及栏目恢复

网页版展示原有五组歌单及风格预置曲目。后台正式发布的配置优先；已发布的空栏目和关闭栏目不自动恢复预置内容。版本 0 的接管前快照和草稿不作为正式发布输出。广场轮播对所有访客统一读取正式发布主名单，旧 `publicItems` 仅保留在历史数据中，不再参与展示；不放宽私人歌曲或未公开作品的查询条件。

## 单条过期录音引用修复

公开读取继续精确匹配歌曲版本，不自动追随新录音。后台新增 `POST /api/admin/placements/{key}/repair-reference`，要求操作者同时拥有内容编辑和发布权限，并沿用后台登录及 CSRF 校验。

修复在同一事务中校验草稿修订号和发布版本：旧录音引用必须已不可用，新录音必须属于同一歌曲且已公开；创建新的栏目发布记录，保留所有旧发布历史，草稿仅替换匹配的单条旧引用，其他未发布改动保留。请求 UUID 可重试；并发修改、仍可用的旧版本或不可见的新版本均拒绝。

### 《雾》的待执行修复

只准备和本地验证，本次不调用生产写接口。以后获得上线授权并发布包含修复接口的后端后：

1. 读取并备份 `/api/admin/placements` 和 `/api/admin/placements/discover.featured/releases`，重新确认当前修订号、当前发布版本及旧引用。
2. 确认歌曲 `d187fc6e-6e61-415e-ad6b-c3279cb8eaa9` 的 v3 仍不可用、v4 仍公开可用。若情况变化，重新审核，不能盲目执行。
3. 通过当前后台会话和 CSRF 提交以下请求。两个版本号取刚读取的值，`requestId` 生成一次后保留，重试使用同一个 UUID。

```http
POST /api/admin/placements/discover.featured/repair-reference
Content-Type: application/json
X-CSRF-TOKEN: <当前后台会话的 token>

{
  "expectedDraftRevision": <刚读取的草稿修订号>,
  "expectedPublishedVersion": <刚读取的发布版本>,
  "requestId": "<本次修复的 UUID>",
  "songId": "d187fc6e-6e61-415e-ad6b-c3279cb8eaa9",
  "fromVersion": 3,
  "toVersion": 4
}
```

4. 核对公开栏目输出中的《雾》为 v4，其他顺序、曲目、封面不变；核对原发布历史仍在，未发布草稿未被整份覆盖。失败时先检查最新状态，不重放旧修订号或直接改写数据库历史。

本修复无建表或自动数据迁移。部署代码本身不会执行上述栏目数据修复。
