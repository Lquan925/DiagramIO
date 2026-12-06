from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json, time
from urllib.parse import urlsplit, parse_qs
class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_GET(self):
        query = parse_qs(urlsplit(self.path).query)
        if query.get("mode") == ["timeout"]: time.sleep(3)
        status = 404 if query.get("mode") == ["missing"] else 200
        body = json.dumps({"path": self.path}).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try: self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError): pass
ThreadingHTTPServer(("0.0.0.0",8080), Handler).serve_forever()
