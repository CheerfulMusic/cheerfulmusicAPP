# 音乐任务人工复核

音乐供应商已经返回编号、但仍未交付音频的工单，自动查询上限为 180 次。默认从已受理回执起查询 30 分钟，连续失败 6 次也会暂停。时限及连续失败数沿用 `qingfeng.generation.review-after-minutes` 和 `qingfeng.generation.max-query-failures`。重启继续使用持久化的尝试记录。旧任务缺少确认时间时使用最近提交时间，没有提交记录时使用任务创建时间。

停查后 `generation_task` 保留 `SUBMISSION_UNKNOWN`、原账户、原供应商编号及已扣积分。`next_attempt_at` 为空，原有 worker 的定时扫描也不会再次领取。所有代办在原编号下完成。仍无法证实供应商已交付或明确失败时继续保留工单和原额度。

## 值班步骤

1. 核对所有接收 `music.query.due` 和执行音乐查询的 worker 均已切到本提交或包含本修复的版本。混合版本期间只查看待办。核对主写库、活动 API 及其 `qingfeng.operations.enabled=true`。使用受控的运营入口和既有 `administrator` 角色登录。紧急维护期间使用独立受控的运营入口，公共创作域名仍沿用维护规则。
2. 在已登录后台的同源会话读取 `GET /api/admin/music-receipts`。每页最多 50 项。下一页使用 `?after=<本页最后一条 taskId>`。在工单中记录任务 `taskId`、账户 `account`、原编号 `providerTaskId`、原时间 `updatedAt` 和本次操作的 UUID。核对供应商控制台原记录，确认所选任务。需要再次查询时才执行下一步。
3. 在该运营会话读取 `GET /api/admin/session` 的 `csrfToken`。使用 `POST /api/admin/music-receipts/<taskId>/query`，请求头为 `Content-Type: application/json` 及 `X-CSRF-TOKEN`，正文使用下列字段。此调用仅授权 worker 向原账户查询原编号一次。返回 `REQUESTED` 时保存回执。响应丢失时按原 UUID 和完全相同的正文重放，`ALREADY_REQUESTED` 表示已登记。403 时核对当前 staff 身份和 CSRF，409 时刷新列表并核对记录。确认仍需新的人工查询时使用新 UUID、最新 `updatedAt`。

```json
{
  "requestId": "<本次UUID>",
  "providerTaskId": "<待办中的原供应商编号>",
  "updatedAt": "<待办中的原时间，保留全部小数及 UTC 标记>"
}
```

4. 操作写入 `ops_access_audit` 的 `REQUEST_QUERY` 和 `generation_attempt` 的 `MANUAL_QUERY`。核对这两处、实际 `QUERY` 及作品状态。拿到音频后进入原 `SAVING` 归档流程，并按原权限试听。查询失败、仍在执行或进程中断时，任务重新停查。保留未决单和原扣费，继续用原编号联系供应商。账务人员仅在证实终态后按既有对账流程处理。
5. 回退应用前先停止安排新的人工查询，等 `MANUAL_QUERY_REQUESTED` 的任务清零并记下所有未核实工单。保持订单、积分和作品数据库。停查状态和原编号可由早期版本读取。恢复新版本及全部查询角色后，继续从本手册第一步核对。已有值班账号、同源会话、每个写节点、查询/归档及作品读回必须在批准窗口用受控工单验收。
