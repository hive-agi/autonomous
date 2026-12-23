"""The autonomous protocol for Python: let agents operate this app through the
tools it declares, and nothing else. One file; Python 3.10+; no dependencies
(dialing a bridge needs the `websockets` package). Specification:
doc/protocol.md.

    from autonomous import Autonomous, Context, Refusal

    agents = Autonomous("shop", description="The web shop")

    @agents.tool
    def cart_add(sku: str, ctx: Context, qty: int = 1) -> dict:
        "Put a product in the cart."
        return cart.add(sku, qty, by=ctx.actor)

    @agents.resource("shop://cart")
    def cart_items():
        "What is in the cart"
        return cart.items()

    flask_app.wsgi_app = agents.wsgi(flask_app.wsgi_app, token=TOKEN)   # Flask, Django
    fastapi_app.mount("/autonomous", agents.asgi(token=TOKEN))          # FastAPI, Starlette
    await agents.connect("wss://bridge.example/autonomous/ws", TOKEN)   # or dial a bridge

A handler is a plain function or a coroutine function. Its input schema comes
from its type hints and its description from its docstring, unless given.
"""

from __future__ import annotations

import asyncio
import hmac
import inspect
import json
import math
import random
import re
import threading
import time
import types
import typing
from dataclasses import dataclass, field
from fractions import Fraction
from functools import cached_property
from typing import Any, Awaitable, Callable, Iterable, Mapping, Optional

__all__ = ["PROTOCOL", "Autonomous", "Context", "Refusal", "validator"]

PROTOCOL = 1

DEFAULT_LEASE_MS = 60_000
MAX_LEASE_MS = 300_000
PENDING_TTL_MS = 10 * 60_000  # counted from the end of the call
MAX_PENDING = 1000
JOURNAL_CAP = 500
MAX_BODY_BYTES = 4 * 1024 * 1024
MAX_FRAME_CHARS = 4 * 1024 * 1024  # a bridge closes the socket on a longer one


def _now_ms() -> int:
    return int(time.time() * 1000)


# ---------------------------------------------------------------------------
# Answers
# ---------------------------------------------------------------------------


class Refusal(Exception):
    """A reason of the app's own not to do what was asked. Raise it.

    `type` is for code ("shop/closed"), `message` tells the agent what to
    change, `data` is any JSON value.
    """

    def __init__(self, type: str, message: str, data: Any = None):
        super().__init__(message)
        self.type, self.message, self.data = type, message, data


@dataclass(frozen=True)
class Context:
    """Who is calling, as the bridge authenticated them. A handler with a
    parameter annotated `Context` is given it."""

    actor: str
    scopes: tuple[str, ...]
    session: Optional[str] = None
    caller: Optional[dict] = field(default=None, compare=False)


def _refusal(type: str, message: str, data: Any = None) -> dict:
    error = {"type": type, "message": message}
    if data is not None:
        error["data"] = data
    return {"error": error}


def _dumps(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, allow_nan=False)


def _wire(value: Any) -> str:
    """`value` as JSON text that has a UTF-8 form. A lone surrogate has none:
    it crosses as the escape it came as."""
    text = _dumps(value)
    try:
        text.encode()
        return text
    except UnicodeEncodeError:
        return json.dumps(value, allow_nan=False)


def _no_constant(name: str) -> Any:
    raise ValueError(f"{name} is not JSON")


def _loads(text: str | bytes) -> Any:
    return json.loads(text, parse_constant=_no_constant)


def _answer_of_error(e: BaseException) -> dict:
    if isinstance(e, Refusal):
        try:
            return _refusal(e.type, e.message, _loads(_dumps(e.data)))
        except (TypeError, ValueError, RecursionError):
            return _refusal(e.type, e.message)
    if isinstance(e, asyncio.CancelledError):
        return _refusal("tool-threw", "cancelled")
    return _refusal("tool-threw", str(e) or type(e).__name__)


def _answer_of_value(value: Any) -> dict:
    """The Ok of `value` as the JSON data it becomes on the wire."""
    try:
        return {"ok": _loads(_dumps(value))}
    except (TypeError, ValueError, RecursionError) as e:
        return _refusal("tool-threw", f"the result is not JSON: {e}")


def _outcome(answer: dict) -> str:
    if "ok" in answer:
        return "ok"
    return "pending" if "pending" in answer else answer["error"]["type"]


# ---------------------------------------------------------------------------
# JSON Schema: the assertions tool inputs use. A schema that asserts something
# this does not check is refused when the tool is declared, never ignored;
# pass `validate` to bring a full validator.
# ---------------------------------------------------------------------------

_ANNOTATIONS = {
    "$schema", "$id", "$comment", "$defs", "definitions", "title", "description", "default",
    "examples", "format", "deprecated", "readOnly", "writeOnly", "contentEncoding", "contentMediaType",
}


def _is_number(v: Any) -> bool:
    if isinstance(v, float):
        return math.isfinite(v)  # 1e400 reads as infinity, which JSON has not
    return isinstance(v, int) and not isinstance(v, bool)


_TYPES: dict[str, Callable[[Any], bool]] = {
    "string": lambda v: isinstance(v, str),
    "number": _is_number,
    "integer": lambda v: _is_number(v) and (isinstance(v, int) or v.is_integer()),
    "boolean": lambda v: isinstance(v, bool),
    "object": lambda v: isinstance(v, dict),
    "array": lambda v: isinstance(v, list),
    "null": lambda v: v is None,
}


def _same(a: Any, b: Any) -> bool:
    """JSON equality: 1 is 1.0, and neither is true."""
    if isinstance(a, bool) or isinstance(b, bool):
        return a is b
    if isinstance(a, list) and isinstance(b, list):
        return len(a) == len(b) and all(map(_same, a, b))
    if isinstance(a, dict) and isinstance(b, dict):
        return a.keys() == b.keys() and all(_same(a[k], b[k]) for k in a)
    return a == b


def _ecma_pattern(pattern: str) -> re.Pattern:
    """`pattern` read as JSON Schema means it: `$` is the very end of the
    text (Python's would let a trailing newline through), \\d and \\w are ASCII."""
    out, in_class, i = [], False, 0
    while i < len(pattern):
        c = pattern[i]
        if c == "\\":
            out.append(pattern[i:i + 2])
            i += 2
            continue
        in_class = c == "[" or (in_class and c != "]")
        out.append(r"\Z" if c == "$" and not in_class else c)
        i += 1
    return re.compile("".join(out), re.ASCII)


def _at(path: str, key: Any) -> str:
    return f"{path}.{key}" if path else str(key)


_Report = Callable[[str, str], None]
_Check = Callable[[Any, str, _Report], None]


def _when(applies: Callable[[Any], bool], holds: Callable[[Any], bool], message: str) -> _Check:
    def check(v: Any, path: str, report: _Report) -> None:
        if applies(v) and not holds(v):
            report(path, message)
    return check


def _passes(check: _Check, v: Any) -> bool:
    problems: list = []
    check(v, "", lambda *p: problems.append(p))
    return not problems


def _always(_v: Any) -> bool:
    return True


class _Compiler:
    """Compiles the keywords of one JSON Schema document to checks."""

    def __init__(self, root: Any):
        self.root = root
        self.refs: dict[str, Optional[_Check]] = {}

    def compile(self, schema: Any) -> _Check:
        if schema is True:
            return lambda v, path, report: None
        if schema is False:
            return lambda v, path, report: report(path, "is not allowed")
        if not isinstance(schema, dict):
            raise TypeError("a JSON Schema is an object or a boolean")
        checks = []
        for keyword, operand in schema.items():
            build = getattr(self, "kw_" + keyword.replace("$", "dollar_"), None)
            if build:
                checks.append(build(operand, schema))
            elif keyword not in _ANNOTATIONS:
                raise TypeError(f"unsupported JSON Schema keyword {keyword}: "
                                "pass a validate function that checks it")

        def check(v: Any, path: str, report: _Report) -> None:
            for c in checks:
                c(v, path, report)
        return check

    def kw_type(self, t, _):
        names = [t] if isinstance(t, str) else t
        for n in names:
            if n not in _TYPES:
                raise TypeError(f"unknown JSON Schema type {n!r}")
        return _when(_always, lambda v: any(_TYPES[n](v) for n in names), f"should be {' or '.join(names)}")

    def kw_enum(self, values, _):
        return _when(_always, lambda v: any(_same(x, v) for x in values), f"should be one of {_dumps(values)}")

    def kw_const(self, value, _):
        return _when(_always, lambda v: _same(value, v), f"should be {_dumps(value)}")

    def kw_minLength(self, n, _):
        return _when(_TYPES["string"], lambda v: len(v) >= n, f"should have at least {n} characters")

    def kw_maxLength(self, n, _):
        return _when(_TYPES["string"], lambda v: len(v) <= n, f"should have at most {n} characters")

    def kw_pattern(self, p, _):
        compiled = _ecma_pattern(p)
        return _when(_TYPES["string"], lambda v: compiled.search(v) is not None, f"should match {p}")

    def kw_minimum(self, n, _):
        return _when(_is_number, lambda v: v >= n, f"should be at least {n}")

    def kw_maximum(self, n, _):
        return _when(_is_number, lambda v: v <= n, f"should be at most {n}")

    def kw_exclusiveMinimum(self, n, _):
        return _when(_is_number, lambda v: v > n, f"should be more than {n}")

    def kw_exclusiveMaximum(self, n, _):
        return _when(_is_number, lambda v: v < n, f"should be less than {n}")

    def kw_multipleOf(self, n, _):
        step = Fraction(repr(n))  # as written: 0.3 is a multiple of 0.1, although its double is not
        if step <= 0:
            raise TypeError(f"multipleOf must be more than 0: {n}")
        return _when(_is_number, lambda v: Fraction(repr(v)) % step == 0, f"should be a multiple of {n}")

    def kw_minItems(self, n, _):
        return _when(_TYPES["array"], lambda v: len(v) >= n, f"should have at least {n} items")

    def kw_maxItems(self, n, _):
        return _when(_TYPES["array"], lambda v: len(v) <= n, f"should have at most {n} items")

    def kw_uniqueItems(self, on, _):
        return _when(_TYPES["array"],
                     lambda v: not on or not any(_same(x, y) for i, x in enumerate(v) for y in v[:i]),
                     "should have no duplicates")

    def kw_minProperties(self, n, _):
        return _when(_TYPES["object"], lambda v: len(v) >= n, f"should have at least {n} properties")

    def kw_maxProperties(self, n, _):
        return _when(_TYPES["object"], lambda v: len(v) <= n, f"should have at most {n} properties")

    def kw_required(self, keys, _):
        def check(v, path, report):
            if isinstance(v, dict):
                for k in keys:
                    if k not in v:
                        report(_at(path, k), "missing required key")
        return check

    def kw_properties(self, props, _):
        checks = {k: self.compile(s) for k, s in props.items()}

        def check(v, path, report):
            if isinstance(v, dict):
                for k, c in checks.items():
                    if k in v:
                        c(v[k], _at(path, k), report)
        return check

    def kw_additionalProperties(self, s, schema):
        if "patternProperties" in schema:
            raise TypeError("unsupported JSON Schema keyword patternProperties")
        known, inner = schema.get("properties", {}), self.compile(s)

        def check(v, path, report):
            if isinstance(v, dict):
                for k in v:
                    if k not in known:
                        inner(v[k], _at(path, k), report)
        return check

    def kw_items(self, s, _):
        inner = self.compile(s)

        def check(v, path, report):
            if isinstance(v, list):
                for i, x in enumerate(v):
                    inner(x, _at(path, i), report)
        return check

    def kw_allOf(self, schemas, _):
        checks = [self.compile(s) for s in schemas]

        def check(v, path, report):
            for c in checks:
                c(v, path, report)
        return check

    def kw_anyOf(self, schemas, _):
        checks = [self.compile(s) for s in schemas]
        return _when(_always, lambda v: any(_passes(c, v) for c in checks),
                     "should match one of the allowed shapes")

    def kw_oneOf(self, schemas, _):
        checks = [self.compile(s) for s in schemas]
        return _when(_always, lambda v: sum(_passes(c, v) for c in checks) == 1,
                     "should match exactly one of the allowed shapes")

    def kw_not(self, s, _):
        inner = self.compile(s)
        return _when(_always, lambda v: not _passes(inner, v), "should not match this shape")

    def kw_dollar_ref(self, ref, _):
        if ref not in self.refs:
            if ref != "#" and not ref.startswith("#/"):
                raise TypeError(f"unsupported JSON Schema $ref {ref}")
            target = self.root
            for key in ref.split("/")[1:]:
                key = key.replace("~1", "/").replace("~0", "~")
                if not isinstance(target, dict) or key not in target:
                    raise TypeError(f"JSON Schema $ref {ref} names nothing")
                target = target[key]
            self.refs[ref] = None  # a recursive schema finds this entry and waits for it
            self.refs[ref] = self.compile(target)
        return lambda v, path, report: self.refs[ref](v, path, report)


def validator(schema: Any) -> Callable[[Any], Optional[dict[str, list[str]]]]:
    """(value) -> None, or {path: [messages]} saying what does not match."""
    check = _Compiler(schema).compile(schema)

    def validate(value: Any) -> Optional[dict[str, list[str]]]:
        problems: dict[str, list[str]] = {}
        check(value, "", lambda path, message: problems.setdefault(path, []).append(message))
        return problems or None
    return validate


# ---------------------------------------------------------------------------
# Handlers: a function's type hints as its input schema
# ---------------------------------------------------------------------------

_PLAIN = {str: "string", int: "integer", float: "number", bool: "boolean",
          dict: "object", list: "array", type(None): "null"}


def _schema_of_hint(hint: Any, where: str) -> dict:
    """The JSON Schema of type hint `hint`."""
    origin, args = typing.get_origin(hint), typing.get_args(hint)
    if hint is Any:
        return {}
    if origin is typing.Annotated:  # first: its notes may not hash
        notes = [a for a in args[1:] if isinstance(a, (str, dict))]
        schema = _schema_of_hint(args[0], where)
        for note in notes:
            schema.update({"description": note} if isinstance(note, str) else note)
        return schema
    if hint in _PLAIN:
        return {"type": _PLAIN[hint]}
    if origin is typing.Literal:
        return {"enum": list(args)}
    if origin in (typing.Union, types.UnionType):
        return {"anyOf": [_schema_of_hint(a, where) for a in args]}
    if origin is list:
        return {"type": "array", "items": _schema_of_hint(args[0], where)}
    if origin is dict and args[0] is str:
        return {"type": "object", "additionalProperties": _schema_of_hint(args[1], where)}
    raise TypeError(f"{where}: no JSON Schema for the type hint {hint!r}, pass input= to declare it")


class _Handler:
    """A tool's or resource's function, and how to call it."""

    def __init__(self, fn: Callable, name: str):
        self.fn, self.name = fn, name
        self.is_async = inspect.iscoroutinefunction(fn)
        self.signature = inspect.signature(fn)
        self.hints = typing.get_type_hints(fn, include_extras=True)
        self.context = next((p for p in self.signature.parameters if self.hints.get(p) is Context), None)

    def input_schema(self) -> dict:
        props, required, closed = {}, [], True
        for p in self.signature.parameters.values():
            where = f"parameter {p.name} of tool {self.name}"
            if p.name == self.context:
                continue
            if p.kind is p.VAR_KEYWORD:
                closed = False
                continue
            if p.kind in (p.VAR_POSITIONAL, p.POSITIONAL_ONLY):
                raise TypeError(f"{where}: an argument is passed by name")
            if p.name not in self.hints:
                raise TypeError(f"{where} has no type hint: add one, or pass input=")
            props[p.name] = _schema_of_hint(self.hints[p.name], where)
            if p.default is p.empty:
                required.append(p.name)
        schema: dict = {"type": "object", "properties": props}
        if required:
            schema["required"] = required
        if closed:
            schema["additionalProperties"] = False
        return schema

    def problems(self, args: dict) -> Optional[dict]:
        """Why `args` cannot be passed to the function, or None."""
        given = {self.context: None} if self.context else {}
        if self.context in args:
            return {self.context: ["is not an argument"]}
        try:
            self.signature.bind(**args, **given)
        except TypeError as e:
            return {"": [str(e)]}
        return None

    def call(self, args: dict, context: Context) -> Any:
        given = {self.context: context} if self.context else {}
        return self.fn(**args, **given)


# ---------------------------------------------------------------------------
# The runtime
# ---------------------------------------------------------------------------

_NAME = re.compile(r"[A-Za-z0-9_-]{1,64}\Z")


def _is_strings(x: Any) -> bool:
    return isinstance(x, (list, tuple)) and all(isinstance(s, str) for s in x)


def _allowed(required: Iterable[str], granted: Iterable[str]) -> bool:
    return "admin" in granted or all(s in granted for s in required)


def _optional(holds: Callable[[Any], bool]) -> Callable[[Any], bool]:
    return lambda x: x is None or holds(x)


_FIELDS = {"actor": _optional(_TYPES["string"]), "session": _optional(_TYPES["string"])}

_OP_FIELDS: dict[str, dict[str, Callable[[Any], bool]]] = {
    "call": {"tool": _TYPES["string"], "args": _optional(_TYPES["object"]), "caller": _optional(_TYPES["object"])},
    "read": {"uri": _TYPES["string"]},
    "poll": {"id": _TYPES["string"]},
    "journal": {"since": _optional(_TYPES["integer"]), "limit": _optional(_TYPES["integer"])},
    "lease": {"ttl-ms": _optional(lambda x: _TYPES["integer"](x) and x >= 1)},
}


def _bad_fields(request: dict) -> Optional[dict]:
    fields = {**_FIELDS, **_OP_FIELDS.get(request["op"], {})}
    bad = [k for k, holds in fields.items() if not holds(request.get(k))]
    if "scopes" in request and not _is_strings(request["scopes"]):
        bad.append("scopes")
    return {k: ["is missing or of the wrong type"] for k in bad} or None


@dataclass
class _Tool:
    handler: _Handler
    validate: Callable[[Any], Optional[dict]]
    read_only: bool
    scopes: list[str]
    described: dict


@dataclass
class _Resource:
    handler: _Handler
    scopes: list[str]
    described: dict


@dataclass
class _Parked:
    """The result of a call that was answered pending."""

    actor: str
    session: Optional[str]
    answer: Optional[dict] = None
    at: int = 0  # when the answer came

    def expired(self) -> bool:
        """Nobody came for the answer in time. A call still running never expires."""
        return self.answer is not None and self.at < _now_ms() - PENDING_TTL_MS


class Autonomous:
    """The app as agents see it.

    stateless: for an app whose requests share no memory (several worker
    processes, serverless): it keeps no journal and honours no lease.
    pending_after_ms: under ASGI or a websocket, how long a call may run
    before it is answered as pending and collected later. Under WSGI every
    call runs to its end in the thread that serves the request.
    """

    def __init__(self, name: str, *, description: Optional[str] = None, version: Optional[str] = None,
                 stateless: bool = False, pending_after_ms: int = 25):
        if not name:
            raise TypeError("Autonomous needs a name")
        info = {"name": name, "description": description, "version": version}
        self._info = {k: v for k, v in info.items() if v is not None}
        self._stateless, self._pending_after = stateless, pending_after_ms / 1000
        self._lock = threading.RLock()
        self._epoch = _now_ms()
        self._version = self._seq = self._calls = 0
        self._tools: dict[str, _Tool] = {}
        self._resources: dict[str, _Resource] = {}
        self._entries: list[dict] = []
        self._parked: dict[str, _Parked] = {}
        self._lease: Optional[dict] = None
        self._running: set[asyncio.Future] = set()

    # -- declaring ----------------------------------------------------------

    def tool(self, fn: Optional[Callable] = None, *, name: Optional[str] = None,
             description: Optional[str] = None, title: Optional[str] = None,
             input: Optional[Mapping] = None, output: Optional[Mapping] = None,
             read_only: bool = False, scopes: Optional[Iterable[str]] = None,
             annotations: Optional[Mapping] = None,
             validate: Optional[Callable[[Any], Optional[dict]]] = None) -> Callable:
        """Decorator: let agents call this function. It needs scope read when
        read_only, else write, unless `scopes` says otherwise. `input` is a
        JSON Schema of type object, in place of the one from its type hints."""
        if fn is None:
            return lambda f: self.tool(f, name=name, description=description, title=title, input=input,
                                       output=output, read_only=read_only, scopes=scopes,
                                       annotations=annotations, validate=validate)
        id = name or fn.__name__
        if not _NAME.match(id):
            raise TypeError(f"a tool name is 1 to 64 of [A-Za-z0-9_-]: {id}")
        text = description or inspect.getdoc(fn)
        if not text:
            raise TypeError(f"tool {id} needs a docstring or a description: it is all an agent knows of it")
        handler = _Handler(fn, id)
        schema = {"type": "object", "properties": {}, **input} if input is not None else handler.input_schema()
        if schema["type"] != "object":
            raise TypeError(f"the input of tool {id} is a JSON Schema of type object")
        hints = {"readOnlyHint": read_only, **(annotations or {})}
        read_only = hints["readOnlyHint"] is True  # what agents are told is what a lease goes by
        needs = self._scopes(scopes, "read" if read_only else "write", id)
        described = {"name": id, "title": title or id, "description": text, "input-schema": schema,
                     "annotations": hints, "scopes": needs}
        if output is not None:
            described["output-schema"] = dict(output)
        with self._lock:
            self._tools[id] = _Tool(handler, validate or validator(schema), read_only, needs,
                                    _loads(_dumps(described)))
            self._version += 1
        return fn

    def resource(self, uri: str, *, name: Optional[str] = None, description: Optional[str] = None,
                 mime: str = "application/json", scopes: Optional[Iterable[str]] = None) -> Callable:
        """Decorator: let agents read what this function returns as `uri`."""
        def declare(fn: Callable) -> Callable:
            needs = self._scopes(scopes, "read", uri)
            described = {"uri": uri, "name": name or fn.__name__,
                         "description": description or inspect.getdoc(fn) or "", "mime": mime}
            with self._lock:
                self._resources[uri] = _Resource(_Handler(fn, uri), needs, described)
                self._version += 1
            return fn
        return declare

    def remove(self, id: str) -> None:
        """Take back tool or resource `id`."""
        with self._lock:
            if self._tools.pop(id, None) or self._resources.pop(id, None):
                self._version += 1

    def record(self, kind: str, *, actor: Optional[str] = None, **data: Any) -> None:
        """Journal what the app or a human did."""
        self._record({**_loads(_dumps(data)), "kind": kind, **({"actor": actor} if actor else {})})

    @staticmethod
    def _scopes(scopes: Optional[Iterable[str]], default: str, what: str) -> list[str]:
        if isinstance(scopes, str):
            raise TypeError(f"the scopes of {what} are a list of names")
        return sorted(scopes) if scopes is not None else [default]

    # -- answering ----------------------------------------------------------

    def answer(self, request: Any) -> dict:
        """The Answer to one Request, both plain data. Never raises. The
        handler runs in this thread to its end, so nothing is ever pending
        here: an event loop uses `answer_async`."""
        def run(handler: _Handler, args: dict, context: Context) -> dict:
            try:
                value = handler.call(args, context)
                return _answer_of_value(asyncio.run(value) if handler.is_async else value)
            except (Exception, asyncio.CancelledError) as e:
                return _answer_of_error(e)

        plan = self._plan(request, sync=True)
        if isinstance(plan, dict):
            return plan
        started = _now_ms()
        return self._finish(plan, run(plan.handler, plan.args, plan.context), started)

    async def answer_async(self, request: Any) -> dict:
        """The Answer to one Request, on an event loop. A plain function runs
        in a worker thread. Never raises."""
        plan = self._plan(request, sync=False)
        if isinstance(plan, dict):
            return plan

        async def run() -> dict:
            try:
                if plan.handler.is_async:
                    return _answer_of_value(await plan.handler.call(plan.args, plan.context))
                return _answer_of_value(await asyncio.to_thread(plan.handler.call, plan.args, plan.context))
            except (Exception, asyncio.CancelledError) as e:
                return _answer_of_error(e)

        started = _now_ms()
        # A task of its own, so that a handler that was cancelled is told from
        # a caller that was.
        running = asyncio.ensure_future(run())
        patience = None if self._stateless or plan.tool is None else self._pending_after
        try:
            done, _ = await asyncio.wait({running}, timeout=patience)
        except asyncio.CancelledError:
            running.cancel()
            raise
        return self._finish(plan, running.result() if done else self._park(running, plan.context), started)

    @dataclass
    class _Plan:
        """What is left to do for a request that passed every check."""

        handler: _Handler
        args: dict
        context: Context
        tool: Optional[str] = None
        resource: Optional[dict] = None

    def _plan(self, request: Any, sync: bool) -> dict | _Plan:
        """The Answer to a request that runs no handler, or the _Plan of one
        that does."""
        if not isinstance(request, dict):
            return _refusal("bad-request", "a request is a JSON object")
        op = request.get("op")
        ops = self._ops(sync)
        if not isinstance(op, str) or op not in ops:
            return _refusal("unknown-op", f"unknown op {_dumps(op)}")
        bad = _bad_fields(request)
        if bad:
            return _refusal("bad-request", "request does not match its op's schema", bad)
        actor, scopes = request.get("actor"), request.get("scopes", ["read"])  # none named: least privilege
        context = Context("anonymous" if actor is None else actor, tuple(scopes),
                          request.get("session"), request.get("caller"))
        with self._lock:
            return ops[op](request, context)

    def _ops(self, sync: bool) -> dict[str, Callable]:
        ops = {"ping": self._ping, "manifest": self._manifest, "call": self._call, "read": self._read}
        if not self._stateless:
            ops.update(journal=self._journal, lease=self._take_lease, release=self._release)
            if not sync:  # a synchronous app never answers pending
                ops.update(poll=self._poll)
        return ops

    def _ping(self, _request: dict, _context: Context) -> dict:
        return {"ok": {"pong": True, "protocol": PROTOCOL, "version": self._version}}

    def _manifest(self, _request: dict, context: Context) -> dict:
        def visible(declared: Iterable) -> list[dict]:
            return [d.described for d in declared if _allowed(d.scopes, context.scopes)]
        return {"ok": {"protocol": PROTOCOL, "version": self._version, "app": self._info,
                       "tools": visible(self._tools.values()), "resources": visible(self._resources.values())}}

    @staticmethod
    def _known(declared: Mapping, context: Context) -> list[str]:
        """The names in `declared` this caller may see: a refusal must not
        tell the others."""
        return sorted(name for name, d in declared.items() if _allowed(d.scopes, context.scopes))

    @staticmethod
    def _forbidden(what: str, required: list[str], context: Context) -> dict:
        return _refusal("forbidden", f"{what} requires scopes {_dumps(required)}",
                        {"granted": list(context.scopes)})

    def _call(self, request: dict, context: Context) -> dict | _Plan:
        name, args = request["tool"], request.get("args") or {}
        tool = self._tools.get(name)
        refused = self._refused_call(tool, name, args, context)
        if refused is None:
            return self._Plan(tool.handler, args, context, tool=name)
        self._record_call(name, context, refused, 0)
        return refused

    def _refused_call(self, tool: Optional[_Tool], name: str, args: dict, context: Context) -> Optional[dict]:
        if tool is None:
            return _refusal("unknown-tool", f"no tool named {name}", {"known": self._known(self._tools, context)})
        if not _allowed(tool.scopes, context.scopes):
            return self._forbidden(name, tool.scopes, context)
        held = self._holder()
        if held and held["actor"] != context.actor and not tool.read_only:
            return self._leased(held)
        try:
            problems = _loads(_dumps(tool.validate(args) or tool.handler.problems(args)))
        except Exception as e:
            return _answer_of_error(e)
        if problems:
            return _refusal("invalid-args", f"arguments do not match {name}'s input schema", problems)
        return None

    def _read(self, request: dict, context: Context) -> dict | _Plan:
        r = self._resources.get(request["uri"])
        if r is None:
            return _refusal("unknown-resource", f"no resource {request['uri']}",
                            {"known": self._known(self._resources, context)})
        if not _allowed(r.scopes, context.scopes):
            return self._forbidden(request["uri"], r.scopes, context)
        return self._Plan(r.handler, {}, context, resource=r.described)

    def _finish(self, plan: _Plan, answer: dict, started: int) -> dict:
        if plan.tool is not None:
            self._record_call(plan.tool, plan.context, answer, _now_ms() - started)
        elif "ok" in answer:
            return {"ok": {"uri": plan.resource["uri"], "mime": plan.resource["mime"], "value": answer["ok"]}}
        return answer

    # -- memory: pending results, journal, lease ----------------------------

    def _record(self, entry: dict) -> None:
        if self._stateless:
            return
        with self._lock:
            self._seq += 1
            self._entries.append({**entry, "seq": self._seq, "at": _now_ms()})
            del self._entries[:-JOURNAL_CAP]

    def _record_call(self, tool: str, context: Context, answer: dict, ms: int) -> None:
        pending = {"pending": answer["pending"]} if "pending" in answer else {}
        self._record({"kind": "autonomous/call", "actor": context.actor, "tool": tool,
                      "outcome": _outcome(answer), "ms": ms, **pending})

    def _park(self, running: asyncio.Future, context: Context) -> dict:
        with self._lock:
            self._calls += 1
            id = f"p{self._epoch:x}-{self._calls}"
            cell = _Parked(context.actor, context.session)
            for k in [k for k, c in self._parked.items() if c.expired()]:
                del self._parked[k]
            if len(self._parked) >= MAX_PENDING:
                del self._parked[next(iter(self._parked))]  # the oldest
            self._parked[id] = cell

        def settled(done: asyncio.Future) -> None:
            self._running.discard(done)
            answer = _refusal("tool-threw", "cancelled") if done.cancelled() else done.result()
            cell.answer, cell.at = answer, _now_ms()
            self._record({"kind": "autonomous/settled", "pending": id, "outcome": _outcome(answer)})
        self._running.add(running)  # an event loop keeps only a weak reference
        running.add_done_callback(settled)
        return {"pending": id}

    def _poll(self, request: dict, context: Context) -> dict:
        id = request["id"]
        cell = self._parked.get(id)
        if cell is None or cell.expired():
            return _refusal("unknown-pending", f"no pending result {id} (expired or already collected)")
        owns = cell.actor == context.actor and (cell.actor != "anonymous" or cell.session == context.session)
        if not owns:
            return _refusal("not-owner", f"pending result {id} was started by another caller")
        if cell.answer is None:
            return {"pending": id}
        del self._parked[id]
        return cell.answer

    def _journal(self, request: dict, context: Context) -> dict:
        if not _allowed(["read"], context.scopes):
            return self._forbidden("journal", ["read"], context)
        since, limit = request.get("since") or 0, request.get("limit")
        newer = [e for e in self._entries if e["seq"] > since][:max(0, 100 if limit is None else int(limit))]
        return {"ok": {"seq": self._seq, "epoch": self._epoch, "entries": newer}}

    def _holder(self) -> Optional[dict]:
        return self._lease if self._lease and self._lease["until"] > _now_ms() else None

    @staticmethod
    def _leased(held: dict) -> dict:
        return _refusal("leased", f"runtime is leased by {_dumps(held['actor'])}; "
                        "writes by other actors are refused until the lease ends", dict(held))

    def _take_lease(self, request: dict, context: Context) -> dict:
        if not _allowed(["write"], context.scopes):
            return self._forbidden("lease", ["write"], context)
        held = self._holder()
        if held and held["actor"] != context.actor:
            answer = self._leased(held)
        else:
            ttl = min(int(request.get("ttl-ms") or DEFAULT_LEASE_MS), MAX_LEASE_MS)
            self._lease = {"actor": context.actor, "until": _now_ms() + ttl}
            answer = {"ok": dict(self._lease)}
        self._record({"kind": "autonomous/lease", "actor": context.actor, "outcome": _outcome(answer)})
        return answer

    def _release(self, _request: dict, context: Context) -> dict:
        if self._lease and self._lease["actor"] == context.actor:
            self._lease = None
        self._record({"kind": "autonomous/release", "actor": context.actor})
        return {"ok": {"released": True}}

    # -- bindings -----------------------------------------------------------

    def wsgi(self, app: Optional[Callable] = None, *, token: Any = ..., loopback: bool = False,
             path: str = "/autonomous") -> Callable:
        """A WSGI app serving the protocol to a bridge that presents `token`.
        Around `app` it answers `path` and passes every other request on;
        alone it answers any path.

        loopback=True instead of a token serves every process of this host
        and nothing beyond it. Never use it behind a reverse proxy on the same
        host: one that adds no forwarding header makes the whole network look
        like this host."""
        return _wsgi(self, app, _checked_token(token, loopback), path)

    def asgi(self, app: Optional[Callable] = None, *, token: Any = ..., loopback: bool = False,
             path: str = "/autonomous") -> Callable:
        """The same as an ASGI app: around `app`, or alone to be mounted."""
        return _asgi(self, app, _checked_token(token, loopback), path)

    async def connect(self, url: str, token: str, *, runtime_id: Optional[str] = None,
                      label: str = "python runtime", kind: str = "python",
                      on_status: Callable[[str, dict], Any] = lambda status, info: None) -> None:
        """Dial the bridge at `url` with the runtime token `token`, and dial
        again whenever the socket closes. Returns when the bridge refuses for
        good; cancel it to stop. Needs the `websockets` package."""
        await _connect(self, url, token, runtime_id or f"py-{random.getrandbits(32):08x}", label, kind, on_status)

    def connect_in_background(self, url: str, token: str, **options: Any) -> threading.Thread:
        """`connect` on a daemon thread with a loop of its own, for an app
        that has none."""
        thread = threading.Thread(target=lambda: asyncio.run(self.connect(url, token, **options)),
                                  name="autonomous", daemon=True)
        thread.start()
        return thread


# ---------------------------------------------------------------------------
# HTTP binding: the app serves one POST URL
# ---------------------------------------------------------------------------

_REASONS = {200: "OK", 400: "Bad Request", 401: "Unauthorized", 403: "Forbidden", 404: "Not Found",
            405: "Method Not Allowed", 413: "Content Too Large", 415: "Unsupported Media Type"}

_LOOPBACK = {"127.0.0.1", "::1", "::ffff:127.0.0.1"}


@dataclass
class _Reply:
    status: int
    answer: dict
    headers: tuple = ()

    @cached_property
    def body(self) -> bytes:
        return _wire(self.answer).encode()

    @property
    def all_headers(self) -> list[tuple[str, str]]:
        return [("content-type", "application/json"), ("cache-control", "no-store"),
                ("content-length", str(len(self.body))), *self.headers]


def _refused(status: int, type: str, message: str, *headers: tuple[str, str]) -> _Reply:
    return _Reply(status, _refusal(type, message), headers)


_TOO_LARGE = _refused(413, "bad-request", "the request body is too large", ("connection", "close"))


def _checked_token(token: Any, loopback: bool) -> Optional[bytes]:
    """The token as bytes, or None for an endpoint that serves its own host
    alone. Neither raises, and so does a token that is unset or blank: a
    missing environment variable must not open the endpoint."""
    if token is ... and loopback is True:
        return None
    if not isinstance(token, str) or not token.strip():
        raise ValueError("the endpoint needs a token, the secret the bridge presents (the one given is unset or "
                         "blank); loopback=True without a token serves this host alone")
    return token.encode()


def _refused_caller(method: str, header: Callable[[str], Optional[str]], address: Optional[str],
                    token: Optional[bytes]) -> Optional[_Reply]:
    """Why this caller is no bridge, or None. The request itself names the
    actor and scopes, so the bearer token is all that stands between the
    endpoint and whoever can reach it; and a browser is never a bridge."""
    if method != "POST":
        return _refused(405, "bad-request", "POST a Request as JSON", ("allow", "POST"))
    if header("origin"):
        return _refused(403, "auth/forbidden", "a browser may not call this endpoint")
    if (header("content-type") or "").split(";")[0].strip().lower() != "application/json":
        return _refused(415, "bad-request", "the content type must be application/json")
    if token is None:
        if address in _LOOPBACK and not header("x-forwarded-for") and not header("forwarded"):
            return None
        return _refused(403, "auth/forbidden", "this endpoint serves its own host alone")
    scheme, _, presented = (header("authorization") or "").partition(" ")
    if scheme.lower() == "bearer" and hmac.compare_digest(token, presented.strip().encode("utf-8", "replace")):
        return None
    return _refused(401, "auth/unauthorized", "a valid bearer token is required", ("www-authenticate", "Bearer"))


def _read_request(body: bytes) -> tuple[Any, Optional[_Reply]]:
    try:
        return _loads(body), None
    except (ValueError, RecursionError):
        return None, _refused(400, "bad-request", "the body must be one JSON value")


def _wsgi(runtime: Autonomous, app: Optional[Callable], token: Optional[bytes], path: str) -> Callable:
    def header_of(environ: dict) -> Callable[[str], Optional[str]]:
        def header(name: str) -> Optional[str]:
            key = name.upper().replace("-", "_")
            return environ.get(key if key == "CONTENT_TYPE" else f"HTTP_{key}")
        return header

    def body_of(environ: dict) -> Optional[bytes]:
        length = environ.get("CONTENT_LENGTH") or "0"
        size = int(length) if length.isdecimal() else 0
        return None if size > MAX_BODY_BYTES else environ["wsgi.input"].read(size)

    def reply_to(environ: dict) -> _Reply:
        refused = _refused_caller(environ["REQUEST_METHOD"], header_of(environ), environ.get("REMOTE_ADDR"), token)
        if refused:
            return refused
        body = body_of(environ)
        if body is None:
            return _TOO_LARGE
        request, unreadable = _read_request(body)
        return unreadable or _Reply(200, runtime.answer(request))

    def serve(environ: dict, start_response: Callable) -> Iterable[bytes]:
        if app is not None and environ.get("PATH_INFO", "") != path:
            return app(environ, start_response)
        reply = reply_to(environ)
        # hop-by-hop headers belong to the server, not to a WSGI app
        headers = [h for h in reply.all_headers if h[0] != "connection"]
        start_response(f"{reply.status} {_REASONS[reply.status]}", headers)
        return [reply.body]
    return serve


def _asgi(runtime: Autonomous, app: Optional[Callable], token: Optional[bytes], path: str) -> Callable:
    async def body_of(receive: Callable[[], Awaitable[dict]]) -> Optional[bytes]:
        body, more = b"", True
        while more:
            event = await receive()
            if event["type"] == "http.disconnect":
                return b""
            body += event.get("body", b"")
            if len(body) > MAX_BODY_BYTES:
                return None
            more = event.get("more_body", False)
        return body

    async def reply_to(scope: dict, receive: Callable) -> _Reply:
        headers = {k.decode("latin-1").lower(): v.decode("latin-1") for k, v in scope["headers"]}
        address = (scope.get("client") or (None,))[0]
        refused = _refused_caller(scope["method"], headers.get, address, token)
        if refused:
            return refused
        body = await body_of(receive)
        if body is None:
            return _TOO_LARGE
        request, unreadable = _read_request(body)
        return unreadable or _Reply(200, await runtime.answer_async(request))

    async def serve(scope: dict, receive: Callable, send: Callable) -> None:
        mine = scope["type"] == "http" and (app is None or scope["path"] == path)
        if not mine:
            if app is None:
                raise RuntimeError(f"the protocol endpoint serves http, not {scope['type']}")
            await app(scope, receive, send)
            return
        reply = await reply_to(scope, receive)
        await send({"type": "http.response.start", "status": reply.status,
                    "headers": [(k.encode(), v.encode()) for k, v in reply.all_headers]})
        await send({"type": "http.response.body", "body": reply.body})
    return serve


# ---------------------------------------------------------------------------
# Websocket binding: the app dials the bridge
# ---------------------------------------------------------------------------

# ws/replaced: another instance uses this runtime id; dialing would only take it back.
_FATAL = {"auth/unauthorized", "ws/unknown-target", "ws/unsupported-protocol", "ws/replaced"}


def _backoff(attempt: int) -> float:
    """Seconds before redial `attempt` (from 0): doubling to 30, with jitter
    so that a fleet that lost its bridge does not come back in lockstep."""
    return min(30.0, 0.5 * 2 ** min(attempt, 30)) * random.uniform(0.5, 1)


def _response_frame(id: Any, answer: dict) -> str:
    text = _wire({"ws/type": "response", "id": id, "answer": answer})
    if len(text) <= MAX_FRAME_CHARS:
        return text
    return _response_frame(id, _refusal("tool-threw", f"the answer has {len(text)} characters, more than the "
                                        f"{MAX_FRAME_CHARS} a frame may hold: ask for less"))


async def _serve_socket(runtime: Autonomous, socket: Any, say: Callable, running: set) -> Optional[dict]:
    """Answer the bridge until the socket closes; the error of a refusal that
    dialing again would only repeat, else None."""
    async def answer(frame: dict) -> None:
        reply = await runtime.answer_async(frame.get("request"))
        await socket.send(_response_frame(frame.get("id"), reply))

    async for text in socket:
        try:
            frame = _loads(text)
        except (ValueError, RecursionError):
            continue
        kind = frame.get("ws/type") if isinstance(frame, dict) else None
        if kind == "welcome":
            say("open", {"target": frame.get("target"), "runtime_id": frame.get("runtime/id")})
        elif kind == "refused" and (frame.get("error") or {}).get("type") in _FATAL:
            return frame["error"]
        elif kind == "request":
            task = asyncio.ensure_future(answer(frame))
            running.add(task)
            task.add_done_callback(lambda t: (running.discard(t), t.cancelled() or t.exception()))
    return None


async def _connect(runtime: Autonomous, url: str, token: str, runtime_id: str, label: str, kind: str,
                   on_status: Callable[[str, dict], Any]) -> None:
    try:
        from websockets.asyncio.client import connect
        from websockets.exceptions import WebSocketException
    except ImportError as e:
        raise ImportError("dialing a bridge needs the websockets package, 13 or newer: "
                          "pip install websockets") from e
    if not url or not token:
        raise ValueError("connect needs a url and a token")
    hello = {"ws/type": "hello", "protocol": PROTOCOL, "token": token, "runtime/id": runtime_id,
             "runtime/kind": kind, "runtime/label": label}
    attempt, running = 0, set()

    def say(status: str, info: dict) -> None:
        nonlocal attempt
        attempt = 0 if status == "open" else attempt
        try:
            on_status(status, info)
        except Exception:  # an observer must not break the link
            pass

    while True:
        say("connecting", {"url": url})
        why = "closed"
        try:
            async with connect(url, max_size=MAX_BODY_BYTES) as socket:
                await socket.send(_wire(hello))
                refused = await _serve_socket(runtime, socket, say, running)
            if refused:
                say("refused", refused)
                return
        except (OSError, WebSocketException, asyncio.TimeoutError) as e:
            why = str(e) or type(e).__name__
        delay = _backoff(attempt)
        attempt += 1
        say("reconnecting", {"reason": why, "in_seconds": delay, "attempt": attempt})
        await asyncio.sleep(delay)
