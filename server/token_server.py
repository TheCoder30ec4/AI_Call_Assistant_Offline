# token_server.py — CONTRACT §1. Stdlib HTTP + livekit-api for the JWT. Never logs owner/contact names.
import hmac
import json
import os
import secrets
import time
from datetime import timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from livekit import api

AGENT_NAME = "call-assistant"
MAX_BODY = 4096
MAX_FIELD = 64


def make_token(owner: str, contact: str | None) -> dict:
    room = "call-" + secrets.token_hex(6)
    token = (
        api.AccessToken(os.environ["LIVEKIT_API_KEY"], os.environ["LIVEKIT_API_SECRET"])
        .with_identity("phone")
        .with_ttl(timedelta(minutes=30))
        .with_grants(
            api.VideoGrants(room_join=True, room=room, can_publish=True, can_subscribe=True, can_publish_data=True)
        )
        .with_room_config(
            api.RoomConfiguration(
                agents=[
                    api.RoomAgentDispatch(
                        agent_name=AGENT_NAME, metadata=json.dumps({"owner": owner, "contact": contact})
                    )
                ]
            )
        )
        .to_jwt()
    )
    return {"url": os.environ["LIVEKIT_PUBLIC_URL"], "token": token, "room": room}


class Handler(BaseHTTPRequestHandler):
    def _reply(self, status: int, body: dict | None = None):
        data = json.dumps(body).encode() if body is not None else b""
        self.send_response(status)
        if data:
            self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        print(f"{self.command} {self.path} {status} {(time.monotonic() - self._t0) * 1000:.0f}ms", flush=True)

    def _handle(self):
        if self.command != "POST" or self.path != "/token":
            return 404, None
        got = self.headers.get("Authorization", "")
        want = "Bearer " + os.environ["APP_SECRET"]
        if not hmac.compare_digest(got.encode(), want.encode()):
            return 401, None
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            return 400, None
        if length > MAX_BODY:
            return 413, None
        try:
            body = json.loads(self.rfile.read(length))
            owner, contact = body["owner"], body.get("contact")
            ok = isinstance(owner, str) and 0 < len(owner.strip()) and len(owner) <= MAX_FIELD
            ok = ok and (contact is None or (isinstance(contact, str) and len(contact) <= MAX_FIELD))
        except (ValueError, KeyError, TypeError, AttributeError):
            return 400, None
        if not ok:
            return 400, None
        return 200, make_token(owner, contact)

    def _go(self):
        self._t0 = time.monotonic()
        status, body = self._handle()
        self._reply(status, body)

    do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = do_HEAD = _go

    def log_message(self, *args):  # default access log would include the path; we log status+latency ourselves
        pass


def make_server(host: str, port: int) -> ThreadingHTTPServer:
    return ThreadingHTTPServer((host, port), Handler)


if __name__ == "__main__":
    srv = make_server(os.getenv("BIND_IP", "127.0.0.1"), 7890)
    print("token server listening", flush=True)
    srv.serve_forever()
