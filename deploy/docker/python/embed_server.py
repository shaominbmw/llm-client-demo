"""
bge-m3 embedding 本地服务

为什么要有这个服务：
    Java 侧不直接加载 PyTorch 模型（要 JNI、要打包一堆动态库），
    而是启动一个本地 HTTP 服务，Java 通过 HTTP 调用。
    这也是很多生产系统的做法：模型跑 Python，业务跑 Java/Go。

启动：
    python embed_server.py --model <模型目录> --port 8001

接口：
    GET  /health          → {"status":"ok","model":"...","dim":1024}
    POST /embed           → 请求 {"texts":["...","..."]}
                            响应 {"dim":1024,"vectors":[[...],[...]]}
"""

import argparse
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from sentence_transformers import SentenceTransformer

MODEL = None
DIM = 0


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
            self._send(200, {"status": "ok", "dim": DIM})
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        # /embed          —— 自定义批量接口
        # /v1/embeddings  —— OpenAI 兼容接口（Java 侧统一走这个）
        if self.path not in ("/embed", "/v1/embeddings"):
            self._send(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", 0))
            raw = self.rfile.read(length).decode("utf-8")
            data = json.loads(raw)

            if self.path == "/v1/embeddings":
                inp = data.get("input")
                texts = inp if isinstance(inp, list) else [inp]
            else:
                texts = data.get("texts") or []

            texts = [t for t in texts if isinstance(t, str) and t.strip()]
            if not texts:
                self._send(400, {"error": "输入不能为空"})
                return

            t0 = time.time()
            vectors = MODEL.encode(texts, normalize_embeddings=True, batch_size=16)
            cost = time.time() - t0

            if self.path == "/v1/embeddings":
                self._send(200, {
                    "object": "list",
                    "model": data.get("model", "bge-m3"),
                    "data": [
                        {"object": "embedding", "index": i, "embedding": v.tolist()}
                        for i, v in enumerate(vectors)
                    ],
                    "usage": {"prompt_tokens": 0, "total_tokens": 0},
                })
            else:
                self._send(200, {
                    "dim": int(vectors.shape[1]),
                    "count": len(texts),
                    "elapsedMs": int(cost * 1000),
                    "vectors": [v.tolist() for v in vectors],
                })
        except Exception as e:
            self._send(500, {"error": str(e)})


def main():
    global MODEL, DIM
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", required=True)
    ap.add_argument("--port", type=int, default=8001)
    ap.add_argument("--host", default="127.0.0.1")
    args = ap.parse_args()

    print("加载模型: " + args.model, flush=True)
    t0 = time.time()
    MODEL = SentenceTransformer(args.model, device="cpu")
    print("加载完成，耗时 %.1f 秒" % (time.time() - t0), flush=True)

    probe = MODEL.encode(["预热"], normalize_embeddings=True)
    DIM = int(probe.shape[1])
    print("向量维度: %d" % DIM, flush=True)

    # 容器里要 --host 0.0.0.0：绑 127.0.0.1 的话别的容器连不进来
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print("监听 http://%s:%d" % (args.host, args.port), flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
