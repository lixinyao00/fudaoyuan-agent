# 辅导员 AI 问答助手

[![CI](https://github.com/lixinyao00/fudaoyuan-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/lixinyao00/fudaoyuan-agent/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-17-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4.5-brightgreen)
![Spring AI](https://img.shields.io/badge/Spring%20AI-1.0.0-6DB33F)
![Milvus](https://img.shields.io/badge/Milvus-2.3%2B-00A1EA)
![Redis](https://img.shields.io/badge/Redis-7-DC382D)
![MCP](https://img.shields.io/badge/MCP-Server-blueviolet)

基于《清华大学学生手册（2025）》回答学籍、请假、宿舍和奖助学金等问题，并在答案旁展示所用的手册片段。学生端支持多轮问答，管理端可维护知识库和提示词、查看问答记录及危机告警。

## 技术栈

| 模块 | 技术 |
| --- | --- |
| 后端 | Java 17、Spring Boot 3.4.5、Spring MVC、`SseEmitter` |
| 模型 | Spring AI 1.0.0 `ChatClient`，支持千问与 DeepSeek |
| 检索 | MyBatis-Plus 3.5.10.1、MySQL 8 或 H2、可选 Milvus 和 Rerank |
| 会话 | 可选 Redis 7，有界本地内存回退 |
| 接口 | JWT + `AuthInterceptor`，Spring AI MCP SSE |
| 前端 | Vue 3、Vue Router、Vite |

```mermaid
flowchart LR
    U[登录后提问] --> A[危机关键词与会话历史]
    A --> C{首轮缓存命中？}
    C -->|是| O[回答与原文引用]
    C -->|否| W[按需改写追问]
    W --> R[关键词召回与可选向量召回]
    R --> K[可选 Rerank 取前五条]
    K --> M[ChatClient 生成回答]
    M --> O
    K --> H[MCP 手册摘要]
```

## 本机启动

准备 Java 17、Maven 3.9 和 Node.js 22.14+。首次启动时用 `.env.example` 建立 `.env`，已有文件可直接补充所需配置。

```bash
test -f .env || cp .env.example .env
# 编辑 .env 后运行
./start.sh --profile local --web --rebuild
```

访问 <http://localhost:8080/chat>，用户名默认是 `admin`，初次创建密码取自 `APP_DEFAULT_ADMIN_PASSWORD`。已有库里的管理员密码由数据库记录决定。停止服务执行 `./stop.sh`。

`local` 使用 `data/ragdb` 下的 H2 数据和关键词检索，适合没有 Docker 的环境。首次启动会导入内置手册，`app.log` 中的「KB 自动导入完成」或「KB 已就绪」表示可以检索。已有库沿用原分块。要用新切片算法更新已有手册，可先备份数据库，再删除旧手册记录并重启导入。

### 环境变量

| 变量 | 用途 |
| --- | --- |
| `APP_JWT_SECRET`、`APP_DEFAULT_ADMIN_PASSWORD` | 必填。JWT 密钥至少 32 字节，管理员密码用于首次建库 |
| `AI_PROVIDER` | 默认 `qwen`，也可填 `deepseek` |
| `QWEN_API_KEY`、`DASHSCOPE_API_KEY`、`QWEN_MODEL` | 千问可用其中一个 Key，默认模型 `qwen-plus`。Embedding 单独用 DashScope Key |
| `DEEPSEEK_API_KEY`、`DEEPSEEK_MODEL` | 使用 DeepSeek 时配置，默认 `deepseek-chat` |
| `MYSQL_USERNAME`、`MYSQL_PASSWORD`、`MYSQL_ROOT_PASSWORD` | Compose 的 MySQL 账号，本地 H2 无需配置 |
| `MINIO_ACCESS_KEY`、`MINIO_SECRET_KEY` | Compose 的对象存储凭据 |
| `RAG_REDIS_ENABLED`、`REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD` | 本机按需开启，Compose 默认启用 |
| `RAG_MEMORY_ROUNDS`、`RAG_MEMORY_TTL`、`RAG_MEMORY_LOCAL_CAPACITY` | 默认六轮、30 分钟、本机最多 1000 个会话 |
| `RAG_CACHE_ENABLED`、`RAG_CACHE_TTL` | 默认开启，TTL 30 分钟，只在 Redis 可用时缓存无历史的政策问答 |
| `RERANK_*` | 可选，默认关闭。填完整端点与 Key。DashScope 原生端点和硅基流动等兼容端点的请求结构见 `RerankService` |
| `MILVUS_ENABLED`、`MILVUS_HOST`、`MILVUS_PORT` | 向量服务，连接失败或缺 Embedding Key 时用关键词结果 |
| `MCP_ENABLED` | 默认开启。公开部署可置为 `false`，或在入口限制 MCP 路由访问 |

### Docker Compose

填好 `.env` 中的管理员、JWT、MySQL、MinIO 和模型配置。镜像使用已打包的 JAR。

```bash
(cd frontend && npm ci && npm run build)
mvn package -DskipTests
docker compose up -d --build
docker compose logs -f app
```

应用映射到本机 8080。已有 MySQL 数据卷会沿用原账号配置。可用 `docker compose down` 停止服务并保留数据目录。

## 验证问答

```bash
curl -fsS http://localhost:8080/api/health
```

登录后，在浏览器问「本科生因病休学应该怎么办？」再问「那到期怎么回来？」。「新建会话」会清空当前对话并生成新的会话标识。

命令行也可以调用相同接口。以下示例从环境变量取管理员密码，先登录，再用同一会话发两次请求。

```bash
set -a
. ./.env
set +a
TOKEN=$(python3 -c 'import json, os; print(json.dumps({"username": "admin", "password": os.environ["APP_DEFAULT_ADMIN_PASSWORD"]}))' |
  curl -fsS http://localhost:8080/api/auth/login -H 'Content-Type: application/json' --data-binary @- |
  python3 -c 'import json, sys; print(json.load(sys.stdin)["token"])')
SESSION=$(uuidgen)

curl -fsS http://localhost:8080/api/chat -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' --data "{\"question\":\"本科生因病休学应该怎么办？\",\"sessionId\":\"$SESSION\"}"
curl -fsSN http://localhost:8080/api/chat/stream -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' --data "{\"question\":\"那到期怎么回来？\",\"sessionId\":\"$SESSION\"}"
```

两个接口都支持只传 `question`。同步返回 `answer`、`references` 和 `logId`。SSE 成功时依次发送 `references`、若干 `chunk`、`done`，失败时发送 `error`。`done.data` 是完整答案。

## 连接 MCP

使用支持 HTTP SSE 传输的客户端。Cursor 的 `.cursor/mcp.json` 示例如下。

```json
{
  "mcpServers": {
    "campus-rag": {
      "url": "http://127.0.0.1:8080/sse"
    }
  }
}
```

- `searchStudentHandbook` 接收 `question`，返回手册标题、切片索引和原文摘要。
- `queryCampusContacts` 接收 `keyword`，返回部门、地址、电话、业务范围和校方来源链接。

用 `curl -iN -H 'Accept: text/event-stream' http://localhost:8080/sse` 可验证 SSE 建连。收到 `endpoint` 事件后，用客户端对事件给出的 `/mcp/message?sessionId=…` 依次发 `initialize`、`notifications/initialized`、`tools/list` 和 `tools/call`，响应会回到 SSE 连接。两个 MCP 工具都是只读的，手册工具仅查询内置手册。MCP 端点独立于问答 API 的 JWT 路由。联系方式来自校方页面。 [清华大学服务信息](https://www.tsinghua.edu.cn/zjqh/syxx/fwxx.htm) · [学生部（处）联系方式](https://www.tsinghua.edu.cn/xsb/lxwm.htm)

## 单元测试与效果回归

```bash
mvn test
```

`src/test/resources/eval-questions.json` 收录了 28 条高频学生事务咨询问题（含 3 组多轮追问），可用于抽查检索引用命中与多轮上下文一致性。单元测试覆盖文档切片边界、Rerank 正常排序与异常降级、会话记忆滑动窗口与本地降级、问答缓存失效以及 MCP 工具调用。
