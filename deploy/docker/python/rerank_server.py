"""
bge-reranker-v2-m3 本地服务

作用：
    给「问题 + 候选文档」逐对打分，重新排序。
    向量检索是"分别编码再比距离"，它是"一起看再判断"，
    所以能把"词汇重叠但答非所问"的段落压下去。

接口：
    GET  /health   → {"status":"ok","model":"bge-reranker-v2-m3"}
    POST /rerank   → 请求 {"query":"...", "documents":["...","..."], "topK":5}
                      响应 {"results":[{"index":0,"score":0.99}, ...]}

启动：
    python rerank_server.py --model <模型目录> --port 8002
"""

import argparse
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from sentence_transformers import CrossEncoder

MODEL = None
MODEL_NAME = "bge-reranker-v2-m3"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        print("[%s] %s" % (time.strftime("%H:%M:%S"), fmt % args), flush=True)

    def _send(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            self._send(200, {"status": "ok", "model": MODEL_NAME})
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/rerank":
            self._send(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", 0))
            data = json.loads(self.rfile.read(length).decode("utf-8"))

            query = data.get("query")
            documents = data.get("documents") or []
            top_k = int(data.get("topK") or len(documents))

            if not query or not documents:
                self._send(400, {"error": "query 和 documents 不能为空"})
                return

            t0 = time.time()
            pairs = [(query, doc) for doc in documents]
            scores = MODEL.predict(pairs, show_progress_bar=False, batch_size=8)
            cost = time.time() - t0

            ranked = sorted(
                ({"index": i, "score": round(float(s), 4)} for i, s in enumerate(scores)),
                key=lambda x: -x["score"],
            )[:top_k]

            self._send(200, {
                "model": MODEL_NAME,
                "count": len(documents),
                "elapsedMs": int(cost * 1000),
                "results": ranked,
            })
        except Exception as e:
            self._send(500, {"error": str(e)})


def main():
    global MODEL
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--port", type=int, default=8002)
    ap.add_argument("--host", default="127.0.0.1")
    args = ap.parse_args()

    print("加载重排模型: " + args.model, flush=True)
    t0 = time.time()
    MODEL = CrossEncoder(args.model, device="cpu")
    print("加载完成，耗时 %.1f 秒" % (time.time() - t0), flush=True)

    # 预热：第一次推理会慢，先跑一次
    MODEL.predict([("预热", "预热文本")], show_progress_bar=False)
    print("预热完成", flush=True)

    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print("监听 http://%s:%d" % (args.host, args.port), flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
