"""The conformance kit (resources/autonomous/protocol/v1/kit.json) on this SDK.

    KIT_TOKEN=.. python3 kit.py connect ws://127.0.0.1:7070/autonomous/ws
    KIT_TOKEN=.. python3 kit.py serve         WSGI; prints the URL it serves (no KIT_TOKEN: this host alone)
    KIT_TOKEN=.. python3 kit.py serve-asgi    the same through ASGI
"""

import asyncio
import json
import os
import socketserver
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from wsgiref import simple_server

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

from autonomous import Autonomous, Context, Refusal  # noqa: E402

KIT = json.loads((HERE.parents[2] / "resources/autonomous/protocol/v1/kit.json").read_text("utf-8"))


def create_kit(**options) -> Autonomous:
    note = {"value": ""}
    counter = {"count": 0}

    def kit_echo(text, mood=None):
        return {"text": text}

    def kit_add(a, b):
        return {"sum": a + b}

    def kit_whoami(ctx: Context):
        return {"actor": ctx.actor}

    def kit_set(value):
        note["value"] = value
        return {"value": value}

    def kit_count(by):
        counter["count"] += by
        return dict(counter)

    def kit_refuse():
        raise Refusal("kit/closed", "the shop is closed", {"opens": 9})

    def kit_fail():
        raise RuntimeError("kit failure")

    async def kit_slow():
        await asyncio.sleep(0.2)
        return {"done": True}

    def kit_admin():
        return {"did": True}

    def kit_both():
        return {"did": "both"}

    def kit_deep(depth):
        value = []
        for _ in range(depth - 1):
            value = [value]
        return value

    handlers = {f.__name__: f for f in (kit_echo, kit_add, kit_whoami, kit_set, kit_count, kit_refuse, kit_fail,
                                        kit_slow, kit_admin, kit_both, kit_deep)}
    reads = {"kit://note": lambda: dict(note), "kit://safe": lambda: {"open": False}}
    kit = Autonomous(**KIT["app"], **options)
    for t in KIT["tools"]:
        kit.tool(handlers[t["name"]], description=t["description"], input=t["input-schema"],
                 scopes=t["scopes"], annotations=t["annotations"])
    for r in KIT["resources"]:
        kit.resource(r["uri"], name=r["name"], description=r["description"], scopes=r.get("scopes"))(reads[r["uri"]])
    return kit


class ThreadingWSGIServer(socketserver.ThreadingMixIn, simple_server.WSGIServer):
    daemon_threads = True


class ClosingServerHandler(simple_server.ServerHandler):
    """wsgiref closes after each reply without saying so, and a client that
    keeps connections then loses the request it sends next. Real WSGI servers
    say so; so does this one."""

    def send_preamble(self):
        super().send_preamble()
        self._write(b"Connection: close\r\n")


simple_server.ServerHandler = ClosingServerHandler


class QuietHandler(simple_server.WSGIRequestHandler):
    def log_message(self, *_args):
        pass


def wsgi_server(app):
    return simple_server.make_server("127.0.0.1", 0, app, server_class=ThreadingWSGIServer, handler_class=QuietHandler)


def asgi_server(app):
    """Just enough of an ASGI server for the kit, on a loop of its own."""
    loop = asyncio.new_event_loop()
    threading.Thread(target=loop.run_forever, daemon=True).start()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"  # keep the connection, as any ASGI server does
        wbufsize = -1  # one segment per reply

        def log_message(self, *_args):
            pass

        def serve(self):
            body = self.rfile.read(int(self.headers.get("content-length") or 0))
            sent = []

            async def receive():
                return {"type": "http.request", "body": body, "more_body": False}

            async def send(event):
                sent.append(event)

            scope = {"type": "http", "method": self.command, "path": self.path, "client": self.client_address,
                     "headers": [(k.lower().encode(), v.encode()) for k, v in self.headers.items()]}
            asyncio.run_coroutine_threadsafe(app(scope, receive, send), loop).result(30)
            start, content = sent
            self.send_response(start["status"])
            for k, v in start["headers"]:
                self.send_header(k.decode(), v.decode())
            self.end_headers()
            self.wfile.write(content["body"])

        do_GET = do_POST = serve

    return ThreadingHTTPServer(("127.0.0.1", 0), Handler)


def main(mode, url=None):
    token = os.environ.get("KIT_TOKEN")
    kit = create_kit()
    if mode == "connect":
        asyncio.run(kit.connect(url, token, on_status=lambda s, info: print(s, info, file=sys.stderr)))
        return
    access = {"token": token} if token else {"loopback": True}
    server = asgi_server(kit.asgi(**access)) if mode == "serve-asgi" else wsgi_server(kit.wsgi(**access))
    print(f"http://127.0.0.1:{server.server_address[1]}/autonomous", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main(*sys.argv[1:])
