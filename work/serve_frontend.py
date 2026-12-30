"""
本地预览服务器：静态页面 + /api 反代到网关。

用途：不装 nginx 也能在浏览器里打开 docker/nginx/html 下的前端页面。
  /api/xxx   -> http://127.0.0.1:10010/xxx   （网关，去掉 /api 前缀，与服务器 nginx 规则一致）
  /agent/    -> http://127.0.0.1:8800/agent/ （Python Agent 服务，没启动时返回 502）
  其他        -> docker/nginx/html 下的静态文件

启动：python work/serve_frontend.py  [port]
"""
import http.server
import mimetypes
import os
import socketserver
import sys
import urllib.error
import urllib.request

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "docker", "nginx", "html")
ROOT = os.path.normpath(ROOT)
GATEWAY = "http://127.0.0.1:10010"
AGENT = "http://127.0.0.1:8800"
PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8888

for ext, typ in ((".js", "application/javascript"), (".css", "text/css"),
                 (".svg", "image/svg+xml"), (".json", "application/json"),
                 (".woff2", "font/woff2")):
    mimetypes.add_type(typ, ext)


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=ROOT, **kwargs)

    def log_message(self, fmt, *args):
        sys.stderr.write("[web] %s %s\n" % (self.address_string(), fmt % args))

    def _proxy(self, base, path):
        url = base + path
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        req = urllib.request.Request(url, data=body, method=self.command)
        for h in ("Content-Type", "Authorization", "X-Trace-Id", "Accept", "Cookie", "token"):
            v = self.headers.get(h)
            if v:
                req.add_header(h, v)
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                data = r.read()
                self.send_response(r.status)
                for k, v in r.headers.items():
                    if k.lower() in ("transfer-encoding", "connection", "content-length", "content-encoding"):
                        continue
                    self.send_header(k, v)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
        except urllib.error.HTTPError as e:
            data = e.read()
            self.send_response(e.code)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except Exception as e:
            msg = ("upstream unavailable: %s\n%s" % (url, e)).encode()
            self.send_response(502)
            self.send_header("Content-Length", str(len(msg)))
            self.end_headers()
            self.wfile.write(msg)

    def _route(self):
        if self.path == "/api" or self.path.startswith("/api/"):
            return self._proxy(GATEWAY, self.path[4:] or "/")
        if self.path.startswith("/agent/") or self.path == "/chat":
            return self._proxy(AGENT, self.path)
        return None

    def do_GET(self):
        if self._route() is None:
            super().do_GET()

    def do_POST(self):
        if self._route() is None:
            self.send_error(405, "static server only accepts GET")

    do_PUT = do_POST
    do_DELETE = do_POST


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


if __name__ == "__main__":
    if not os.path.isdir(ROOT):
        sys.exit("静态目录不存在: %s" % ROOT)
    with Server(("127.0.0.1", PORT), Handler) as httpd:
        print("serving %s  ->  http://127.0.0.1:%d  (api -> %s)" % (ROOT, PORT, GATEWAY), flush=True)
        httpd.serve_forever()
