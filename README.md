<div align="center">

<img src="assets/readme/cover.svg" alt="InterviewNova · 智能面试平台" width="100%" />

<br />

**从简历到面试，从反馈到下一步。**

基于 Java、Spring AI 与 React，串联简历分析、模拟面试、知识检索和 Agent 复盘。

<img src="assets/readme/stack.svg" alt="Java 25 · Spring Boot 4.1 · Spring AI 2.0 · React 18 · AGPL-3.0" width="660" />

<br />
<br />

[核心能力](#核心能力) · [系统设计](#系统设计) · [快速启动](#快速启动) · [评测数据](#评测数据) · [开发指南](#开发指南)

</div>

<br />

## 核心能力

围绕一次完整的面试准备，把练习、反馈和复习连接起来。

<table>
<tr>
<td width="50%" valign="top">
<h3>📄 简历分析</h3>
解析 PDF、Word 和 TXT，异步生成分析结果，查看历史记录并导出报告。
<br /><br />
<sub>Apache Tika · Redis Stream · 报告导出</sub>
</td>
<td width="50%" valign="top">
<h3>💬 模拟面试</h3>
围绕 Skill、JD 或知识库生成题目，记录作答与追问，完成后统一评分。
<br /><br />
<sub>智能出题 · 多轮对话 · 异步评估</sub>
</td>
</tr>
<tr>
<td width="50%" valign="top">
<h3>🎙️ 实时语音</h3>
打通音频输入、实时转写、流式回答与语音合成，支持字幕和暂停恢复。
<br /><br />
<sub>WebSocket · ASR · 流式 LLM · TTS</sub>
</td>
<td width="50%" valign="top">
<h3>🧭 Agent 面试复盘</h3>
读取评分报告、调用知识检索工具，生成学习计划，保留执行步骤与历史结果。
<br /><br />
<sub>Agent Loop · Tool Calling · 执行预算</sub>
</td>
</tr>
<tr>
<td width="50%" valign="top">
<h3>📚 可溯源知识问答</h3>
融合中文词法与向量检索，结合 Query 改写、来源引用和拒答识别。
<br /><br />
<sub>pgvector · 中文 bigram · RRF · 可选 Rerank</sub>
</td>
<td width="50%" valign="top">
<h3>🔭 调用追踪与用量</h3>
关联模型调用、工具步骤与 Token 用量，通过 Jaeger 查看执行链路。
<br /><br />
<sub>OpenTelemetry · OTLP · 用量计量 · 每日软配额</sub>
</td>
</tr>
</table>

> **练习之后，留下可复用的材料。** 学习计划支持 Markdown 导出；普通、知识库和语音面试报告支持 Markdown 导出，面试报告另提供 PDF 导出。

## 系统设计

<img src="assets/readme/architecture.svg" alt="系统架构：React 经 Nginx 访问 Spring Boot；业务模块包括模拟面试、复盘 Agent、RAG 和实时语音；底层使用 PostgreSQL、pgvector、Redis Stream、RustFS/S3，以及 OpenTelemetry/Jaeger。" width="100%" />

| 层次 | 技术选型 |
| --- | --- |
| **应用后端** | Java 25 · Spring Boot 4.1 · Spring AI 2.0 · 虚拟线程 · Gradle |
| **交互前端** | React 18 · TypeScript · Vite · TailwindCSS 4 · pnpm |
| **检索与数据** | PostgreSQL 16 · pgvector（1024 维 / COSINE）· Redis 7 · Redisson |
| **任务与通信** | Redis Stream · WebSocket · SSE |
| **文件与导出** | Apache Tika · RustFS / S3 · MapStruct · iText 8 |
| **观测与部署** | Micrometer Observation · OpenTelemetry · Jaeger · Docker Compose · Nginx |

<details>
<summary><strong>展开：工程实现要点</strong></summary>

- **有界 Agent 执行**：显式工具循环，限制轮次、总超时与 Token 预算；持久化 run / step，记录耗时和失败状态。
- **混合检索**：中文 bigram 词法召回与向量召回通过 RRF 融合；Rerank 可选，失败时回退。
- **异步任务**：基于 Redis Stream 模板执行简历分析、文档向量化等任务，支持任务状态与故障恢复。
- **统一计量**：覆盖普通聊天、流式聊天和 Embedding，提供今日与近七天用量以及用户每日软配额。
- **端到端观测**：Micrometer Observation → OpenTelemetry → OTLP → Jaeger，传递异步上下文并关联用量记录。
- **评测门禁**：固定拒答回归、评测资产哈希校验、受控比较和真实评测工作流；前置条件不足时明确跳过。

未配置模型单价时费用显示为未知。每日配额在调用前检查，单次或并发调用可能越过软上限。

</details>

## 快速启动

安装并打开 **Docker Desktop**，在项目根目录执行。完整部署会在镜像内构建前后端，本机无需单独安装 Java 和 Node.js。

### 1. 准备配置

macOS / Linux，已有 `.env` 会保留：

```bash
test -f .env || cp .env.example .env
```

<details>
<summary>Windows PowerShell</summary>

```powershell
if (-not (Test-Path -LiteralPath .env)) {
  Copy-Item -LiteralPath .env.example -Destination .env
}
```

</details>

编辑 `.env`，替换模板中的密钥与模型配置：

| 配置 | 说明 |
| --- | --- |
| `APP_AI_CONFIG_ENCRYPTION_KEY` | 随机长密钥，加密数据库中的 Provider Key；已有实例保持原值 |
| `APP_AUTH_TOKEN_SECRET` | 独立的随机登录签名密钥 |
| `RUSTFS_RPC_SECRET` | 64 位随机十六进制 RPC 密钥 |
| 模型 API Key | 按服务填写 `AI_BAILIAN_API_KEY` 或相应 Provider Key |

聊天、Embedding 和语音可以使用不同服务，需要分别配置。模型地址与凭据由使用者自行提供。完整配置见 [本地启动指南](README.local.md)。

### 2. 构建并启动

```bash
docker compose -f docker-compose.yml config --quiet
docker compose -f docker-compose.yml up -d --build
docker compose -f docker-compose.yml ps
```

首次构建需要联网下载依赖。后端启动时自动执行 Flyway 迁移，并检查、创建存储桶。

| 入口 | 地址 |
| --- | --- |
| **网页应用** | <http://localhost> |
| 健康检查 | <http://localhost:8080/actuator/health> |
| API 文档 | <http://localhost:8080/swagger-ui/index.html> |
| RustFS 控制台 | <http://localhost:9001> |

### 3. 开始第一次练习

1. 注册自己的账号，登录后进入「设置」，确认默认聊天 Provider。
2. 上传简历或填写 Skill / JD，创建一次模拟面试。
3. 完成作答并等待评分，查看报告，生成学习计划并导出 Markdown。

使用知识库前，配置支持 **1024 维**的 Embedding Provider，并设为默认向量服务。已有 Provider 保存在数据库中，修改 `.env` 不会覆盖已保存配置，请在设置页维护。

<details>
<summary><strong>可选：开启 OpenTelemetry / Jaeger 链路追踪</strong></summary>

```bash
docker compose -f docker-compose.yml -f docker-compose.tracing.yml --profile tracing up -d --build app frontend jaeger
```

打开 <http://localhost:16686>，完成一次知识库问答或面试复盘，在 Jaeger 中选择 `ai-interview-platform` 查看调用链。

默认启动方式不导出 trace；上述追踪配置会将采样率设为 `1.0`。

</details>

<details>
<summary><strong>日常操作：查看日志与停止服务</strong></summary>

```bash
docker compose -f docker-compose.yml logs --tail 100 -f app
docker compose -f docker-compose.yml --profile tracing stop
```

数据保存在命名卷中，日常启停请保留数据卷。示例默认凭据用于本地开发，部署到公网前需设置自己的凭据和访问控制。

</details>

## 评测数据

在固定的 **40 样本开发集**上，关闭 Query 改写和生成，仅变更混合检索开关，得到以下检索对照：

| 指标 | 纯向量检索 | 混合检索 | 变化 |
| --- | ---: | ---: | ---: |
| **Hit@K** | 78.125% | **90.625%** | +12.5 个百分点 |
| **EvidenceRecall@K** | 0.750 | **0.875** | +0.125 |
| **MRR** | 0.5661 | **0.6696** | 约 +18.3% |

这是开发集单轮观察，不代表独立留出集质量或生产性能。当前默认开启混合检索，Rerank 保持关闭。[查看机器可读结果](evaluation/retrieval-results.json)。

<details>
<summary><strong>评测范围与公开基线说明</strong></summary>

发布版基线已移除服务部署元数据，标记为 `REDACTED_REFERENCE`。它支持评测资源完整性检查，不能用于受控比较、配置 Provider 或证明发布质量通过。

人工标签与独立 holdout 仍待完成。真实评测需使用自己的模型配置重新生成完整的公开基线，具体步骤见 [评测说明](evaluation/README.md)。

</details>

## 开发指南

本机开发需要 **JDK 25、Node.js 24、pnpm 10.26.2**。Gradle Wrapper 已随项目提供。

macOS / Linux：

```bash
chmod +x gradlew
./gradlew :app:compileJava
cd frontend
pnpm install --frozen-lockfile
pnpm run build
```

<details>
<summary>Windows PowerShell</summary>

```powershell
.\gradlew.bat :app:compileJava
Set-Location frontend
pnpm install --frozen-lockfile
pnpm run build
```

</details>

后端使用 JUnit 5、Mockito、AssertJ，前端交互回归使用 Playwright。完整后端测试需按 [本地指南](README.local.md) 配置隔离 Redis；真实 RAG 评测还需要独立 PostgreSQL 与模型凭据。

CI 支持 `main` 和 `master`，包含发布检查、后端测试、前端测试 / 构建及 RAG 离线门禁。每周真实评测需配置公开基线与 GitHub Secrets；缺少前置条件时明确跳过。

<details>
<summary><strong>项目目录</strong></summary>

```text
app/src/main/java/interview/guide/
├── common/                模型调用、计量、限流、异步模板与观测
├── infrastructure/        文件、存储、导出与映射
└── modules/               登录、简历、面试、复盘、知识库与模型配置
app/src/main/resources/
├── prompts/               Prompt 模板
└── db/migration/          Flyway 迁移
frontend/
├── src/                   页面、组件、API 客户端与类型
└── e2e/                   浏览器回归用例
assets/readme/             README 封面、技术徽章与架构图
evaluation/               脱敏评测参考与结果摘要
scripts/                   发布检查与净化副本导出
```

</details>

<details>
<summary><strong>发布文件检查</strong></summary>

发布辅助工具仅使用 Python 3.10+ 标准库，在项目根目录执行：

```bash
python3 -m unittest discover -s scripts -p "test_*.py"
python3 scripts/prepare_publication.py
```

上传步骤见 [GitHub 上传教程](GITHUB_UPLOAD.md)。发布工具支持生成不包含 `.env`、日志、构建产物和原始 Git 历史的净化副本，不会自动提交或推送代码。

</details>

## 开源来源与许可证

本项目基于 [Snailclimb/interview-guide](https://github.com/Snailclimb/interview-guide) 二次开发，扩展了有界复盘 Agent、用量与配额、中文混合检索、链路追踪、评测门禁和 Markdown 导出。

保留原项目版权与 [GNU AGPL v3 许可证](LICENSE)，二次开发内容继续按该许可证提供。

<br />

<div align="center">
<sub>InterviewNova · Prepare. Practice. Reflect. Grow.</sub>
</div>
