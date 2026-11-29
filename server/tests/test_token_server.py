import http.client
import json
import threading

import jwt  # PyJWT, a dependency of livekit-api
import pytest

import token_server


@pytest.fixture(scope="module")
def srv():
    mp = pytest.MonkeyPatch()
    mp.setenv("APP_SECRET", "test-secret")
    mp.setenv("LIVEKIT_API_KEY", "k" * 8)
    mp.setenv("LIVEKIT_API_SECRET", "s" * 32)
    mp.setenv("LIVEKIT_PUBLIC_URL", "ws://example.invalid:7880")
    s = token_server.make_server("127.0.0.1", 0)
    threading.Thread(target=s.serve_forever, daemon=True).start()
    yield s.server_address[1]
    s.shutdown()
    mp.undo()


def call(port, method="POST", path="/token", body=None, auth="Bearer test-secret"):
    c = http.client.HTTPConnection("127.0.0.1", port)
    raw = body if isinstance(body, (bytes, str)) else json.dumps(body)
    h = {"Authorization": auth} if auth else {}
    c.request(method, path, body=raw if body is not None else None, headers=h)
    r = c.getresponse()
    return r.status, r.read()


@pytest.mark.parametrize("auth", [None, "Bearer wrong", "test-secret"])
def test_401(srv, auth):
    status, body = call(srv, body={"owner": "A"}, auth=auth)
    assert status == 401 and body == b""


@pytest.mark.parametrize(
    "body",
    ["not json", {"contact": "x"}, {"owner": ""}, {"owner": "x" * 65}, {"owner": "A", "contact": "y" * 65}, {"owner": 5}, [1]],
)
def test_400(srv, body):
    assert call(srv, body=body)[0] == 400


def test_413(srv):
    assert call(srv, body=b"x" * 5000)[0] == 413


def test_404(srv):
    assert call(srv, path="/other", body={"owner": "A"})[0] == 404
    assert call(srv, method="GET")[0] == 404


def test_200(srv):
    status, body = call(srv, body={"owner": "Varun", "contact": None})
    assert status == 200
    r = json.loads(body)
    assert r["url"] == "ws://example.invalid:7880" and r["room"].startswith("call-") and len(r["room"]) == 17
    claims = jwt.decode(r["token"], "s" * 32, algorithms=["HS256"])
    assert claims["sub"] == "phone" and claims["iss"] == "k" * 8
    v = claims["video"]
    assert v["room"] == r["room"] and v["roomJoin"] and v["canPublish"] and v["canSubscribe"] and v["canPublishData"]
    assert claims["exp"] - claims["nbf"] == 1800
    d = claims["roomConfig"]["agents"][0]
    assert d["agentName"] == "call-assistant" and json.loads(d["metadata"]) == {"owner": "Varun", "contact": None}
