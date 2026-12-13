# 埃夫特手册检索

把本机的「设备手册 RAG 检索」通过 **MCP（Model Context Protocol）** 接入 DeepSeek Harness。

## 它做什么

提供一个 MCP 工具 `search_manual`：

- 在埃夫特机器人使用维护手册（465 个知识片段）中语义检索
- 两阶段检索：bge-m3 向量召回 10 条 → bge-reranker 精排取前 5
- 内置实体校验：问一个不存在的型号时返回"没找到"，而不是拿相似内容硬凑
- 返回带页码和章节的原文，便于引用

## 前置条件

以下三个服务必须在本机运行，否则工具调用会失败：

| 服务 | 地址 | 启动方式 |
|---|---|---|
| pgvector | `localhost:5433` | Docker：`docker start pgvector` |
| bge-m3 embedding | `localhost:8001` | `启动Embedding服务.bat` |
| bge-reranker | `localhost:8002` | `rerank_server.py` |

## 启动方式

Harness 通过 stdio 拉起这个命令：

```
cmd /c D:\AI学习\Demo\AiTest\mcp-server.bat
```

该脚本用 `%~dp0` 解析自身目录，因此不依赖工作目录。

## 限制

- **仅 stdio 传输**：只能在本机使用；跨机器需要改为 HTTP 传输
- **首次调用较慢**：约 7–8 秒，其中精排约占 6.8 秒（CPU 推理）
- **依赖服务在线**：任一下游服务停止，工具调用即失败
- **语料固定**：只包含当前已入库的两本手册；新增文档需要重新建索引

## 为什么用 MCP

同一个 Server 可以被任何 MCP 客户端调用（Claude Desktop、Cursor、VS Code 扩展、自研 Agent），
不需要为每个客户端单独开发。
