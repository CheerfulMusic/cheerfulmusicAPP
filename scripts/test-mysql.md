# Windows 隔离 MySQL 测试

七组财务 MySQL 测试必须使用全新的隔离实例与空库，不能继承日常版数据源，不能对生产库执行测试夹具。缺少 `P0_*_MYSQL_*` 参数时测试会主动失败；不要通过跳过测试绕过门禁。

`prepare-test-mysql.py` 使用 MySQL 8.0.46，在指定的物理 D 盘缓存目录生成 v2 cohort 清单、随机测试账号和私有连接文件：

```powershell
python -m pip install 'PyMySQL[rsa]' --target D:\qf-test\tools --cache-dir D:\qf-test\pip-cache
$env:PYTHONPATH='D:\qf-test\tools'
python scripts/prepare-test-mysql.py --cache D:\qf-test\.cache --mysqld D:\tools\mysql-8.0.46-winx64\bin\mysqld.exe
```

使用前确保 23316、57346 未被占用。脚本不读取 `.secrets`，不连接 13306，不修改或删除已有实例。两个新实例只监听 127.0.0.1，分别用于财务和兼容性测试，数据、日志与临时目录均在指定的 D 盘目录。每个财务测试账号仅有其独立库权限，锁监测账号仅有 PROCESS 和该测试库 SELECT。清单与私有连接文件不要提交或输出到公共日志。

运行测试的入口应调用现有 `release_gate.load_isolated_backend_cohort(cache, manifest)`，校验 UUID、实际数据目录、版本、空库和权限后，将返回的环境变量仅传给本次 Maven 子进程。不能从日常配置推导测试连接。后端构建目录应位于该缓存目录的父目录下，以便 `LocalFinancialCohort` 验证实例目录来源。

先运行完整 `npm test` 和前端发布构建，再在匹配的 D 盘后端副本运行完整 `mvn verify`。设置 `QF_TEST_SHARE_FFMPEG` 为真实 FFmpeg 路径，以实际覆盖视频导出；同目录必须有 ffprobe。失败日志须使用 cohort 返回的秘密集合脱敏。用过的 cohort 不能复用，重跑须准备新的空库。

实例 PID、端口和目录记录在 `release-gate-cohorts/instances/<revision>/processes.json`。测试完成后，仅在核对 PID、命令行、目录及 UUID 均属于本次隔离实例后停止它们；保留数据和日志供排查，不操作其他 MySQL 服务。
