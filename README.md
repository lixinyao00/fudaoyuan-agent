# 高校辅导员 AI 问答助手（fudaoyuan-agent）

[![CI](https://github.com/lixinyao00/fudaoyuan-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/lixinyao00/fudaoyuan-agent/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-17-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4.5-brightgreen)
![Spring AI](https://img.shields.io/badge/Spring%20AI-1.0.0-6DB33F)
![MySQL](https://img.shields.io/badge/MySQL-8-4479A1)
![Milvus](https://img.shields.io/badge/Milvus-2.3%2B-00A1EA)
![Redis](https://img.shields.io/badge/Redis-7-DC382D)
![MCP](https://img.shields.io/badge/MCP-Server-blueviolet)
![SSE](https://img.shields.io/badge/Streaming-SSE-009688)
![Docker Compose](https://img.shields.io/badge/Docker-Compose-2496ED)
![Vue 3](https://img.shields.io/badge/Vue-3-4FC08D)

> **一句话定位**：面向高校学生事务咨询的生产级 **RAG 知识库问答与 MCP 工具服务系统**，基于《清华大学学生手册（2025）》实现双路混合检索 + Rerank 精排、多轮追问改写、Redis 会话记忆与版本号缓存、SSE 流式溯源输出、心理危机告警及外部依赖自动降级。

**核心技术栈**：Java 17 · Spring Boot 3.4.5 · Spring AI 1.0.0（`ChatClient` + MCP Server） · MyBatis-Plus · MySQL 8 / H2 · Milvus · Redis 7 · `SseEmitter` · Docker Compose · Vue 3 / Vite

## 系统架构

```mermaid
flowchart LR
    subgraph Ingest["离线知识库入库"]
        D1["Markdown / PDFBox 解析清洗"] --> D2["段落聚合 + 滑窗切片<br/>(600字 / 重叠80字)"]
        D2 --> D3["MySQL 原文切片表"]
        D2 --> D4["Embedding 向量入 Milvus"]
    end

    subgraph Online["在线问答与降级链路"]
        U["用户提问 (JWT 鉴权)"] --> G["心理危机关键词拦截<br/>+ 告警入库"]
        G --> H["Redis 6轮滑窗记忆<br/>(异常降级本地有界内存)"]
        H --> C{"单轮版本号缓存命中？<br/>(Redis TTL 30m)"}
        C -->|"命中 (5.06 ms)"| SSE["SSE 流式输出<br/>references → chunk → done"]
        C -->|"未命中"| RW["多轮追问 Query Rewrite<br/>(超时自动回退原问)"]
        RW --> R1["双路粗召回 (上限15条)<br/>MySQL 关键词 + Milvus 向量"]
        D3 -.-> R1
        D4 -.-> R1
        R1 --> RR["Rerank 精排 Top-5<br/>(不可用自动降级粗召回)"]
        RR --> LLM["Spring AI ChatClient<br/>千问 / DeepSeek 流式生成"]
        LLM --> SSE
    end

    subgraph MCP["MCP Server (HTTP SSE)"]
        M1["Cursor / MCP Client"] --> M2["/sse & /mcp/message"]
        M2 --> T1["@Tool searchStudentHandbook"]
        M2 --> T2["@Tool queryCampusContacts"]
        T1 -.-> RR
    end
```

## 真实 RAG 评测数据

以下数据 100% 源自项目真实评测运行结果，完整逐题明细与边界分析见 [eval/RAG_EVAL_REPORT.md](eval/RAG_EVAL_REPORT.md)。

> **测试环境与口径说明**：基于《清华大学学生手册（2025）》经真实 `DocumentService` 切片入库得到 **204 个分块**；检索存储使用内存 **H2（MySQL 模式）** + **`text-embedding-v3`（1024 维）进程内精确余弦 Top-8**（线上 Milvus 网络与索引耗时未参与本次评测）；精排使用 **`gte-rerank-v2`**，对话与改写使用 **`cn:deepseek-v4.1-flash`**；会话与缓存使用独立回环端口的临时 **Redis 7.2.17**。

### 1. 28 题单轮检索 4 路消融实验

| 方案 | 范围 | Hit@1 | Hit@3 | Hit@5 | MRR@5 | P50 耗时 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 关键词 SQL LIKE | 全部（28 题） | 17.86% (5/28) | 46.43% (13/28) | 57.14% (16/28) | 0.3405 | 2.38 |
| 纯向量余弦 | 全部（28 题） | 35.71% (10/28) | 78.57% (22/28) | 85.71% (24/28) | 0.5679 | 141.44 |
| 混合粗召回 | 全部（28 题） | 25.00% (7/28) | 67.86% (19/28) | 78.57% (22/28) | 0.4714 | 127.51 |
| **混合 + `gte-rerank-v2`** | **全部（28 题）** | **71.43% (20/28)** | **100.00% (28/28)** | **100.00% (28/28)** | **0.8512** | **279.24** |
| 关键词 SQL LIKE | 口语子集（14 题） | 7.14% (1/14) | 28.57% (4/14) | 35.71% (5/14) | 0.1929 | 2.32 |
| **混合 + `gte-rerank-v2`** | **口语子集（14 题）** | **71.43% (10/14)** | **100.00% (14/14)** | **100.00% (14/14)** | **0.8571** | **272.68** |

- 口语子集的 Hit@5 从关键词检索的 35.71% 升至混合重排的 100.00%。全量混合重排 Hit@3 为 100.00%，Hit@5 为 100.00%，检索 P50 为 279.24 ms。

### 2. 多轮追问改写（12 题）与 Redis 单轮缓存加速（8 题）

| 评测项 | 对照基线 | 优化路径 | 核心指标变化 |
| --- | --- | --- | --- |
| **多轮追问改写（12 题）** | 本次原问直接检索 | 本次改写后检索 | Hit@5 **66.67% → 100.00%** （8/12 → 12/12），MRR@5 **0.5069 → 0.9167**，改写回退 0/12 |
| **单轮 Redis 缓存（8 题）** | 冷请求未命中（完整 RAG + LLM） | Redis 命中（复用答案与引用） | P50 **2901.18 ms → 5.06 ms**（573 倍），均值 **3095.64 ms → 4.79 ms**（646 倍） |

同题与修复前相比，答案式改写从 12/12 降为 0/12。B09 本次只询问书面申诉的受理告知时限。改写路径 Hit@5 为 12/12 → 12/12，MRR@5 为 0.7708 → 0.9167，改写 P50 为 1656.46 → 1114.75 ms。

### 3. 心理危机关键词边界测试（10 题）

- **实测结果**：**Recall `80.00%`**、**Precision `57.14%`**（TP 4 / FP 3 / TN 2 / FN 1）。
- **边界透明说明**：直接表达与第三人真实风险（4/4）均立即拦截并写入 `HIGH` 级别告警；规则子串匹配对隐晦表达存在漏报（1 题），对教学语境/否定句/夸张用语存在误报（3 题），明确了后续结合轻量语义分类器的演进方向。

### 复现评测与单测

```bash
# 复现完整在线 RAG 评测（需配置 .env 中模型与 Embedding / Rerank Key）
python3 eval/run_rag_eval.py --redis-server /path/to/redis-7.2.17/src/redis-server

# 运行常规离线单元测试（默认跳过在线评测用例）
mvn -B test
```

## 核心特性一览

| 维度 | 工程实现要点 |
| --- | --- |
| **文档切片与双路召回** | Markdown / Apache PDFBox 解析清洗，按段落聚合 + 滑窗切片（上限 600 字、重叠 80 字）；MySQL 关键词 + Milvus 向量双路粗召回（上限 15 条）→ Rerank 精排 Top-5，外部向量/重排不可用自动降级 |
| **多模型流式问答** | Spring AI 1.0 `ChatClient` 统一对接千问 / DeepSeek；`SseEmitter` + 独立线程池实现先推引用 `references` 再流式推 `chunk`，断连/超时自动取消上游生成 |
| **多轮记忆与版本号缓存** | Redis 按 `(userId, sessionId)` 维护近 6 轮滑窗记忆（30 分钟 TTL，Redis 不可用降级有界本地内存）；单轮高频问答缓存通过**版本号递增**实现知识库更新零阻塞失效（避免 `KEYS *`） |
| **MCP Server 集成** | 基于 Spring AI MCP Server（HTTP SSE `/sse`）暴露 `searchStudentHandbook`、`queryCampusContacts` 两个只读 `@Tool` 工具，可直接接入 Cursor 等客户端 |
| **安全护栏与管理后台** | JWT + `AuthInterceptor` 鉴权、提问前危机词检测与告警落库；管理端支持知识库维护、提示词管理、问答记录及危机告警审计 |

## 快速启动

### 本机启动（无需 Docker）

准备 Java 17、Maven 3.9 和 Node.js 22.14+。首次启动从 `.env.example` 创建 `.env` 并填写必填密钥与模型 Key：

```bash
test -f .env || cp .env.example .env
# 编辑 .env 后启动
./start.sh --profile local --web --rebuild
```

- 访问地址：<http://localhost:8080/chat>（默认管理员账号 `admin`，首次建库密码取自 `APP_DEFAULT_ADMIN_PASSWORD`）。
- 停止服务：`./stop.sh`。
- `local` 模式默认使用 `data/ragdb` H2 数据库与关键词检索，首次启动自动导入内置手册（`app.log` 出现「KB 自动导入完成」即可检索）。

### Docker Compose 部署

填好 `.env` 中的管理员、JWT、MySQL、MinIO、Redis 与模型配置后执行：

```bash
(cd frontend && npm ci && npm run build)
mvn package -DskipTests
docker compose up -d --build
docker compose logs -f app
```

应用映射本机 `8080` 端口；执行 `docker compose down` 停止服务并保留数据卷。

### 关键环境变量

| 变量 | 用途 |
| --- | --- |
| `APP_JWT_SECRET`、`APP_DEFAULT_ADMIN_PASSWORD` | 必填。JWT 密钥至少 32 字节；管理员密码用于首次建库 |
| `AI_PROVIDER` | 默认 `qwen`，可选 `deepseek` |
| `QWEN_API_KEY` / `DASHSCOPE_API_KEY` / `QWEN_MODEL` | 千问对话与 DashScope Embedding Key，默认对话模型 `qwen-plus` |
| `DEEPSEEK_API_KEY`、`DEEPSEEK_MODEL` | DeepSeek 配置，默认 `deepseek-chat` |
| `MILVUS_ENABLED`、`MILVUS_HOST`、`MILVUS_PORT` | 向量检索开关与地址，不可用时自动降级关键词检索 |
| `RERANK_*` | 可选，默认关闭；支持 DashScope 原生与兼容端点，异常自动降级粗召回 |
| `RAG_REDIS_ENABLED`、`REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD` | 会话记忆与单轮缓存 Redis 配置，异常自动回退本地内存 |
| `RAG_MEMORY_ROUNDS`、`RAG_CACHE_ENABLED`、`RAG_CACHE_TTL` | 默认 6 轮记忆、TTL 30 分钟、单轮政策问答缓存默认开启 |
| `MCP_ENABLED` | 默认开启；公开部署可设为 `false` 或在网关层限制 `/sse` 访问 |

## API 与 MCP 验证

### 健康检查与多轮 SSE 验证

```bash
curl -fsS http://localhost:8080/api/health
```

```bash
set -a && . ./.env && set +a
TOKEN=$(python3 -c 'import json, os; print(json.dumps({"username": "admin", "password": os.environ["APP_DEFAULT_ADMIN_PASSWORD"]}))' |
  curl -fsS http://localhost:8080/api/auth/login -H 'Content-Type: application/json' --data-binary @- |
  python3 -c 'import json, sys; print(json.load(sys.stdin)["token"])')
SESSION=$(uuidgen)

# 首轮同步问答
curl -fsS http://localhost:8080/api/chat -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' --data "{\"question\":\"本科生因病休学应该怎么办？\",\"sessionId\":\"$SESSION\"}"

# 同会话多轮 SSE 追问（依次推送 references → chunk → done）
curl -fsSN http://localhost:8080/api/chat/stream -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' --data "{\"question\":\"那到期怎么回来？\",\"sessionId\":\"$SESSION\"}"
```

### 连接 MCP Server（Cursor 示例）

在 `.cursor/mcp.json` 中添加：

```json
{
  "mcpServers": {
    "campus-rag": {
      "url": "http://127.0.0.1:8080/sse"
    }
  }
}
```

- `searchStudentHandbook(question)`：检索内置学生手册，返回标题、切片索引与原文摘要。
- `queryCampusContacts(keyword)`：查询校内职能部门、地址、电话、业务范围与官方来源链接（数据源自[清华大学服务信息](https://www.tsinghua.edu.cn/zjqh/syxx/fwxx.htm)与[学生部（处）联系方式](https://www.tsinghua.edu.cn/xsb/lxwm.htm)）。
