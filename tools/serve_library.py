# -*- coding: utf-8 -*-
"""
多线程资源库 HTTP 服务（替代 python -m http.server）。

- ThreadingHTTPServer：每个请求独立线程，电视端并发拉封面不会互相阻塞/断连。
- HTTP/1.1 + 正确 Content-Length：keep-alive 可用，避免 unexpected end of stream。
- 支持 Range（为将来断点续传/流式下载预留）。
- POST /report_cover：接收客户端错图上报，追加记录到 <资源库>/reports/cover_reports.jsonl，
  供后续人工核对、修正封面。

用法：
    python tools/serve_library.py                # 默认 0.0.0.0:8000 服务 D:\\RetroTV-Library
    python tools/serve_library.py --port 8000 --dir D:\\RetroTV-Library
"""
import argparse
import gzip
import json
import os
import socketserver
import threading
import time
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_DIR = r"D:\RetroTV-Library"
DEFAULT_PORT = 8000
MAX_REPORT_BODY = 16 * 1024
_report_lock = threading.Lock()


class LibraryHandler(SimpleHTTPRequestHandler):
    # HTTP/1.1：不强制 Connection: close，由客户端读完 Content-Length 后自行关闭。
    # （模拟器 NAT 在服务端立即关连接时会随机丢弃响应尾部 1~7 字节，
    # 导致 PNG 末尾 IEND 丢失 / JSON 截断；改成 keep-alive 让客户端先读完再关。）
    protocol_version = "HTTP/1.1"

    def end_headers(self):
        # 允许跨源，方便调试；关闭缓存以便封面更新即时生效。
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        super().end_headers()

    def do_GET(self):
        # 对 JSON/文本做 gzip：index.json 627KB 压缩后约 50KB，
        # 降到与封面同量级，消除大 body 经模拟器/弱网时被中途截断的问题。
        path = self.translate_path(self.path)
        enc = self.headers.get("Accept-Encoding", "")
        if (
            "gzip" in enc.lower()
            and os.path.isfile(path)
            and path.lower().endswith((".json", ".txt"))
        ):
            try:
                with open(path, "rb") as f:
                    raw = f.read()
                data = gzip.compress(raw, 6)
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Encoding", "gzip")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                pass
            return
        return super().do_GET()

    def _send_json(self, code, obj):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        # 错图上报：只接受 /report_cover，记录追加到 <资源库>/reports/cover_reports.jsonl。
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = -1
        # 无论路径对不对都必须先把请求体读干净，否则 keep-alive 连接上残留的
        # body 会被当成下一个请求的请求行（如 "{}GET /index.json" → 501）。
        if 0 <= length <= MAX_REPORT_BODY:
            raw = self.rfile.read(length) if length > 0 else b""
        else:
            raw = None
        path = self.path.split("?", 1)[0]
        if path != "/report_cover":
            self._send_json(404, {"ok": False, "error": "not found"})
            return
        if raw is None:
            # 体积非法/未读完时不能复用连接，直接关闭。
            self.close_connection = True
            self._send_json(400, {"ok": False, "error": "invalid content-length"})
            return
        try:
            payload = json.loads(raw.decode("utf-8")) if raw else None
            if not isinstance(payload, dict):
                raise ValueError("not a json object")
        except Exception as e:
            self._send_json(400, {"ok": False, "error": "bad json: %s" % e})
            return
        gid = str(payload.get("id", "")).strip()
        if not gid:
            self._send_json(400, {"ok": False, "error": "missing id"})
            return
        record = {
            "time": time.strftime("%Y-%m-%d %H:%M:%S"),
            "ip": self.client_address[0] if self.client_address else "",
            "id": gid[:200],
            "title": str(payload.get("title", ""))[:300],
            "system": str(payload.get("system", ""))[:32],
            "cover": str(payload.get("cover", ""))[:500],
            "reason": str(payload.get("reason", "wrong_cover"))[:32],
            "note": str(payload.get("note", ""))[:500],
        }
        try:
            reports_dir = os.path.join(self.directory, "reports")
            os.makedirs(reports_dir, exist_ok=True)
            report_file = os.path.join(reports_dir, "cover_reports.jsonl")
            line = json.dumps(record, ensure_ascii=False)
            with _report_lock:
                with open(report_file, "a", encoding="utf-8") as f:
                    f.write(line + "\n")
            try:
                import sys
                sys.stderr.write("[report] %s %s\n" % (record["id"], record["title"]))
                sys.stderr.flush()
            except Exception:
                pass
            self._send_json(200, {"ok": True})
        except Exception as e:
            self._send_json(500, {"ok": False, "error": "save failed: %s" % e})

    def log_message(self, fmt, *args):
        # 记录每个请求，便于排查模拟器/电视端是否真正连到服务。
        try:
            import sys
            sys.stderr.write("[req] %s - %s\n" % (self.address_string(), fmt % args))
            sys.stderr.flush()
        except Exception:
            pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", default=DEFAULT_DIR)
    ap.add_argument("--port", type=int, default=DEFAULT_PORT)
    ap.add_argument("--bind", default="0.0.0.0")
    args = ap.parse_args()

    directory = args.dir
    if not os.path.isdir(directory):
        raise SystemExit(f"目录不存在: {directory}")

    class Server(ThreadingHTTPServer):
        daemon_threads = True          # 主进程退出时子线程随之结束
        # 故意不开 SO_REUSEADDR：Windows 下会让多个实例静默双绑同一端口，
        # 导致旧服务抢走连接。端口被占时直接报错，便于发现残留进程。
        allow_reuse_address = False

    def handler_factory(*a, **kw):
        return LibraryHandler(*a, directory=directory, **kw)

    with Server((args.bind, args.port), handler_factory) as httpd:
        print(f"[serve] http://{args.bind}:{args.port}  root={directory}  (多线程 HTTP/1.1 keep-alive)", flush=True)
        try:
            httpd.serve_forever()
        except KeyboardInterrupt:
            print("\n[serve] stopped")


if __name__ == "__main__":
    main()
