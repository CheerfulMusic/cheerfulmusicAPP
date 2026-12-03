# Logto OSS 1.46.0 用户迁移适配器

此目录与 `batch-import-coordinator/` 同级。Python 3.10 或更新版本即可运行核心与离线测试。操作入口是 `import_session.open_import`，适用于冻结窗口内向已经核准的私有 Logto OSS 目标增建原 ID 账号。已有用户、源端禁用或删除、第三方登录身份、未知凭证或消费状态均可在结果中区分。遇到缺乏原子比较更新保证的存量账户，不覆盖其密码或 MFA。

## 目录与复验

保留以下相对位置。业务签收还须提供由业务库负责人独立取得的绑定摘要、来源及目标计数。

```text
migration/
  identity_projection.py
  verify_preserved_issuer.py
  batch-import-coordinator/
    coordinator.py
  management-api-146/
    private_source.py
    pinned_transport.py
    receipt_witness.py
    management146.py
    import_session.py
    test_management146.py
    README.md
```

从 `migration/` 运行标准库离线回归。

```sh
python -B -m unittest discover -v -s management-api-146 -p test_management146.py
```

## 实际入口

由受控操作程序加载 `management-api-146` 目录。以下函数接收环境已验证的操作资料与独立提供器。它们在源码仓库之外实现并注入。操作目录应为同一台操作机独占的受限目录；恢复时重用原目录、原清单和原受信窗口标识。

```python
from import_session import open_import

def run_approved_batch(operator, encrypted_file, approved):
    with open_import(
        private_directory=operator.private_state_directory,
        approved_manifest=approved.normalized_manifest,
        independent_manifest_pin=approved.reviewed_manifest_sha256,
        encrypted_stream=encrypted_file,
        expected_ciphertext_sha256=approved.verified_ciphertext_sha256,
        verified_decoder=operator.authenticate_decrypt_and_normalize,
        target=approved.pinned_target,
        approved_window_id=approved.immutable_window_id,
        verify_window_proof=operator.verify_current_signed_freeze_receipt,
        read_token=operator.read_scoped_observer_token,
        write_token=operator.read_scoped_importer_token,
    ) as session:
        # 定量推进；返回各状态计数供调度器决定下次调用。
        return session.advance(max_jobs=25)
```

`session.status()` 仅返回调度、分批和覆盖情况。`session.resume_confirmed(subject)` 用原有私有状态核对已确认步骤及实际账户、别名、因子 ID、剩余数和当前窗口，只补从未发出的后续步骤。一个已发请求只要缺少独立的权威成功回执，即使之后查到相同账号也保持 `UNCERTAIN`。目标拥有外部准确的最终处置证明之前，此入口不会重发该请求。重新打开时的原始 subject 只在受控程序内传递。切换前调用独立验收入口。

```python
session.verify(
    before_bindings=controls.binding_csv_before,
    after_bindings=controls.binding_csv_after,
    approved_extra_subjects=controls.approved_target_only_subjects,
    independent_control_counts=controls.readback_counts,
)
```

### 物理目标、窗口和私有回执

`PinnedTarget(target_ref,address,port,ca_file,leaf_sha256)` 要求物理私网或回环地址、端口、CA 和独立核准的叶证书指纹。管理调用采用原 issuer `https://auth.cheerfulmusic.com/oidc` 的主机名进行 TLS SNI 和证书名称验证；套接字直接连接固定地址。验证 CA、域名和叶指纹后才向提供器取令牌。只允许用户列表、单用户和该用户 MFA 因子的限定 GET/POST，禁止重定向和隐式重试。令牌生命周期与独立读写权限由操作方的提供器维护。

操作方先利用正式控制面、目标版本实证和源端冻结材料，认证、验证签名并核准一个贯穿首次读取到独立最终验收的唯一窗口。`verify_current_signed_freeze_receipt()` 每次须实际核实该窗口从签发以来连续有效。有中断、撤销或无法重新证明时，应立即返回无效或抛出异常。返回值需含以下已认证字段。

```text
issuer, tenant, source_watermark, target_ref, target_address, target_port,
leaf_sha256, release_index_sha256, freeze_evidence, window_id,
ciphertext_sha256, manifest_sha256, exclusive_source_target_window,
issued_at, expires_at
```

时间为 UTC Unix 秒。窗口标识以及所有 SHA-256 值使用 64 位小写十六进制，镜像索引带 `sha256:` 前缀。接口逐项核对清单、源密文摘要、目标物理地址与证书、官方镜像、已批准的唯一窗口和有效期。窗口一旦被观察到中断、失效或替换，操作回执库会记录终止；重开同一运行仍会拒绝该窗口。若系统不能证明停机期间也未发生身份写入，应由外部核准方终止原窗口。

`coordinator.sqlite` 保存既有协调器的 intent、阶段、覆盖和最终证据。`dispatch.sqlite` 持久化窗口标识和每步请求的先行意图及独立确认结果。两者包含受限主体/因子标识，应置于私有操作目录，一致备份。Unix 平台要求操作目录为所属用户私有，Windows 使用项目已审定的访问控制。清单、回执、数据库或恢复备份的复制不能替代跨操作员的单写者栅栏。目标端收包成功、回执持久化和随后通过独立观察客户端核对目标，分别发生在不同步骤。

### 解密映射与前检

`verified_decoder` 接收同一个已按独立 SHA-256 核对的密文字节流。它必须使用官方确认的加密/签名方式验证完整性、解密并映射为 UTF-8 JSON Lines；认证失败须在退出上下文时抛错。解密映射可在会话创建前单独运行 `PrivateSnapshot.from_sealed`，按协调器既有受信清单格式编制冻结分页、独立审核 SHA 后再开启实际操作。`open_import` 会再次核对每页行数和摘要。临时文件仅可包含密文，绝不向日志输出解密后的行。

以下是本工具的内部合同。官方导出格式由拿到样包后核准的解码器负责映射。

| 内部字段 | 要求 |
|---|---|
| `id,revision,lifecycle` | 原始主体标识、已冻结修订号，生命周期为 ACTIVE、DISABLED 或 DELETED。 |
| `aliases` | 必须逐个列出 username、primaryEmail、primaryPhone。已证明无值用 null。缺字段直接拒绝。手机可含 E.164 的前导加号；管理 API 仅接收数字，按同一国际号码逐位回读。 |
| `verifiedContactAliases` | 列出由来源证明已绑定/验证的邮箱和手机字段。导入的全部非空联系方式都必须有证明。 |
| `password` | 兼容经验证的 Bcrypt 或 Argon2i 使用 `algorithm,digest`。来源证明无密码时使用单独的 `state=NONE_VERIFIED` 表示，并须至少有一个已验证邮箱或手机。缺字段、未知状态、无密码仅用户名均停止该账号导入。 |
| `factors` | 明确的 TOTP 类型与原种子、备份码类型与逐枚 code/usedAt。实际创建顺序是账户、原 TOTP、十枚全部确认尚未使用的备份码。 |
| `recoveryHistoryComplete,unsupportedIdentities` | 来源必须证明恢复码清单及消费状态完整，并揭示仍须处理的其他身份、因子或吊销状态。不明时保留待处理。 |

存在已用恢复码的账号不会导入旧码组。官方保留消费历史的转换办法，或由用户凭原 TOTP 领取全新码，须在正式处理该群体前确定。验证码账号的邮件/短信送达、回调、实际用户 MFA 及身份冻结仍须单独验收。这个入口不会主动登录真实用户、向客户投递验证码或切换 DNS。
