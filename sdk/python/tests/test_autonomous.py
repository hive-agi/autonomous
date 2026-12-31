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

import autonomous  # noqa: E402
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

    def test_a_multiple_is_exact(self):
        rows = [(0.1, 0.3, True), (0.01, 19.99, True), (0.1, 0.35, False), (2, 2 ** 53 - 1, False),
                (2, 10 ** 30, True), (3, -9, True), (1.5, 3, True), (1e-300, 0, True)]
        for n, v, ok in rows:
            with self.subTest(n=n, v=v):
                self.assertEqual(validator({"multipleOf": n})(v) is None, ok)

    def test_a_number_beyond_the_doubles_is_none(self):
        self.assertIsNotNone(validator({"type": "number"})(json.loads("1e400")))
        self.assertIsNone(validator({"type": "integer"})(10 ** 400))

    def test_a_recursive_schema_is_checked_to_the_bottom(self):
        check = validator({"type": "object", "properties": {"next": {"$ref": "#"}, "n": {"type": "integer"}}})
        self.assertIsNone(check({"n": 1, "next": {"n": 2, "next": {}}}))
        self.assertEqual(list(check({"next": {"next": {"n": "x"}}})), ["next.next.n"])

    def test_an_assertion_it_cannot_check_is_refused(self):
        for s in ({"if": {}}, {"multipleOf": 0}, {"type": "text"}, {"$ref": "https://x.example/s"}, {"$ref": "#/$defs/none"},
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

    def test_a_refusal_names_only_what_its_caller_may_see(self):
        app = create_kit()

        def known(scopes, **request):
            return app.answer({**request, "scopes": scopes})["error"]["data"]["known"]
        self.assertEqual(known(["kit/danger"], op="call", tool="x"), ["kit_admin"])
        self.assertNotIn("kit_set", known(["read"], op="call", tool="x"))
        self.assertEqual(known(["read"], op="read", uri="x"), ["kit://note"])

    def test_a_lease_goes_by_what_agents_are_told_of_a_tool(self):
        app = Autonomous("x")
        app.tool(lambda: 1, name="peek", description="d", annotations={"readOnlyHint": True})
        app.tool(lambda: 1, name="poke", description="d", read_only=True, annotations={"readOnlyHint": False})
        app.answer({"op": "lease", **AGENT})
        eve = {"actor": "eve", "scopes": ["read", "write"]}
        self.assertEqual(call(app, "peek", **eve), {"ok": 1})
        self.assertEqual(call(app, "poke", **eve)["error"]["type"], "leased")

    def test_a_cancelled_handler_is_a_refusal_and_a_cancelled_caller_is_not(self):
        app = Autonomous("x")
        ended = []

        @app.tool
        async def gives_up():
            "d"
            raise asyncio.CancelledError

        @app.tool
        async def waits():
            "d"
            try:
                await asyncio.sleep(60)
            finally:
                ended.append(True)

        @app.resource("x://gives-up")
        async def gives_up_too():
            raise asyncio.CancelledError
        cancelled = {"error": {"type": "tool-threw", "message": "cancelled"}}

        async def scenario():
            self.assertEqual(await app.answer_async({"op": "call", "tool": "gives_up", **AGENT}), cancelled)
            self.assertEqual(await app.answer_async({"op": "read", "uri": "x://gives-up", **AGENT}), cancelled)
            app._state.patience = 60
            asking = asyncio.ensure_future(app.answer_async({"op": "call", "tool": "waits", **AGENT}))
            await asyncio.sleep(0.05)
            asking.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await asking
            await asyncio.sleep(0.05)
            self.assertEqual(ended, [True], "the handler ends with the request it served")
        asyncio.run(scenario())
        self.assertEqual(call(app, "gives_up"), cancelled)

    def test_the_time_to_collect_counts_from_the_end_of_the_call(self):
        app = Autonomous("x", pending_after_ms=0)
        now = [autonomous._now_ms()]
        real, autonomous._now_ms = autonomous._now_ms, lambda: now[0]
        self.addCleanup(setattr, autonomous, "_now_ms", real)

        async def scenario():
            finish = asyncio.Event()

            @app.tool
            async def slow():
                "d"
                await finish.wait()
                return "done"

            async def ask(**request):
                return await app.answer_async({**request, **AGENT})
            first = (await ask(op="call", tool="slow"))["pending"]
            now[0] += 3_600_000
            second = (await ask(op="call", tool="slow"))["pending"]  # sweeps what expired
            self.assertEqual(await ask(op="poll", id=first), {"pending": first}, "an hour long and still running")
            finish.set()
            await asyncio.sleep(0.05)
            now[0] += 9 * 60_000
            self.assertEqual(await ask(op="poll", id=first), {"ok": "done"})
            now[0] += 60_001
            self.assertEqual((await ask(op="poll", id=second))["error"]["type"], "unknown-pending")
        asyncio.run(scenario())

    def test_calls_that_never_end_do_not_pile_up(self):
        app = Autonomous("x", pending_after_ms=0)

        @app.tool
        async def stuck():
            "d"
            await asyncio.sleep(60)

        async def scenario():
            ids = [(await app.answer_async({"op": "call", "tool": "stuck", **AGENT}))["pending"]
                   for _ in range(autonomous.MAX_PENDING + 1)]
            polled = [await app.answer_async({"op": "poll", "id": id, **AGENT}) for id in (ids[0], ids[-1])]
            self.assertEqual(polled[0]["error"]["type"], "unknown-pending")
            self.assertEqual(polled[1], {"pending": ids[-1]})
        asyncio.run(scenario())

    def test_an_answer_no_frame_can_hold_is_refused(self):
        text = autonomous._response_frame(7, {"ok": "x" * autonomous.MAX_FRAME_BYTES})
        self.assertEqual((json.loads(text)["id"], json.loads(text)["answer"]["error"]["type"]), (7, "tool-threw"))
        self.assertEqual(json.loads(autonomous._response_frame(7, {"ok": "\ud800"}))["answer"], {"ok": "\ud800"})

    def test_a_frame_is_measured_in_the_bytes_the_socket_counts(self):
        answer = {"ok": "\u2600" * 1_450_000}  # 1.45 M characters, 4.35 MB
        reply = json.loads(autonomous._response_frame(7, answer))
        self.assertEqual((reply["id"], reply["ws/type"]), (7, "response"))
        self.assertRegex(reply["answer"]["error"]["message"], r"has 43500\d\d bytes")

    def test_an_answer_nested_deeper_than_a_frame_may_be_is_refused(self):
        def nested(depth):
            return json.loads("[" * depth + "]" * depth)

        def answer_to(value):
            return json.loads(autonomous._response_frame(7, {"ok": value}))["answer"]
        self.assertEqual(answer_to(nested(126)), {"ok": nested(126)})  # the frame and the answer are two more
        for value in (nested(127), nested(900), {"a": [{"b": nested(124)}]}):
            error = answer_to(value).get("error", {})
            self.assertEqual(error.get("type"), "tool-threw")
            self.assertIn("more than 128 deep", error["message"])

    def test_a_runtime_id_the_bridge_would_not_take_is_refused_here(self):
        with self.assertRaisesRegex(ValueError, "runtime_id"):
            asyncio.run(Autonomous("x").connect("ws://x.example", "t", runtime_id="a:1"))

    def test_whatever_a_tool_raises_and_whenever_its_caller_gets_an_answer(self):
        class Textless(Exception):
            def __str__(self):
                raise RuntimeError
        rows = [(SystemExit(2), "tool-threw", "2"), (Textless(), "tool-threw", "Textless"),
                (Refusal(Textless, "try later"), str(Textless), "try later"), (Refusal("shop/down", 7), "shop/down", "7")]
        for e, type_, message in rows:
            for seconds in (0, 0.03):  # answered at once, and after the call went pending
                app = Autonomous("x", pending_after_ms=5)

                def plain():
                    time.sleep(seconds)
                    raise e

                async def on_the_loop():
                    await asyncio.sleep(seconds)
                    raise e
                app.tool(plain, description="d")
                app.tool(on_the_loop, description="d")

                async def ask(tool):
                    answer = await app.answer_async({"op": "call", "tool": tool, **AGENT})
                    while "pending" in answer:
                        await asyncio.sleep(0.01)
                        answer = await app.answer_async({"op": "poll", "id": answer["pending"], **AGENT})
                    return answer
                for tool in ("plain", "on_the_loop"):
                    with self.subTest(e=type(e), seconds=seconds, tool=tool):
                        expected = {"error": {"type": type_, "message": message}}
                        self.assertEqual(asyncio.run(ask(tool)), expected)
                        self.assertEqual(call(app, tool), expected)

    def test_an_error_that_cannot_be_read_is_answered_too(self):
        def trapped(name):
            def trap(_self):
                raise RuntimeError("trap")
            return type("Trapped", (Refusal,), {name: property(trap, lambda _self, _value: None)})("a/b", "m", 1)

        class Unusual(BaseException):
            pass

        class Leaving(Exception):
            def __str__(self):
                raise SystemExit(3)
        rows = [(trapped("type"), {"type": "tool-threw", "message": "m", "data": 1}),
                (trapped("message"), {"type": "a/b", "message": "refused", "data": 1}),
                (trapped("data"), {"type": "a/b", "message": "m"}),
                (Unusual("odd"), {"type": "tool-threw", "message": "odd"}),
                (Leaving(), {"type": "tool-threw", "message": "Leaving"})]
        for e, error in rows:
            for seconds in (0, 0.03):  # answered at once, and after the call went pending
                app = Autonomous("x", pending_after_ms=5)

                @app.tool
                async def t():
                    "d"
                    await asyncio.sleep(seconds)
                    raise e

                async def ask():
                    answer = await app.answer_async({"op": "call", "tool": "t", **AGENT})
                    for _ in range(100):
                        if "pending" not in answer:
                            break
                        await asyncio.sleep(0.01)
                        answer = await app.answer_async({"op": "poll", "id": answer["pending"], **AGENT})
                    return answer
                with self.subTest(error=error, seconds=seconds):
                    self.assertEqual(asyncio.run(ask()), {"error": error})

    def test_an_op_nested_too_deep_is_refused(self):
        deep: list = []
        for _ in range(100_000):
            deep = [deep]
        self.assertEqual(Autonomous("x").answer({"op": deep})["error"]["type"], "unknown-op")

    def test_a_full_store_makes_room_by_the_table_all_runtimes_share(self):
        table = Path(__file__).resolve().parents[3] / "test/golden/domain/pending-room.json"
        for row in json.loads(table.read_text("utf-8"))["rows"]:
            with self.subTest(row["says"]):
                lost = {actor: list(range(*span)) for actor, span in row["lost"].items()}
                self.assertEqual(asyncio.run(self.lost_of(row["calls"])), lost)

    async def lost_of(self, groups):
        """Which results are gone after the calls of `groups`, by actor."""
        app, over = Autonomous("x", pending_after_ms=0), []

        @app.tool(read_only=True)
        async def ends():
            "d"
            await over[-1].wait()

        @app.tool(read_only=True)
        async def runs():
            "d"
            await asyncio.Event().wait()

        async def ask(actor, **request):
            return await app.answer_async({**request, "actor": actor})
        ids: dict = {}
        for group in groups:
            over.append(asyncio.Event())
            by = group["by"]
            for actor in [f"{by}-{i}" for i in range(group["callers"])] if "callers" in group else [by]:
                for _ in range(group["n"]):
                    answer = await ask(actor, op="call", tool="ends" if "end" in group else "runs")
                    ids.setdefault(actor, []).append(answer["pending"])
            over[-1].set()
            await asyncio.sleep(0.01)
        gone: dict = {}
        for actor, theirs in ids.items():
            for i, id in enumerate(theirs):
                answer = await ask(actor, op="poll", id=id)
                if "error" in answer:
                    self.assertIn("dropped to make room", answer["error"]["message"])
                    gone.setdefault(actor, []).append(i)
        return gone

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


class FakeSocket:
    """A socket whose bridge says `frames`, then closes it, or never does.
    Like a real one it lets the loop run while it dials and while it reads."""

    def __init__(self, frames, closes=True):
        self.frames, self.closes, self.sent, self.left = list(frames), closes, [], False

    def __await__(self):
        yield from asyncio.sleep(0).__await__()
        return self

    async def close(self):
        self.left = True
        if not self.closes:
            await asyncio.sleep(self.close_timeout)

    async def send(self, text):
        self.sent.append(json.loads(text))

    def __aiter__(self):
        return self

    async def __anext__(self):
        await asyncio.sleep(0)
        if self.frames:
            return json.dumps(self.frames.pop(0))
        if self.closes:
            raise StopAsyncIteration
        await asyncio.Event().wait()


def refused(type, message="no"):
    return {"ws/type": "refused", "error": {"type": type, "message": message}}


class ConnectTest(unittest.TestCase):
    def dial(self, *sockets):
        """Let `connect` be given `sockets`, one for each dial, and wait little between them."""
        dialed = []

        def connect(_url, close_timeout=10, **_options):
            dialed.append(sockets[len(dialed)])
            dialed[-1].close_timeout = close_timeout
            return dialed[-1]
        for name, fake in (("_websockets", lambda: (connect, (OSError,))), ("_backoff", lambda _attempt: 0.001)):
            self.addCleanup(setattr, autonomous, name, getattr(autonomous, name))
            setattr(autonomous, name, fake)
        return dialed

    def test_a_connection_cancelled_from_a_status_is_over(self):
        welcome = {"ws/type": "welcome", "target": "shop"}
        rows = [("connecting", []), ("open", [welcome]), ("reconnecting", []),
                ("refused", [refused("auth/unauthorized")])]
        for status, frames in rows:
            with self.subTest(status=status):
                dialed, seen = self.dial(FakeSocket(frames), FakeSocket([])), []

                async def scenario():
                    def on_status(s, _info):
                        seen.append(s)
                        if s == status:
                            task.cancel()
                    task = asyncio.ensure_future(Autonomous("x").connect("ws://b/", "t", on_status=on_status))
                    await asyncio.wait({task}, timeout=1)
                    self.assertTrue(task.done())
                    await asyncio.sleep(0.02)
                asyncio.run(scenario())
                self.assertEqual((seen[-1], seen.count(status)), (status, 1))
                self.assertEqual(len(dialed), 1, "it does not dial again")
                self.assertTrue(status == "connecting" or dialed[0].left, "no socket is left open")


    def statuses(self, *sockets, until=2):
        """What `connect` reports until it dialed `until` times or returned, and how long that took."""
        dialed, seen = self.dial(*sockets), []

        async def scenario():
            enough = asyncio.Event()

            def on_status(status, info):
                if enough.is_set():
                    return
                seen.append((status, info.get("reason") or info.get("message")))
                if len([s for s, _ in seen if s == "connecting"]) == until:
                    enough.set()
            task = asyncio.ensure_future(Autonomous("x").connect("ws://b/", "t", on_status=on_status))
            waiting = asyncio.ensure_future(enough.wait())
            await asyncio.wait({task, waiting}, timeout=5, return_when=asyncio.FIRST_COMPLETED)
            task.cancel(), waiting.cancel()
            await asyncio.wait({task, waiting})
        started = time.monotonic()
        asyncio.run(scenario())
        self.assertTrue(all(s.left for s in dialed[:1]))
        return seen, time.monotonic() - started

    def test_a_refusal_is_enough_to_dial_again_whether_a_close_follows_or_not(self):
        for closes in (True, False):
            with self.subTest(closes=closes):
                seen, seconds = self.statuses(FakeSocket([refused("ws/bad-frame", "not a frame")], closes),
                                              FakeSocket([]))
                self.assertEqual(seen, [("connecting", None), ("reconnecting", "not a frame"), ("connecting", None)])
                self.assertLess(seconds, 2)

    def test_a_refusal_dialing_again_would_only_repeat_ends_the_connection(self):
        for type_ in sorted(autonomous._FATAL):
            with self.subTest(type=type_):
                seen, seconds = self.statuses(FakeSocket([refused(type_)], closes=False))
                self.assertEqual(seen, [("connecting", None), ("refused", "no")])
                self.assertLess(seconds, 2)

    def test_a_refusal_that_says_nothing_is_no_reason_to_stop(self):
        for error in (None, "no", {"type": ["ws/replaced"]}):
            with self.subTest(error=error):
                seen, _ = self.statuses(FakeSocket([{"ws/type": "refused", "error": error}]), FakeSocket([]))
                self.assertEqual([s for s, _ in seen], ["connecting", "reconnecting", "connecting"])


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

    def test_text_without_a_utf8_form_crosses_as_it_came(self):
        body = rb'{"op":"call","tool":"kit_echo","args":{"text":"\ud800 \u00e9"}}'
        for binding, through, _ in self.bindings:
            app = getattr(create_kit(), binding)(token="s3cret")
            with self.subTest(binding=binding):
                self.assertEqual(through(app, "POST", BEARER, body), (200, {"ok": {"text": "\ud800 \u00e9"}}))

    def test_an_endpoint_asked_to_serves_its_own_host_without_a_token(self):
        rows = [("127.0.0.1", {}, 200), ("::1", {}, 200), ("203.0.113.9", {}, 403), (None, {}, 403),
                ("127.0.0.1", {"x-forwarded-for": "203.0.113.9"}, 403), ("127.0.0.1", {"forwarded": "for=x"}, 403)]
        for binding, through, _ in self.bindings:
            app = getattr(create_kit(), binding)(loopback=True)
            for address, headers, status in rows:
                with self.subTest(binding=binding, address=address, headers=headers):
                    self.assertEqual(through(app, "POST", {**JSON, **headers}, PING, address=address)[0], status)

    def test_a_token_that_is_unset_never_opens_the_endpoint(self):
        for binding, _, _ in self.bindings:
            for access in ({}, {"loopback": False}, {"token": None}, {"token": ""}, {"token": "  "},
                           {"token": None, "loopback": True}):
                with self.subTest(binding=binding, access=access), self.assertRaises(ValueError):
                    getattr(create_kit(), binding)(**access)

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
