# 歌词云端兜底与本地验证

本次只开发和验证本地代码。没有部署、重启线上或日常本地入口，也没有对生产数据库执行迁移或数据更新。专用字幕通道需要用户提供私有配置后完成真实验收；在此之前不能将“适配器测试通过”描述成“新歌自动兜底已经测通”。

## 处理顺序

1. 音频成功归档并提交事务后，将同一任务的每个音频版本登记为 `PREPARING`。登记异常不改变音乐生成成功状态，后台扫描可恢复登记。
2. 冻结 `generation_task.lyrics`、音乐供应商、音频版本和兜底通道身份。后续编辑草稿或更换供应商不改变历史任务的输入。
3. KIE 音频先取原生时间轴。有可用时间轴时不请求豆包。未来官方 Suno 等其他供应商的任务号不会发送给 KIE。
4. 没有可用原生结果时，有原稿先打轴；质量不合格才识别实际演唱顺序，再至多补打轴一次。最多两次打轴、一次识别，不扣用户积分或改写次数。
5. 检查完整原文覆盖、重复段落、有限数值、时间顺序和音频时长。只组合实际词边界，不把缺失时间平均分摊。识别错字、无法恢复原稿或缺少可靠原稿时进入 `REVIEW`，不改写用户歌词。
6. 只有通过验证的结果写入音频版本时间轴；广场和我的音乐读取同一版本。被删除、旧请求或已就绪的版本不接收迟到覆盖。

## 恢复与预算

`V50__lyrics_fallback_candidates.sql` 增加冻结输入、通道身份、阶段计数和私有候选表。每次外部请求前先登记意图；收到任务号后立即保存。重启只查询已有任务号，提交结果未知且无任务号时停止，不自动再次提交。

默认每日最多 40 次准备请求，且付费音频累计最多 7200 秒，每次重新打轴或识别均重新累计时长。超过预算保持排队。单次限制 20 分钟、10 MB，需要已登记的音频时长。旧音频没有时长时不付费提交，需先用可信的媒体元数据补齐。每日调用数包含原生取轴请求，这是保守的请求上限，并非费用账单。

候选表不由公开接口提供。公开歌词接口仍检查发布状态、具体版本、隐私和删除状态。播放器分别显示准备中、读取失败、待校验等状态，不把网络或权限错误显示成“暂无歌词”。

## 通道配置

默认仍为原有 `kie` 通道，自动调度默认关闭。所有凭证只写入忽略提交的本机私有配置，不写入本文件或 Git。

专用服务的私有配置键：

```properties
qingfeng.lyrics.preparation.fallback-provider=doubao-subtitle
qingfeng.lyrics.preparation.doubao.app-id=
qingfeng.lyrics.preparation.doubao.access-token=
```

需要同时具备 **音视频字幕生成（唱歌识别）** 和 **自动字幕打轴** 权限。这是 `openspeech.bytedance.com` 的专用服务，不能用方舟 API Key 代替。凭证准备好后，另行在隔离测试进程传入配置文件路径。

只有完成验收并明确授权未来运行时，才考虑设置：

```properties
qingfeng.lyrics.preparation.enabled=true
qingfeng.lyrics.preparation.scheduler-enabled=true
qingfeng.lyrics.preparation.daily-limit=40
qingfeng.lyrics.preparation.daily-audio-seconds=7200
```

启用前必须确认 V49、V50 表结构已具备。日常 `scripts/start-main.ps1` 继续关闭后台调度和本地迁移。本次不修改该入口。

方舟实验通道为 `fallback-provider=ark`，复用 `qingfeng.providers.ark.api-key`，模型为 `doubao-seed-2-1-lite-260915`。现阶段实验结果强制进入 `REVIEW`，没有开放自动发布开关，不作为已验收的生产兜底。

## 2026-11-18 方舟实测结果

使用本机音频副本和此前已有的校对时间轴比较，不生成新歌，不改变原歌曲：

| 歌曲与阶段 | 匹配的原句 | 起唱时间差中位数 | 最大时间差 |
| --- | ---: | ---: | ---: |
| 风夜行，首次打轴 | 41/41 | 2.82 秒 | 6.45 秒 |
| 风夜行，修正提示后的第二次打轴 | 41/41 | 0.75 秒 | 2.97 秒 |
| AFTER MIDNIGHT，首次打轴 | 46/47 | 1.385 秒 | 5.17 秒 |

风夜行的盲识别还出现了古风用词错字。以上差值是与既有校对版的比较，不是对所有歌曲准确率的统计，不能据此承诺其他歌曲效果。结论是暂不采用方舟通用音频模型直接自动发布歌词时间轴。

真实模型响应 ID、原始候选和用量保存在本机忽略目录 `.cache/doubao-lyrics`。隔离 H2 测试通过真实 GET 查询复用已保存的两个响应 ID，验证结果进入 `REVIEW`、候选保存成功、原稿不变且不新增付费提交。

## 验证入口

常规回归：前端 `npm test`，后端针对歌词准备、两个新适配器、时间轴质量和原有播放链路执行 `mvn verify`。测试数据源为 H2 内存数据库，夹具更新前明确检查 URL，不连接主库。

真实服务测试类为 `DoubaoLyricsLiveLocalTest`，默认跳过。仅当显式设置 `QF_DOUBAO_LYRICS_LIVE=true` 时运行：

- `QF_DOUBAO_LYRICS_CHANNEL=ark`：只查询已保存的方舟结果并验证隔离库拦截，不提交付费请求。
- `QF_DOUBAO_LYRICS_CHANNEL=subtitle`：使用私有配置和歌曲副本实测专用服务；每次提交意图与任务号另存私有检查点，测试中断后复用任务号。意图存在但没有任务号时拒绝再次提交，需核实服务端状态。
- `QF_DOUBAO_LYRICS_ROOT`：项目主目录；`QF_DOUBAO_LYRICS_OPS`：本次忽略的验证目录。
- `QF_DOUBAO_LYRICS_PRIVATE_CONFIG`：含上述专用服务凭证的私有文件路径。

专用服务的真实结果和权限尚待验证。当前 Docker 引擎未运行，因此本轮数据库回归使用 H2 的 MySQL 模式，不能描述为真实 MySQL 迁移验收。

官方协议参考：[方舟音频理解](https://docs.volcengine.com/docs/ark/audio-understanding?lang=zh)、[查询方舟响应](https://docs.volcengine.com/docs/ark/list-model-responses-api?lang=zh)、[专用唱歌字幕](https://docs.volcengine.com/docs/doubao-voice/audio-video-sub-title-gene-ration?lang=zh)、[自动字幕打轴](https://docs.volcengine.com/docs/doubao-voice/automatic-sub-title-typing?lang=zh)。
