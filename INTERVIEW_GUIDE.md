# Java AI 应用开发面试导读

## 先用一分钟讲项目

这是一个面向学生事务的校内政策问答系统。我把学生手册切成片段，先查相关原文，再让模型根据原文回答，同时把引用发给前端。对话可以接着问。Redis、Milvus 或 Rerank 服务不可用时，系统可以继续用本地会话和关键词检索。管理员可以调整提示词、管理文档和查看告警。两项只读查询也可以作为 MCP 工具给其他客户端使用。

## 按请求读代码

| 类 | 做什么 | 阅读起点 |
| --- | --- | --- |
| `AuthInterceptor`、`JwtUtil` | 验 JWT，把用户 ID 放进请求，检查管理权限 | `preHandle` |
| `ChatController` | 接收同步或流式请求，并传递用户 ID 和可选会话标识 | `chat`、`chatStream` |
| `RagService` | 串起危机检测、会话、缓存、改写、检索、生成、回填 | `begin`、`retrieveChunks`、`finish` |
| `ChatClientConfig`、`AiConfig` | 装配 Spring AI 客户端和线程池，配置模型提供方和重排 | `campusChatClient` |
| `ConversationMemory` | 按登录用户和会话保存最近六组问答，Redis 不通时切到本机 | `history`、`add` |
| `RagRedis`、`AnswerCache` | Redis 短暂失败后先跳过，缓存带引用的首轮政策答案 | `attempt`、`generation` |
| `KnowledgeChunkMapper` | SQL 匹配全部或部分关键词，只查已导入完成的文档 | `searchByAllKeywords`、`searchByAnyKeyword` |
| `EmbeddingService`、`VectorStoreService`、`MilvusService` | 生成问题向量，按相似度检索并返回分块 ID | `embed`、`search` |
| `RerankService` | 对候选片段做二次相关性排序 | `rank` |
| `DocumentService`、`KnowledgeBaseInitializer` | 导入、清洗和切片，启动时检查内置手册，文档变动后使缓存失效 | `ingest`、`chunkText`、`run` |
| `SystemConfigService` | 读写数据库中的提示词、关键词映射和危机词，编辑后使答案缓存失效 | `getConfig`、`updateConfig` |
| `ChatLogService`、`CrisisAlertService` | 记录问答与引用，匹配危机词时先建告警 | `createLog`、`createAlert`、`updateAnswer` |
| `CampusMcpTools` | 注册两项只读工具，复用受限的手册检索并提供校方联系信息 | `campusToolCallbacks` |

```mermaid
flowchart TD
    A[原始问题和可选会话 ID] --> B[检测危机词并记录告警]
    B --> C[按用户和会话取历史]
    C --> D{首轮答案缓存命中？}
    D -->|命中| H[返回引用和答案]
    D -->|未命中| E[需要时将追问改写成独立问句]
    E --> F[关键词 + 可选向量，合并去重最多 15 条]
    F --> G[可选 Rerank，默认取前 5 条]
    G --> I[原问题 + 历史 + 引用交给 ChatClient]
    I --> J[记录完整答案与当前一轮]
    J --> H
```

流式接口先写出引用，在模型生成过程中逐段发送 `chunk`，在完整答案回填后发送 `done`。

## 面试常问

**Spring AI 在项目里解决了什么？**

我把千问和 DeepSeek 当作 OpenAI 兼容服务，通过同一个 `ChatClient` 发普通和流式请求。模型和 URL 由配置选择，系统提示词每次从现有数据库配置服务读取。浏览器端仍走 Spring MVC 的 `SseEmitter`，上游流交给 Spring AI。事件写出和日志回填放在有大小上限的线程池，超时和断连时会取消上游订阅。

**ChatMemory 怎么实现？为什么保存一轮而不是单独两条消息？**

一次成功回答后，把原问题和完整答案保存为一条记录，每次保留最新六轮。这样淘汰时问答一起移除。发给模型前再展开成用户消息和助手消息。Redis 用脚本原子追加、裁剪和续期，默认只保留 30 分钟。本机有会话容量上限，Redis 故障时用最近的本机快照继续回答。用户 ID 参与 Redis 的键，另一个用户使用相同会话 ID 也读不到这段历史。

**为什么做 Query Rewrite？**

「那到期怎么回来？」单独检索时没有「休学」和「复学」等词。系统只在有历史并且问题短或带指代时，取最近一到两轮，用低温度让模型把它变成完整问句。改写只影响检索，正式回答仍用原问题和会话历史。改写超过三秒或调用失败，就继续搜原问题。

**混合检索、Rerank 各自做什么？**

关键词擅长找「休学」「违章电器」这类政策词，向量可以补上语义接近的表达。两路合并，按分块 ID 去重并限制候选规模。Rerank 一次比较问题和这组文本，按相关性重排并过滤低分片段，默认最多选五条给模型。重排失败时沿用粗召回顺序。Rerank 的收益应看引用是否命中，再比较增加的延迟。

**Redis 的会话记忆和答案缓存有什么区别？**

会话是某个用户的历史，用来理解续问。答案缓存给无历史的同题政策咨询复用，内容包括引用。缓存不会复用危机问题的答案。上传、删除文档或修改系统配置会换缓存版本，旧键靠 TTL 清理。这样编辑前还在生成的答案也只能写进旧版本。Redis 挂掉时直接生成答案，会话在本机继续保留。

**MCP 在这里怎么用？**

支持 SSE 的客户端连接后，可以列出两个工具，按工具定义传入问题或部门关键词。手册工具复用原文检索并限定在内置手册范围，返回摘要和出处。联系方式工具直接查询内置清单。它们都可以在没有模型生成能力时独立使用。

**怎么说明项目确实可用？**

单元测试覆盖切片长度和重叠边界、重排两种协议及失败回退、记忆窗口和本机淘汰、MCP 工具输出。端到端可以用空白 H2 库启动，在可选服务缺席时调用登录、同步、SSE 和两个 MCP 工具。模型回答质量则用评估题集抽查引用与事实，尤其看连续两轮是否引用正确的条款。
