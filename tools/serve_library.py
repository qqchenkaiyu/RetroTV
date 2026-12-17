# -*- coding: utf-8 -*-
"""
多线程资源库 HTTP 服务（替代 python -m http.server）。

- ThreadingHTTPServer：每个请求独立线程，电视端并发拉封面不会互相阻塞/断连。
- HTTP/1.1 + 正确 Content-Length：keep-alive 可用，避免 unexpected end of stream。
- 支持 Range（为将来断点续传/流式下载预留）。
- POST /report_cover：接收客户端错图上报，追加记录到 <资源库>/reports/cover_reports.jsonl，
  供后续人工核对、修正封面。
- POST /cover_candidates：按标题/系统复用 tools/fetch_covers2.py 的中文→盒绘词典，从 libretro
  盒绘清单里挑出最多 6 张候选封面并下载缩略图缓存到 <资源库>/candidates/<id>/，返回候选列表。
- POST /choose_cover：客户端选定某张候选图后，服务端把候选图覆盖到该游戏的封面文件，
  并在 cover_reports.jsonl 追加 reason=picked_cover 记录（含 chosen/target）。

用法：
    python tools/serve_library.py                # 默认 0.0.0.0:8000 服务 D:\\RetroTV-Library
    python tools/serve_library.py --port 8000 --dir D:\\RetroTV-Library
"""
import argparse
import base64
import concurrent.futures as cf
import gzip
import hashlib
import io
import json
import os
import re
import shutil
import socketserver
import subprocess
import threading
import time
import urllib.parse
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_DIR = r"D:\RetroTV-Library"
DEFAULT_PORT = 8000
MAX_REPORT_BODY = 16 * 1024
MAX_CANDIDATES = 6
_report_lock = threading.Lock()
_cover_lock = threading.Lock()
_boxlist_cache = {}
_boxlist_lock = threading.Lock()
_candidate_locks = {}
_candidate_locks_guard = threading.Lock()


def _tools_dir():
    return os.path.dirname(os.path.abspath(__file__))


def _load_fc():
    """延迟加载 tools/fetch_covers2.py 里的中文→盒绘匹配词典。"""
    import sys
    tools = _tools_dir()
    if tools not in sys.path:
        sys.path.insert(0, tools)
    import fetch_covers2 as fc
    return fc


def _candidate_lock(safe_id):
    with _candidate_locks_guard:
        lk = _candidate_locks.get(safe_id)
        if lk is None:
            lk = threading.Lock()
            _candidate_locks[safe_id] = lk
        return lk


def _safe_id(gid):
    return re.sub(r"[^A-Za-z0-9._-]", "_", gid)[:80] or "game"


def _boxlist(fc, system):
    key = fc.SYSTEM_BOX.get(system, "")
    if not key:
        return []
    with _boxlist_lock:
        if key in _boxlist_cache:
            return _boxlist_cache[key]
    boxes = fc.load_boxlist(system)
    with _boxlist_lock:
        _boxlist_cache[key] = boxes
    return boxes


def _candidate_keys(fc, title):
    """返回 (具体别名 keys, 兜底别名 keys)。

    具体别名只取标题命中的「最长中文关键词」对应的别名（如 口袋妖怪 红宝石 只取 ruby，
    不会把 口袋妖怪 的通用别名带进来导致红/蓝/绿宝石全混在一起）；标题自带的英文片段
    也归入具体别名。兜底别名是其余命中的中文关键词，具体别名命中不足时再补位。
    """
    ct = fc.cleaned_title(title)
    hay = fc.cjk_compact(ct)
    hits = []
    for zh, aliases in fc.ZH_ALIAS.items():
        zc = fc.cjk_compact(zh)
        if zc and zc in hay:
            hits.append((len(zc), aliases))
    hits.sort(key=lambda x: -x[0])
    specific, generic = [], []
    if hits:
        top = hits[0][0]
        for length, aliases in hits:
            (specific if length == top else generic).extend(aliases)
    specific.extend(fc.english_fragments(title))

    def norm_keys(raw):
        seen, out = set(), []
        for c in raw:
            k = fc.norm(c)
            if len(k) >= 4 and k not in seen:
                seen.add(k)
                out.append(k)
        return out

    spec = norm_keys(specific)
    gen = [k for k in norm_keys(generic) if k not in spec]
    return spec, gen


def _region_rank(name):
    low = name.lower()
    if "(usa, europe)" in low or "(usa)" in low or "(world)" in low:
        return 0
    if "(europe)" in low:
        return 1
    if "(japan)" in low:
        return 2
    return 3


def _rank_candidates(fc, title, system, limit=MAX_CANDIDATES):
    boxes = _boxlist(fc, system)
    spec, gen = _candidate_keys(fc, title)
    ordered, seen = [], set()
    for keys in (spec, gen):
        if not keys:
            continue
        scored = []
        for name, tk in boxes:
            best = 0
            for gk in keys:
                s = fc.match_score(gk, tk)
                if s > best:
                    best = s
            if best > 0:
                scored.append((best, name))
        scored.sort(key=lambda x: (-x[0], _region_rank(x[1]), x[1]))
        for _, name in scored:
            if name in seen:
                continue
            seen.add(name)
            ordered.append(name)
            if len(ordered) >= limit:
                return ordered
    return ordered


def _download_boxart_png(fc, system, filename, out_path):
    platform = fc.SYSTEM_REPO.get(system)
    if not platform:
        raise RuntimeError("unsupported system: %s" % system)
    ep = "/contents/" + urllib.parse.quote(platform + "/Named_Boxarts/" + filename, safe="/")
    r = subprocess.run(
        ["gh", "api", "repos/" + fc.REPO + ep, "--jq", ".content"],
        text=True, capture_output=True, timeout=45,
    )
    if r.returncode != 0:
        raise RuntimeError((r.stderr or "").strip()[:160] or "gh api failed")
    data = base64.b64decode("".join(r.stdout.split()))
    from PIL import Image
    img = Image.open(io.BytesIO(data)).convert("RGB")
    img = img.resize((200, 120), Image.LANCZOS)
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    tmp = out_path + ".part"
    img.save(tmp, "PNG", optimize=True)
    os.replace(tmp, out_path)


def build_candidates(library_dir, gid, title, system):
    """为该游戏找出最多 MAX_CANDIDATES 张候选盒绘并缓存缩略图，返回 (items, note)。"""
    if not title:
        return [], "missing title"
    safe = _safe_id(gid)
    cdir = os.path.join(library_dir, "candidates", safe)
    meta_path = os.path.join(cdir, "meta.json")
    with _candidate_lock(safe):
        # 同 id + 同标题/系统时直接复用已下载的候选（秒回）。
        try:
            meta = json.load(open(meta_path, encoding="utf-8"))
            if meta.get("title") == title and meta.get("system") == system:
                items = []
                for it in meta.get("items", []):
                    fn = os.path.basename(str(it.get("file", "")))
                    full = os.path.join(cdir, fn)
                    if fn and os.path.isfile(full) and os.path.getsize(full) > 0:
                        items.append({
                            "name": str(it.get("name", "")),
                            "url": "candidates/%s/%s" % (safe, fn),
                        })
                if items:
                    return items[:MAX_CANDIDATES], ""
        except Exception:
            pass
        try:
            fc = _load_fc()
        except Exception as e:
            return [], "matching module unavailable: %s" % e
        names = _rank_candidates(fc, title, system)
        if not names:
            return [], "no matching boxart"
        os.makedirs(cdir, exist_ok=True)

        def job(pair):
            idx, name = pair
            fn = "%d_%s.png" % (idx, hashlib.sha1(name.encode("utf-8")).hexdigest()[:8])
            out = os.path.join(cdir, fn)
            if os.path.isfile(out) and os.path.getsize(out) > 0:
                return idx, name, fn
            try:
                _download_boxart_png(fc, system, name, out)
                return idx, name, fn
            except Exception:
                return idx, name, None

        done = []
        with cf.ThreadPoolExecutor(max_workers=4) as ex:
            for idx, name, fn in ex.map(job, list(enumerate(names))):
                if fn:
                    done.append((idx, name, fn))
        if not done:
            return [], "download failed (gh api unavailable?)"
        done.sort(key=lambda x: x[0])
        meta_items = [{
            "name": name[:-4] if name.lower().endswith(".png") else name,
            "file": fn,
        } for _, name, fn in done]
        meta = {
            "id": gid, "title": title, "system": system,
            "time": time.strftime("%Y-%m-%d %H:%M:%S"), "items": meta_items,
        }
        try:
            tmp = meta_path + ".part"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(meta, f, ensure_ascii=False, indent=1)
            os.replace(tmp, meta_path)
        except Exception:
            pass
        return [{"name": it["name"], "url": "candidates/%s/%s" % (safe, it["file"])}
                for it in meta_items], ""


def _cover_rel_for(library_dir, gid, cover_field):
    """定位该游戏的当前封面相对路径：优先查 index.json（以 id 为准），其次用客户端传的封面 URL。"""
    try:
        doc = json.load(open(os.path.join(library_dir, "index.json"), encoding="utf-8"))
        for g in doc.get("games", []):
            if str(g.get("id")) == gid:
                rel = str(g.get("cover") or "").split("?", 1)[0].strip()
                if rel:
                    return urllib.parse.unquote(rel).lstrip("/")
    except Exception:
        pass
    if cover_field:
        try:
            rel = urllib.parse.unquote(urllib.parse.urlparse(cover_field).path).lstrip("/")
            if rel:
                return rel
        except Exception:
            pass
    return ""


def pick_cover(library_dir, payload):
    """把候选图覆盖到游戏当前封面文件，返回 (cover_rel, target_name) 或 (None, error)。"""
    rel_cand = urllib.parse.unquote(str(payload.get("candidate", "")).strip()).lstrip("/")
    cand_root = os.path.normpath(os.path.join(library_dir, "candidates"))
    cand_full = os.path.normpath(os.path.join(library_dir, rel_cand.replace("/", os.sep)))
    if (not rel_cand.startswith("candidates/") or not cand_full.startswith(cand_root + os.sep)
            or not os.path.isfile(cand_full)):
        return None, "invalid candidate"
    gid = str(payload.get("id", "")).strip()
    rel = _cover_rel_for(library_dir, gid, str(payload.get("cover", "")))
    covers_root = os.path.normpath(os.path.join(library_dir, "covers"))
    target = os.path.normpath(os.path.join(library_dir, rel.replace("/", os.sep))) if rel else ""
    if not rel or not target.startswith(covers_root + os.sep):
        return None, "cover target not found"
    os.makedirs(os.path.dirname(target), exist_ok=True)
    with _cover_lock:
        tmp = target + ".part"
        shutil.copyfile(cand_full, tmp)
        os.replace(tmp, target)
    return "covers/" + os.path.basename(target), os.path.basename(target)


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
        # 候选封面缩略图在 /candidates/... 下，目录不存在时按普通静态文件 404。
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
        # 错图上报 / 候选封面查询 / 选定候选封面：请求体读干净再按路径分发。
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
        if path not in ("/report_cover", "/cover_candidates", "/choose_cover"):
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
        if path == "/cover_candidates":
            self._handle_candidates(payload)
        elif path == "/choose_cover":
            self._handle_choose(payload)
        else:
            self._handle_report(payload)

    def _append_report(self, record):
        reports_dir = os.path.join(self.directory, "reports")
        os.makedirs(reports_dir, exist_ok=True)
        report_file = os.path.join(reports_dir, "cover_reports.jsonl")
        line = json.dumps(record, ensure_ascii=False)
        with _report_lock:
            with open(report_file, "a", encoding="utf-8") as f:
                f.write(line + "\n")
        try:
            import sys
            sys.stderr.write("[report] %s %s %s\n" % (record.get("id", ""), record.get("title", ""), record.get("reason", "")))
            sys.stderr.flush()
        except Exception:
            pass

    def _handle_report(self, payload):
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
            self._append_report(record)
            self._send_json(200, {"ok": True})
        except Exception as e:
            self._send_json(500, {"ok": False, "error": "save failed: %s" % e})

    def _handle_candidates(self, payload):
        gid = str(payload.get("id", "")).strip()
        if not gid:
            self._send_json(400, {"ok": False, "error": "missing id"})
            return
        title = str(payload.get("title", ""))[:300]
        system = str(payload.get("system", "")).lower()[:32]
        try:
            items, note = build_candidates(self.directory, gid, title, system)
        except Exception as e:
            self._send_json(500, {"ok": False, "error": "candidates failed: %s" % e})
            return
        try:
            import sys
            sys.stderr.write("[cand] %s %s -> %d %s\n" % (gid, title, len(items), note))
            sys.stderr.flush()
        except Exception:
            pass
        self._send_json(200, {"ok": True, "id": gid, "candidates": items, "note": note})

    def _handle_choose(self, payload):
        gid = str(payload.get("id", "")).strip()
        if not gid:
            self._send_json(400, {"ok": False, "error": "missing id"})
            return
        try:
            cover_rel, target = pick_cover(self.directory, payload)
        except Exception as e:
            self._send_json(500, {"ok": False, "error": "choose failed: %s" % e})
            return
        if not cover_rel:
            self._send_json(400, {"ok": False, "error": target})
            return
        record = {
            "time": time.strftime("%Y-%m-%d %H:%M:%S"),
            "ip": self.client_address[0] if self.client_address else "",
            "id": gid[:200],
            "title": str(payload.get("title", ""))[:300],
            "system": str(payload.get("system", ""))[:32],
            "cover": str(payload.get("cover", ""))[:500],
            "reason": "picked_cover",
            "chosen": str(payload.get("candidate", ""))[:200],
            "chosen_name": str(payload.get("name", ""))[:200],
            "target": cover_rel[:300],
        }
        try:
            self._append_report(record)
        except Exception:
            pass
        self._send_json(200, {"ok": True, "cover": cover_rel, "target": target})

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
