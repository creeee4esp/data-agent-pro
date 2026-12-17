# Copyright 2024-2026 the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""带缓存的 Embedding 代理：对外提供 OpenAI 兼容的 POST /v1/embeddings，先查本地向量缓存，没命中的再转发给上游（Ollama）。

用途：导入测试数据时，后端照常调用 Embedding 接口，已缓存过的文本直接返回缓存里的向量，不用重新计算。
缓存格式与 Java 端 FileEmbeddingCacheStore / CachingEmbeddingModel 相同（评测时生成的缓存可以直接用）：
  - 目录：<cache-root>/<模型名，非 [A-Za-z0-9._-] 的字符替换为 _>/<key 前两位>/<key>.bin
  - key：SHA-256(模型名 + "\\n" + 文本) 的十六进制小写
  - 文件：大端 int 维度 + 大端 float32 * 维度
没命中的向量会写回缓存。GET /stats 返回命中数和未命中数。

只用标准库。运行：
  python tools/seed/embedding_cache_proxy.py --port 11434 --upstream http://127.0.0.1:11435
"""
import argparse
import hashlib
import json
import os
import re
import struct
import sys
import tempfile
import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
DEFAULT_CACHE = REPO / "data-agent-management" / "target" / "embedding-cache"
NO_PROXY = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class Cache:

    def __init__(self, root):
        self.root = Path(root)
        self.lock = threading.Lock()
        self.hits = 0
        self.misses = 0

    def _path(self, model, text):
        key = hashlib.sha256((model + "\n" + text).encode("utf-8")).hexdigest()
        return self.root / re.sub(r"[^A-Za-z0-9._-]", "_", model) / key[:2] / (key + ".bin")

    def get(self, model, text):
        path = self._path(model, text)
        try:
            data = path.read_bytes()
        except FileNotFoundError:
            return None
        dim = struct.unpack(">i", data[:4])[0]
        if len(data) != 4 + 4 * dim:
            return None
        return list(struct.unpack(f">{dim}f", data[4:]))

    def put(self, model, text, vector):
        path = self._path(model, text)
        path.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=path.parent, suffix=".tmp")
        with os.fdopen(fd, "wb") as f:
            f.write(struct.pack(f">i{len(vector)}f", len(vector), *vector))
        os.replace(tmp, path)

    def count(self, hits, misses):
        with self.lock:
            self.hits += hits
            self.misses += misses
            return self.hits, self.misses


def make_handler(cache, upstream, upstream_path, verbose=False):

    class Handler(BaseHTTPRequestHandler):

        def log_message(self, fmt, *args):
            if verbose:
                print(self.address_string(), fmt % args, dict(self.headers), flush=True)

        # 保持连接复用；请求体必须读完，否则同一连接上的下一个请求会错位
        protocol_version = "HTTP/1.1"

        def _read_body(self):
            # Spring AI（JDK HttpClient）发送 chunked 请求体，没有 Content-Length
            if "chunked" in self.headers.get("Transfer-Encoding", "").lower():
                chunks = []
                while True:
                    size = int(self.rfile.readline().split(b";")[0].strip(), 16)
                    if size == 0:
                        while self.rfile.readline() not in (b"\r\n", b"\n", b""):
                            pass
                        return b"".join(chunks)
                    chunks.append(self.rfile.read(size))
                    self.rfile.readline()
            return self.rfile.read(int(self.headers.get("Content-Length", 0)))

        def _reply(self, status, body):
            data = json.dumps(body).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if self.path == "/stats":
                hits, misses = cache.count(0, 0)
                self._reply(200, {"hits": hits, "misses": misses})
            else:
                self._reply(404, {"error": "not found"})

        def do_POST(self):
            if not self.path.rstrip("/").endswith("/embeddings"):
                self._reply(404, {"error": "only POST /v1/embeddings is supported"})
                return
            request = json.loads(self._read_body() or b"{}")
            model = request.get("model", "")
            texts = request.get("input", [])
            if isinstance(texts, str):
                texts = [texts]
            vectors = [cache.get(model, t) for t in texts]
            missing = [i for i, v in enumerate(vectors) if v is None]
            if missing:
                body = dict(request, input=[texts[i] for i in missing])
                req = urllib.request.Request(upstream.rstrip("/") + upstream_path, data=json.dumps(body).encode("utf-8"),
                                             headers={"Content-Type": "application/json"}, method="POST")
                try:
                    with NO_PROXY.open(req, timeout=600) as resp:
                        result = json.loads(resp.read())
                except (urllib.error.URLError, OSError) as e:
                    self._reply(502, {"error": f"upstream {upstream} failed: {e}"})
                    return
                for item in sorted(result["data"], key=lambda d: d["index"]):
                    i = missing[item["index"]]
                    vectors[i] = item["embedding"]
                    cache.put(model, texts[i], item["embedding"])
            hits, misses = cache.count(len(texts) - len(missing), len(missing))
            if (hits + misses) // 1000 != (hits + misses - len(texts)) // 1000:
                print(f"embedded {hits + misses} texts: {hits} from cache, {misses} from upstream", flush=True)
            self._reply(200, {"object": "list", "model": model,
                              "data": [{"object": "embedding", "index": i, "embedding": v} for i, v in enumerate(vectors)],
                              "usage": {"prompt_tokens": 0, "total_tokens": 0}})

    return Handler


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=11434)
    ap.add_argument("--upstream", default="http://127.0.0.1:11435", help="上游 Embedding 服务地址（Ollama）")
    ap.add_argument("--upstream-path", default="/v1/embeddings")
    ap.add_argument("--verbose", action="store_true", help="打印每个请求")
    ap.add_argument("--cache-dir", default=str(DEFAULT_CACHE), help="缓存根目录（下面是按模型名分的子目录）")
    args = ap.parse_args()
    cache = Cache(args.cache_dir)
    if not cache.root.is_dir():
        print(f"warning: cache dir {cache.root} does not exist, every text goes to upstream", file=sys.stderr)
    server = ThreadingHTTPServer((args.host, args.port), make_handler(cache, args.upstream, args.upstream_path, args.verbose))
    print(f"embedding cache proxy on http://{args.host}:{args.port} -> {args.upstream}, cache {cache.root}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
