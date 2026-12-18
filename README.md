# InterviewNova · 智能面试平台

基于 Java、Spring AI 和 React 的面试练习平台，覆盖简历分析、智能出题、文字／语音面试、知识库问答、统一评估和面试复盘。

## 功能

| 模块 | 功能 |
| --- | --- |
| 简历分析 | PDF／Word／TXT 解析，异步分析，状态查询，报告导出 |
| 模拟面试 | Skill／JD 出题、追问、作答记录、异步评分、知识库专项面试 |
| 实时语音 | WebSocket 音频、实时 ASR、流式 LLM、句子级并发 TTS、暂停恢复 |
| 面试复盘 | Agent Loop 编排报告读取和知识检索，生成学习计划；轮次、总超时及 Token 预算约束 |
| RAG | 文档分块与向量化、Query 改写、中文 bigram 词法检索、向量检索、RRF 融合、来源引用与可选 Rerank |
| 用量与配额 | 聊天／流式／Embedding 计量、今日／近七天用量、用户每日软配额、可配置模型价格 |
| 可观测性 | Micrometer Observation → OpenTelemetry → OTLP → Jaeger，关联模型、工具和用量记录 |
| 结果导出 | 面试报告支持 PDF／Markdown，学习计划支持 Markdown；语音报告支持 Markdown |
| 评测门禁 | 固定拒答回归、评测资产哈希校验、受控比较、执行检查、每周／手动真实评测工作流 |

## 技术栈

| 层次 | 技术 |
| --- | --- |
| 后端 | Java 25、Spring Boot 4.1、Spring AI 2.0、Gradle Wrapper、虚拟线程 |
| 前端 | React 18、TypeScript、Vite、TailwindCSS、pnpm |
| 数据与异步 | PostgreSQL 16、pgvector（1024 维、COSINE）、Redis 7、Redisson、Redis Stream |
| 文件与导出 | Apache Tika、RustFS／S3、MapStruct、iText 8 |
| 通信与观测 | WebSocket、SSE、Micrometer、OpenTelemetry、Jaeger |
| 部署 | Docker Compose、Nginx |

```mermaid
flowchart LR
  Browser[React / Nginx] --> API[Spring Boot API]
  API --> Services[面试 / 复盘 Agent / RAG]
  Services --> Models[自行配置的聊天与 Embedding 服务]
  Services --> PG[(PostgreSQL / pgvector)]
  Services --> Redis[Redis Stream / 异步任务]
  Services --> Storage[RustFS / S3]
  Services --> Tracing[OpenTelemetry / Jaeger]
```

## 快速启动

推荐使用 Docker Desktop / Docker Engine 和 Compose v2。完整 Docker 部署会在镜像内构建前后端，本机不需要单独安装 Java 和 Node.js。

### 1. 准备环境变量

在项目根目录执行，已有 `.env` 时保留原文件：

```powershell
if (-not (Test-Path -LiteralPath .env)) {
  Copy-Item -LiteralPath .env.example -Destination .env
}
```

macOS / Linux：

```bash
test -f .env || cp .env.example .env
```

编辑 `.env`，至少配置以下内容：

| 配置 | 用途 |
| --- | --- |
| `APP_AI_CONFIG_ENCRYPTION_KEY` | 随机长密钥，用于加密数据库中的 Provider Key；已有实例保持不变 |
| `APP_AUTH_TOKEN_SECRET` | 独立的随机登录签名密钥 |
| `RUSTFS_RPC_SECRET` | 64 位随机十六进制 RPC 密钥 |
| 模型 API Key | 根据选择的服务填写 `AI_BAILIAN_API_KEY` 或相应 Provider Key |

聊天、Embedding 和语音可以使用不同服务。仅配置聊天 Key 不代表知识库和语音服务也可用。详细配置、Windows 随机密钥生成方法和本机开发步骤见 [本地启动指南](README.local.md)。

模型地址和凭据由使用者自行配置。仓库不提供真实 API Key，也不依赖任何公司内部模型服务。

### 2. 构建并启动

```bash
docker compose -f docker-compose.yml config --quiet
docker compose -f docker-compose.yml up -d --build
docker compose -f docker-compose.yml ps
```

后端启动时自动执行 Flyway 迁移并检查、创建存储桶。首次构建需要联网，可能耗时几分钟。

| 服务 | 地址 |
| --- | --- |
| 网页入口 | <http://localhost> |
| 后端健康检查 | <http://localhost:8080/actuator/health> |
| Swagger | <http://localhost:8080/swagger-ui/index.html> |
| RustFS 控制台 | <http://localhost:9001> |

首次注册自己的账号后登录，在「设置」中确认默认聊天服务。使用知识库前，需要配置支持 **1024 维**的 Embedding Provider，并设为默认向量服务。

已有实例的 Provider 配置保存在数据库中，修改 `.env` 不会自动覆盖已保存的模型和凭据，请在设置页维护。

### 3. 开启链路追踪（可选）

```bash
docker compose -f docker-compose.yml -f docker-compose.tracing.yml --profile tracing up -d --build app frontend jaeger
```

打开 <http://localhost:16686>。进行一次知识库问答或面试复盘后，在 Jaeger 中选择 `ai-interview-platform` 查看调用链。默认启动方式不导出 trace，追踪配置覆盖文件会将采样率设为 1.0。

### 4. 查看日志与停止

```bash
docker compose -f docker-compose.yml logs --tail 100 -f app
docker compose -f docker-compose.yml --profile tracing stop
```

数据保存在命名卷中，日常启停不要使用会删除数据卷的命令。示例默认凭据用于本地开发，部署到公网前应配置自己的凭据和访问控制。

## 复盘与导出

完成面试并等待评分后，可以在详情中「生成学习计划」，或进入「面试复盘」选择已有评分报告。

- Agent 调用报告与知识检索工具，保存每个模型／工具步骤、耗时和错误状态。
- 学习计划正文下方的「导出 MD」下载当前选中的成功历史计划，保留表格和代码块。
- 面试报告底部的「导出 MD」包含评分、建议、逐题问答、参考答案及要点，覆盖普通、知识库和语音面试。
- 生成中、失败或空白计划，以及未评估的面试报告，不提供结果导出。

## 开发集检索结果

在固定的 40 样本开发集上，关闭改写和生成，仅变更混合检索开关，得到以下受控对照：

| 指标 | 纯向量检索 | 混合检索 |
| --- | ---: | ---: |
| Hit@K | 78.125% | 90.625% |
| EvidenceRecall@K | 0.750 | 0.875 |
| MRR | 0.5661 | 0.6696 |

该结果对应开发集单轮观察，不代表独立留出集质量或生产性能。[机器可读结果摘要](evaluation/retrieval-results.json)保留了原观测数字。根据检索收益，当前默认开启混合检索，Rerank 保持关闭。

发布版评测报告已移除服务部署元数据，并明确标记为 `REDACTED_REFERENCE`。它可用于评测资源完整性检查，不能用于受控比较、配置 Provider 或证明发布质量通过。人工标签与独立 holdout 仍待完成。详情及重新生成公开基线的要求见 [评测说明](evaluation/README.md)。

未配置实际模型单价时，费用为未知；配额采用调用前检查的软上限，单次或并发请求可能越过上限。

## 构建与验证

本机开发需要 JDK 25、Node.js 24、pnpm 10.26.2。Gradle Wrapper 已包含在项目中。

```powershell
.\gradlew.bat :app:compileJava
Set-Location frontend
pnpm install --frozen-lockfile
pnpm run build
```

后端测试使用 JUnit、Mockito、AssertJ，前端交互回归使用 Playwright。运行后端完整测试前请按 [本地指南](README.local.md) 配置隔离 Redis；真实 RAG 评测还需要独立 PostgreSQL 与模型凭据。

发布辅助工具仅使用 Python 3.10+ 标准库：

```bash
python -m unittest discover -s scripts -p "test_*.py"
python scripts/prepare_publication.py
```

CI 支持 `main` 和 `master`，包含发布文件检查、后端测试、前端测试／构建及 RAG 离线门禁。每周真实评测需要使用者重新生成完整的公开基线并配置 GitHub Secrets；缺少前置条件时会明确跳过，不会伪装成真实评测通过。

## 项目结构

```text
app/src/main/java/interview/guide/
  common/                 模型调用、计量、限流、异步模板与观测
  infrastructure/         文件、存储、导出与映射
  modules/                登录、简历、面试、复盘、知识库和模型配置
app/src/main/resources/
  prompts/                Prompt 模板
  db/migration/           Flyway 迁移
frontend/src/             页面、组件、API 客户端和类型
frontend/e2e/             浏览器回归用例
evaluation/               脱敏评测参考与模型参数
scripts/                  发布检查及净化副本导出
```

## 上传到自己的 GitHub

参阅 [GitHub 上传教程](GITHUB_UPLOAD.md)。推荐先生成不包含 `.env`、日志、构建产物和原始 Git 历史的净化副本，再上传到自己的空仓库。工具不会提交或推送代码。

## 开源来源与许可证

基础项目来自 [Snailclimb/interview-guide](https://github.com/Snailclimb/interview-guide)。本仓库保留原 [GNU AGPL v3 许可证](LICENSE)与版权信息，二次开发内容继续按该许可证提供。
