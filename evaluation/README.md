# RAG 评测与发布说明

常规 CI 的 `rag-gates` 不需要模型密钥：重新运行固定拒答回归，检查隔离参数以及数据集、fixtures、打包后的 Prompt 和策略哈希，并上传证据。任何资源内容漂移仍会失败。

## 当前发布基线

`baselines/ai-upgrade-baseline.json` 是真实开发运行报告的**脱敏参考副本**，其 `publication` 包含：

```json
{
  "status": "REDACTED_REFERENCE",
  "requiresRebaseline": true
}
```

服务部署地址与部署标识已移除。样本、答案、指标、用量和资源哈希保留原观测值，不能将此副本称为完整可复现的公开基线，也不能当作发布质量通过的证明。

- `ragBaselineIntegrity` 仍检查实际 dataset / fixture / Prompt / policy 内容，不因脱敏而跳过哈希校验。
- `ragEvalCompare` 明确将脱敏参考报告判为 `DESCRIPTIVE_ONLY`，不能成为受控比较基线。
- `ragEvalSourceSeed inspect` 返回 `PUBLIC_BASELINE_REQUIRED`；`seed` 会在连接数据库前拒绝这类参考报告。
- 每周／手动 workflow 在缺少完整基线时明确跳过真实调用，运行摘要会说明前置条件缺失。

## 离线验证

在仓库根目录设置显式的隔离参数；下列任务不会连接数据库或调用模型（固定回归使用模拟依赖）：

```powershell
$env:POSTGRES_HOST = '127.0.0.1'
$env:POSTGRES_PORT = '15432'
$env:POSTGRES_DB = 'interview_guide_source'
$env:REDIS_HOST = '127.0.0.1'
$env:REDIS_PORT = '16379'
$env:REDIS_DATABASE = '1'
$env:RAG_EVAL_MODEL_OPTIONS_FILE = (Resolve-Path evaluation/model-options.json).Path
.\gradlew.bat :app:ragRegressionEvidence :app:ragEvalPreflight :app:ragBaselineIntegrity --no-daemon
```

## 生成自己的完整基线

1. 准备本机隔离 PostgreSQL（pgvector、非 5432 端口）和 Redis（非 6379 端口、DB 1～15）。不要使用日常业务库。隔离源库需事先配置你自己的真实 Provider，保留实际 ID、地址、模型、维度及加密凭据。
2. 使用自己的、允许公开其部署元数据的模型服务；聊天和 Embedding 凭据可以不同，Embedding 需支持 1024 维。
3. 按 `app/src/test/resources/rag-eval/README.md` 的运行契约设置 `RUN_RAG_EVAL=true`、数据集、split、生成模式、隔离参数及加密密钥，通过 `:app:ragEvaluation` 真实生成报告。`model-options.json` 固定请求参数为 temperature=0.2、topP=1、maxTokens=4096、seed=42；成功调用不能证明服务商严格遵循随机种子。
4. 核对完整执行、样本用量覆盖、`sourceStable`、公开元数据和资源哈希，审阅报告中是否还有凭据或内部地址。将该**真实新报告**保存到 `baselines/ai-upgrade-baseline.json`，不要仅编辑参考报告或移除脱敏标记。
5. 重新运行完整性检查，运行候选前通过 `ragEvalCompare prepare` 预声明实际变化，再进行受控比较和质量诊断。

`SourceSeed` 根据完整基线中的真实公开 Provider 配置 seed 隔离源库，不承担凭空生成首份基线的工作。首份新基线的隔离源库配置需由使用者准备。

## 每周与手动真实评测

`rag-eval-nightly.yml` 每周一北京时间 10:30（02:30 UTC）及手动触发。准备完整基线后，在 GitHub Actions Secrets 中配置：

- `RAG_EVAL_CHAT_API_KEY`
- `RAG_EVAL_EMBEDDING_API_KEY`
- `APP_AI_CONFIG_ENCRYPTION_KEY`

同一个 Provider 可复用明确提供的凭据。只有默认 HTTPS 端口的 `dashscope.aliyuncs.com` 可使用 `AI_BAILIAN_API_KEY` 作为兼容回退，不会将该凭据发送给其他域名。

工作流在候选运行前声明 Git HEAD、dirty 状态和源码哈希的实际变化，要求比较结果为 `CONTROLLED`，再执行诊断与严格 CI 检查器。配置或模型条件的其他变化不会被自动放过。模型与素材调用需使用者自行授权，可能产生费用。

人工标签、语义／忠实度复核和独立 holdout 仍待完成，整体发布质量为 `INCOMPLETE`。性能与费用保持 `REPORT_ONLY`；价格未知时费用为 null，不会伪造为 0。
