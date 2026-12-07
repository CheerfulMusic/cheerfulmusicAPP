# 后台歌曲管理

入口：运营后台「内容运营 → 歌曲管理」，路由 `#song-management`。

## 数据与权限

- 同一用户作品作为一首歌曲，详情展示它的可用录音版本；公开发行与栏目引用关联回原作品。已删除作品只展示管理记录，不开放音频下载。
- 运营上传和内置样曲分别收录，列表统一分页查询。列表不访问 OSS，不预签发全部歌曲地址。
- `SONGS_VIEW` 可读取全部歌曲（包括未公开作品）；`SONGS_DOWNLOAD` 可导出文件；`SONGS_PROCESS` 可创建/重试任务、核对时间轴；`SONGS_EDIT` 为资料编辑授权，现有素材修改仍受素材库编辑、发布权限及影响范围确认约束。
- 新权限仅通过显式模块迁移授予 `administrator` 角色，其他角色由员工权限页面配置。普通内容查看或编辑权限不隐含私有歌曲访问权。
- 歌曲管理使用后台身份授权，所有音频与封面经过对应 `/api/admin/songs/**` 接口。不会冒用创作用户登录、解锁下载或扣除用户积分。

## 下载与处理

已有原格式可直接下载，缺少的 MP3/WAV 手动准备后复用。WAV 转换版标记来源，不宣称提高原音质。下载前校验 HTTP 状态和文件类型，JSON 错误显示在页面，不保存为音频文件。

录音资源指纹与原始资源绑定，用户作品使用归档校验和，上传素材使用不可变存储对象标识。封面、展示名称变化不触发重复音频转换。时间轴任务另外保存提交时的歌词快照。

MP3/WAV 转换使用现有 FFmpeg。伴奏分离使用 Demucs 4.0.1 的 `htdemucs` 双轨模式，生成独立的伴奏、人声 WAV，可分别试听与下载。新文件存储至现有 OSS 导入音频目录，不覆盖原录音。

时间轴优先展示已有归档；缺少时由当前已配置的 `AudioTranscriptionProvider` 处理归档录音。只使用真实识别时间，按已有匹配规则核对原歌词；识别结果进入待核对状态，员工试听确认后才开放 TXT 下载。结果与录音、任务及歌词快照绑定，不直接改写用户现有时间轴。

## 数据库准备（本次仅本地隔离验证，未执行到生产）

新文件：`Qingfeng_AI_Music/qf-infrastructure/src/main/resources/db/operations/V12__song_management.sql`。

这是独立运营模块迁移，不改变主 Flyway V1–V87 的文件和校验和。后续获准部署时，由迁移账号按运营模块已有流程执行并记录版本，不由 API 账号或本地日常启动自动执行。

新增 `ops_song_audio_job` 和 `ops_song_audio_audit`。两台 API 所用账号仅需要：

| 表 | 必要权限 |
| --- | --- |
| `ops_song_audio_job` | SELECT、INSERT、UPDATE |
| `ops_song_audio_audit` | SELECT、INSERT |

角色授权迁移使用受控迁移账号，运行账号不需要新增 DDL、DELETE 或其他目录权限。OSS 沿用现有导入目录权限及 `qingfeng.oss.separate-import-writes=true`。

未准备新表时不自动建表，页面提示数据库准备尚未完成。日常本机仍关闭迁移、SQL 初始化、后台调度和支付。

## 分离进程与启动开关

单独创建 Python 3.12 虚拟环境，安装 `scripts/song-separation.requirements.txt`。CPU 环境先按 PyTorch 官方 CPU wheel 源安装对应版本的 torch/torchaudio，再安装其余依赖。所有虚拟环境、下载缓存、模型与临时输出放在专用磁盘；Windows 本地放在 D 盘。

在启用之前用一段本地授权音频执行一次：

```text
<venv>/bin/demucs --name htdemucs --two-stems vocals --device cpu --shifts 0 --out <staging>/smoke <test.wav>
```

Windows 执行文件为 `<venv>/Scripts/demucs.exe`。首次执行需要下载模型，先完成模型预热，再开放处理。

```properties
# 创建处理任务的 API 开关；默认关闭。
qingfeng.operations.songs.processing-enabled=true
qingfeng.operations.songs.separation-enabled=true
qingfeng.operations.songs.demucs-executable=/absolute/path/to/venv/bin/demucs
# 可只在其中一台服务上开启 worker，其余 API 共享任务记录。
qingfeng.operations.songs.worker-enabled=true
qingfeng.scheduling.enabled=true
```

FFmpeg/FFprobe 沿用 `qingfeng.video.ffmpeg` 与 `qingfeng.video.ffprobe`。worker 每实例一条处理线程，处理文件上限 128 MiB，分离录音时长上限 15 分钟、单次进程上限 30 分钟。模型缓存位于媒体 staging 的 `song-management/models`，输入与中间输出在任务结束后清理。

两台 API 通过唯一键去重、数据库锁认领和租约令牌发布结果；编码与第三方调用在事务之外。租约过期进入 UNKNOWN，不自动重做。已有第三方回执的时间轴任务可手动「核对识别结果」，只查询旧回执，不重新提交。

## 本地验证

- 后端使用独立 H2 内存库，测试不会连接生产库、执行生产迁移或写入真实业务记录。
- `SongManagementTest` 覆盖全部歌曲检索、权限拒绝、录音隔离、双节点并发、租约、时间轴核对、真实 FFmpeg 转换及文件响应。
- 管理端 `song-management.test.ts` 验证录音指纹、下载路径、中文文件名、拒绝 JSON 下载。
- Playwright 使用隔离的接口验证数据检查页面、版本切换、下载失败、时间轴核对、分离文件入口与移动端布局。
- 这些验证不代表部署或日常 8080 已更新；接入真实主库前须另外核对模块迁移、运行权限、分离模型和开关。
