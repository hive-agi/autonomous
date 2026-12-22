import asyncio
import io
import json
import sys
import time
import unittest
import warnings
from pathlib import Path
from typing import Annotated, Any, Literal, Optional

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE.parent / "conformance")]

from autonomous import MAX_BODY_BYTES, Autonomous, Context, Refusal, validator  # noqa: E402
from kit import create_kit  # noqa: E402

AGENT = {"actor": "ada", "scopes": ["read", "write"]}


def call(app, tool, args=None, **who):
    return app.answer({"op": "call", "tool": tool, "args": args or {}, **(who or AGENT)})


def schema_of(app, tool):
    manifest = app.answer({"op": "manifest", "scopes": ["admin"]})["ok"]
    return next(t for t in manifest["tools"] if t["name"] == tool)["input-schema"]


class ValidatorTest(unittest.TestCase):
    def test_says_where_and_accepts_what_matches(self):
        check = validator({
            "type": "object",
            "properties": {
                "sku": {"type": "string", "minLength": 2, "pattern": "^[a-z]+$"},
                "qty": {"type": "integer", "minimum": 1, "maximum": 9},
                "tags": {"type": "array", "items": {"enum": ["a", "b"]}, "uniqueItems": True},
                "to": {"$ref": "#/$defs/address"},
                "when": {"anyOf": [{"type": "null"}, {"type": "string"}]},
            },
            "required": ["sku"],
            "additionalProperties": False,
            "$defs": {"address": {"type": "object", "properties": {"zip": {"type": "string"}}, "required": ["zip"]}},
        })
        self.assertIsNone(check({"sku": "ab", "qty": 1, "tags": ["a", "b"], "to": {"zip": "1"}, "when": None}))
        rows = [
            ({}, "sku"), ({"sku": "a"}, "sku"), ({"sku": "A1"}, "sku"), ({"sku": "ab\n"}, "sku"),
            ({"sku": "ab", "qty": 1.5}, "qty"), ({"sku": "ab", "qty": True}, "qty"), ({"sku": "ab", "qty": 10}, "qty"),
            ({"sku": "ab", "tags": ["c"]}, "tags.0"), ({"sku": "ab", "tags": ["a", "a"]}, "tags"),
            ({"sku": "ab", "to": {}}, "to.zip"), ({"sku": "ab", "when": 3}, "when"), ({"sku": "ab", "extra": 1}, "extra"),
            ([], ""), (None, ""),
        ]
        for value, path in rows:
            with self.subTest(value=value):
                self.assertEqual(list(check(value)), [path])

    def test_numbers_are_json_numbers(self):
        self.assertIsNone(validator({"type": "integer"})(2.0))
        self.assertIsNone(validator({"const": 1})(1.0))
        self.assertIsNotNone(validator({"const": 1})(True))
        self.assertIsNotNone(validator({"enum": [0]})(False))

    def test_a_recursive_schema_is_checked_to_the_bottom(self):
        check = validator({"type": "object", "properties": {"next": {"$ref": "#"}, "n": {"type": "integer"}}})
        self.assertIsNone(check({"n": 1, "next": {"n": 2, "next": {}}}))
        self.assertEqual(list(check({"next": {"next": {"n": "x"}}})), ["next.next.n"])

    def test_an_assertion_it_cannot_check_is_refused(self):
        for s in ({"if": {}}, {"type": "text"}, {"$ref": "https://x.example/s"}, {"$ref": "#/$defs/none"},
                  {"patternProperties": {}, "additionalProperties": False}, {"properties": {"a": {"contains": {}}}}):
            with self.subTest(schema=s), self.assertRaises(TypeError):
                validator(s)


class HintsTest(unittest.TestCase):
    def test_a_function_is_enough_to_declare_a_tool(self):
        app = Autonomous("shop")

        @app.tool
        def cart_add(sku: Annotated[str, "The product", {"minLength": 1}], ctx: Context, qty: int = 1,
                     size: Optional[Literal["s", "m"]] = None, tags: list[str] = [], extra: dict[str, float] = {}):
            "Put a product in the cart."
            return [sku, qty, size, ctx.actor]

        self.assertEqual(schema_of(app, "cart_add"), {
            "type": "object",
            "properties": {
                "sku": {"type": "string", "description": "The product", "minLength": 1},
                "qty": {"type": "integer"},
                "size": {"anyOf": [{"enum": ["s", "m"]}, {"type": "null"}]},
                "tags": {"type": "array", "items": {"type": "string"}},
                "extra": {"type": "object", "additionalProperties": {"type": "number"}},
            },
            "required": ["sku"],
            "additionalProperties": False,
        })
        self.assertEqual(call(app, "cart_add", {"sku": "x"}), {"ok": ["x", 1, None, "ada"]})
        self.assertEqual(cart_add("y", Context("me", ())), ["y", 1, None, "me"], "the function is still itself")
        for args in ({}, {"sku": ""}, {"sku": "x", "qty": "2"}, {"sku": "x", "size": "l"}, {"sku": "x", "ctx": {}},
                     {"sku": "x", "tags": [1]}, {"sku": "x", "nope": 1}):
            with self.subTest(args=args):
                self.assertEqual(call(app, "cart_add", args)["error"]["type"], "invalid-args")

    def test_the_context_is_never_an_argument(self):
        app = Autonomous("x")

        @app.tool(input={"properties": {}})
        def who(ctx: Context, **rest: Any):
            "Say who"
            return ctx.actor

        self.assertEqual(call(app, "who", {"ctx": {"actor": "root"}})["error"]["type"], "invalid-args")
        self.assertEqual(call(app, "who", {"other": 1}), {"ok": "ada"})

    def test_what_it_cannot_declare_it_refuses(self):
        app = Autonomous("x")

        def undocumented(): ...

        def unhinted(a):
            "d"

        def odd(a: complex):
            "d"

        def positional(*a: str):
            "d"

        def fine():
            "d"

        for fn in (undocumented, unhinted, odd, positional):
            with self.subTest(fn=fn.__name__), self.assertRaises(TypeError):
                app.tool(fn)
        for options in ({"name": "has space"}, {"scopes": "read"}, {"input": {"type": "array"}}):
            with self.subTest(options=options), self.assertRaises(TypeError):
                app.tool(fine, **options)


class AnswerTest(unittest.TestCase):
    def test_a_result_that_is_not_json_is_a_refusal(self):
        cyclic: dict = {}
        cyclic["self"] = cyclic
        for value in (cyclic, float("nan"), object(), {1, 2}):
            app = Autonomous("x")
            app.tool(lambda: value, name="t", description="d")
            with self.subTest(value=type(value)):
                self.assertEqual(call(app, "t")["error"]["type"], "tool-threw")

    def test_a_refusal_keeps_its_type_even_when_its_data_cannot_cross(self):
        app = Autonomous("x")

        @app.tool
        def t():
            "d"
            raise Refusal("shop/closed", "closed", object())

        self.assertEqual(call(app, "t"), {"error": {"type": "shop/closed", "message": "closed"}})

    def test_scopes_that_are_not_a_list_of_names_are_never_a_grant(self):
        app = create_kit()
        for scopes in (None, "admin", ["read", 1], {"admin": True}):
            with self.subTest(scopes=scopes):
                answer = app.answer({"op": "call", "tool": "kit_admin", "actor": "a", "scopes": scopes})
                self.assertEqual(answer["error"]["type"], "bad-request")

    def test_a_synchronous_app_is_never_pending(self):
        app = create_kit()
        self.assertEqual(call(app, "kit_slow"), {"ok": {"done": True}})
        self.assertEqual(app.answer({"op": "poll", "id": "x", **AGENT})["error"]["type"], "unknown-op")

    def test_a_stateless_app_has_no_memory_to_offer(self):
        async def ask(app, request):
            return await app.answer_async({**AGENT, **request})
        app = create_kit(stateless=True)
        self.assertEqual(asyncio.run(ask(app, {"op": "call", "tool": "kit_slow"})), {"ok": {"done": True}})
        for op in ("poll", "journal", "lease", "release"):
            with self.subTest(op=op):
                self.assertEqual(asyncio.run(ask(app, {"op": op, "id": "x"}))["error"]["type"], "unknown-op")

    def test_a_plain_function_does_not_hold_up_the_loop(self):
        app = Autonomous("x")

        @app.tool(read_only=True)
        def nap():
            "d"
            time.sleep(0.2)
            return "rested"

        async def scenario():
            pending = await app.answer_async({"op": "call", "tool": "nap", **AGENT})
            self.assertIn("pending", pending)
            again = await app.answer_async({"op": "poll", "id": pending["pending"], **AGENT})
            self.assertEqual(again, pending)
            await asyncio.sleep(0.4)
            return await app.answer_async({"op": "poll", "id": pending["pending"], **AGENT})
        self.assertEqual(asyncio.run(scenario()), {"ok": "rested"})

    def test_removing_changes_the_version_a_bridge_watches(self):
        app = create_kit()
        before = app.answer({"op": "ping"})["ok"]["version"]
        app.remove("kit_echo")
        app.remove("kit_echo")
        self.assertEqual(app.answer({"op": "ping"})["ok"]["version"], before + 1)
        self.assertEqual(call(app, "kit_echo", {"text": "x"})["error"]["type"], "unknown-tool")

    def test_the_journal_keeps_what_the_app_records(self):
        app = create_kit()
        app.record("shop/checkout", actor="human", total=3)
        call(app, "kit_add", {"a": 1, "b": 2})
        entries = app.answer({"op": "journal", **AGENT})["ok"]["entries"]
        self.assertEqual([(e["seq"], e["kind"], e["actor"]) for e in entries],
                         [(1, "shop/checkout", "human"), (2, "autonomous/call", "ada")])


JSON = {"content-type": "application/json"}
BEARER = {**JSON, "authorization": "Bearer s3cret"}
PING = b'{"op":"ping"}'

ENDPOINT_ROWS = [
    ("POST", BEARER, PING, 200),
    ("POST", BEARER, b"not json", 400),
    ("POST", BEARER, b'{"op": NaN}', 400),
    ("POST", BEARER, b"\xff\xfe", 400),
    ("POST", BEARER, b"[" * 200_000, 400),
    ("POST", JSON, PING, 401),
    ("POST", {**JSON, "authorization": "Bearer s3cres"}, PING, 401),
    ("POST", {**JSON, "authorization": "Bearer "}, PING, 401),
    ("POST", {**JSON, "authorization": "Bearer s\u00e9cret"}, PING, 401),
    ("POST", {**JSON, "authorization": "s3cret"}, PING, 401),
    ("POST", {**BEARER, "origin": "https://evil.example"}, PING, 403),
    ("POST", {**BEARER, "content-type": "text/plain"}, PING, 415),
    ("GET", BEARER, b"", 405),
    ("POST", BEARER, b"x" * (MAX_BODY_BYTES + 1), 413),
]


def through_wsgi(app, method, headers, body, path="/autonomous", address="203.0.113.9"):
    environ = {"REQUEST_METHOD": method, "PATH_INFO": path, "REMOTE_ADDR": address,
               "CONTENT_LENGTH": str(len(body)), "wsgi.input": io.BytesIO(body)}
    for k, v in headers.items():
        key = k.upper().replace("-", "_")
        environ[key if key == "CONTENT_TYPE" else f"HTTP_{key}"] = v
    seen = []
    content = b"".join(app(environ, lambda status, _headers: seen.append(int(status.split()[0]))))
    return seen[0], json.loads(content)


def through_asgi(app, method, headers, body, path="/autonomous", address="203.0.113.9"):
    sent = []
    half = len(body) // 2
    events = [{"type": "http.request", "body": body[:half], "more_body": True},
              {"type": "http.request", "body": body[half:], "more_body": False}]

    async def receive():
        return events.pop(0)

    async def send(event):
        sent.append(event)

    scope = {"type": "http", "method": method, "path": path, "client": (address, 1),
             "headers": [(k.encode(), v.encode("latin-1")) for k, v in headers.items()]}
    asyncio.run(app(scope, receive, send))
    return sent[0]["status"], json.loads(sent[1]["body"])


def not_found_wsgi(_environ, start_response):
    start_response("404 Not Found", [])
    return [b'{"other": true}']


async def not_found_asgi(_scope, _receive, send):
    await send({"type": "http.response.start", "status": 404, "headers": []})
    await send({"type": "http.response.body", "body": b'{"other": true}'})


class EndpointTest(unittest.TestCase):
    bindings = (("wsgi", through_wsgi, not_found_wsgi), ("asgi", through_asgi, not_found_asgi))

    def test_serves_the_bridge_and_refuses_everyone_else(self):
        for binding, through, _ in self.bindings:
            app = getattr(create_kit(), binding)(token="s3cret")
            for method, headers, body, status in ENDPOINT_ROWS:
                with self.subTest(binding=binding, headers=headers, body=body[:20]):
                    got, answer = through(app, method, headers, body)
                    self.assertEqual(got, status)
                    self.assertIn("ok" if status == 200 else "error", answer)

    def test_without_a_token_only_this_host_is_served(self):
        rows = [("127.0.0.1", {}, 200), ("::1", {}, 200), ("203.0.113.9", {}, 403), (None, {}, 403),
                ("127.0.0.1", {"x-forwarded-for": "203.0.113.9"}, 403), ("127.0.0.1", {"forwarded": "for=x"}, 403)]
        for binding, through, _ in self.bindings:
            app = getattr(create_kit(), binding)()
            for address, headers, status in rows:
                with self.subTest(binding=binding, address=address, headers=headers):
                    self.assertEqual(through(app, "POST", {**JSON, **headers}, PING, address=address)[0], status)

    def test_a_token_that_is_unset_never_opens_the_endpoint(self):
        for binding, _, _ in self.bindings:
            for token in (None, "", "  "):
                with self.subTest(binding=binding, token=token), self.assertRaises(ValueError):
                    getattr(create_kit(), binding)(token=token)

    def test_around_an_app_only_its_path_is_taken(self):
        for binding, through, other in self.bindings:
            app = getattr(create_kit(), binding)(other, token="s3cret")
            with self.subTest(binding=binding):
                self.assertEqual(through(app, "POST", BEARER, PING)[0], 200)
                self.assertEqual(through(app, "POST", BEARER, PING, path="/autonomous/x"), (404, {"other": True}))
                self.assertEqual(through(app, "GET", {}, b"", path="/"), (404, {"other": True}))


if __name__ == "__main__":
    warnings.simplefilter("error")
    unittest.main()
