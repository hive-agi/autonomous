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
from collections import Counter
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
MAX_FRAME_BYTES = 4 * 1024 * 1024  # a bridge closes the socket on a longer one
MAX_FRAME_DEPTH = 128  # a bridge reads none that nests deeper
CLOSE_SECONDS = 1  # how long a bridge may take to confirm that a socket closes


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


# What a handler may end with and still be answered. SystemExit too: a tool
# that calls a command line's main() must not take the server with it.
_FAILURES = (Exception, asyncio.CancelledError, SystemExit)


def _attempt(f: Callable[[], Any], instead: Any) -> Any:
    """What `f` returns, or `instead` when it fails."""
    try:
        return f()
    except _FAILURES:
        return instead


def _text_of(read: Callable[[], Any], instead: str) -> str:
    """The text of what `read` returns, or `instead` when there is none."""
    return _attempt(lambda: str(read()), "") or instead


def _answer_of_error(e: BaseException) -> dict:
    """Total: whatever was raised has an Answer, even when reading it raises.
    Data that JSON cannot hold is left out."""
    if isinstance(e, asyncio.CancelledError):
        return _refusal("tool-threw", "cancelled")
    if not isinstance(e, Refusal):
        return _refusal("tool-threw", _text_of(lambda: e, type(e).__name__))
    return _refusal(_text_of(lambda: e.type, "tool-threw"), _text_of(lambda: e.message, "refused"),
                    _attempt(lambda: _loads(_dumps(e.data)), None))


def _answer_of_value(value: Any) -> dict:
    """The Ok of `value` as the JSON data it becomes on the wire."""
    try:
        return {"ok": _loads(_dumps(value))}
    except (TypeError, ValueError, RecursionError) as e:
        return _refusal("tool-threw", f"the result is not JSON: {e}")


def _encoded(answer: dict) -> str:
    """`answer` as JSON text. Total: this is the last step, and nothing
    answers for it."""
    try:
        return _wire(answer)
    except (TypeError, ValueError, RecursionError):
        return _wire(_refusal("tool-threw", "the answer cannot be written as JSON"))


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
# Requests and grants
# ---------------------------------------------------------------------------

_ANONYMOUS = "anonymous"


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


def _refused_request(request: Any, ops: Mapping) -> Optional[dict]:
    """Why `request` is none that `ops` can answer, or None."""
    if not isinstance(request, dict):
        return _refusal("bad-request", "a request is a JSON object")
    op = request.get("op")
    if not isinstance(op, str):
        return _refusal("unknown-op", "a request names its op, a string")
    if op not in ops:
        return _refusal("unknown-op", f"unknown op {_dumps(op)}")
    bad = _bad_fields(request)
    return _refusal("bad-request", "request does not match its op's schema", bad) if bad else None


def _context_of(request: dict) -> Context:
    actor, scopes = request.get("actor"), request.get("scopes", ["read"])  # none named: least privilege
    return Context(_ANONYMOUS if actor is None else actor, tuple(scopes), request.get("session"), request.get("caller"))


def _forbidden(what: str, required: list[str], context: Context) -> dict:
    return _refusal("forbidden", f"{what} requires scopes {_dumps(required)}", {"granted": list(context.scopes)})


# ---------------------------------------------------------------------------
# Declarations
# ---------------------------------------------------------------------------

_NAME = re.compile(r"[A-Za-z0-9_-]{1,64}\Z")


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


def _declared_scopes(scopes: Optional[Iterable[str]], default: str, what: str) -> list[str]:
    if isinstance(scopes, str):
        raise TypeError(f"the scopes of {what} are a list of names")
    return sorted(scopes) if scopes is not None else [default]


def _declared_input(handler: _Handler, given: Optional[Mapping]) -> dict:
    schema = handler.input_schema() if given is None else {"type": "object", "properties": {}, **given}
    if schema["type"] != "object":
        raise TypeError(f"the input of tool {handler.name} is a JSON Schema of type object")
    return schema


def _declared_tool(fn: Callable, *, name: Optional[str], description: Optional[str], title: Optional[str],
                   input: Optional[Mapping], output: Optional[Mapping], read_only: bool,
                   scopes: Optional[Iterable[str]], annotations: Optional[Mapping],
                   validate: Optional[Callable]) -> _Tool:
    id = name or fn.__name__
    if not _NAME.match(id):
        raise TypeError(f"a tool name is 1 to 64 of [A-Za-z0-9_-]: {id}")
    text = description or inspect.getdoc(fn)
    if not text:
        raise TypeError(f"tool {id} needs a docstring or a description: it is all an agent knows of it")
    handler = _Handler(fn, id)
    schema = _declared_input(handler, input)
    hints = {"readOnlyHint": read_only, **(annotations or {})}
    read_only = hints["readOnlyHint"] is True  # what agents are told is what a lease goes by
    needs = _declared_scopes(scopes, "read" if read_only else "write", id)
    described = {"name": id, "title": title or id, "description": text, "input-schema": schema,
                 "annotations": hints, "scopes": needs, **({} if output is None else {"output-schema": dict(output)})}
    return _Tool(handler, validate or validator(schema), read_only, needs, _loads(_dumps(described)))


def _visible(declared: Mapping, context: Context) -> dict:
    """What of `declared` this caller may see."""
    return {name: d for name, d in declared.items() if _allowed(d.scopes, context.scopes)}


def _known(declared: Mapping, context: Context) -> dict:
    """The names of that, as a refusal's data: it must not tell the others."""
    return {"known": sorted(_visible(declared, context))}


# ---------------------------------------------------------------------------
# What a runtime remembers. Each keeps one thing and knows no requests; the
# runtime holds its lock around every use of them.
# ---------------------------------------------------------------------------


class _Journal:
    """What happened: at most JOURNAL_CAP entries, oldest first."""

    def __init__(self, epoch: int):
        self.epoch, self.seq = epoch, 0
        self.entries: list[dict] = []

    def record(self, entry: dict) -> None:
        self.seq += 1
        self.entries.append({**entry, "seq": self.seq, "at": _now_ms()})
        del self.entries[:-JOURNAL_CAP]

    def page(self, since: float, limit: float) -> dict:
        newer = [e for e in self.entries if e["seq"] > since][:max(0, int(limit))]
        return {"seq": self.seq, "epoch": self.epoch, "entries": newer}


# An empty name, or one only of characters that show nothing: spaces, controls, zero-width and bidi marks.
_SHOWS_NOTHING = re.compile(
    "[\\u0000-\\u0020\\u007f-\\u00a0\\u1680\\u180e\\u2000-\\u200f\\u2028-\\u202f\\u205f-\\u206f\\u3000\\ufeff]*")


def _names_nobody(actor: str) -> bool:
    return actor == _ANONYMOUS or _SHOWS_NOTHING.fullmatch(actor) is not None


def _owner(context: Context) -> tuple:
    """Whose a pending result is: the actor's, or without one the session's."""
    return ("session", context.session) if _names_nobody(context.actor) else ("actor", context.actor)


@dataclass
class _Cell:
    """The result of a call that was answered pending."""

    owner: tuple
    answer: Optional[dict] = None
    at: int = 0  # when the answer came

    def settle(self, answer: dict) -> None:
        self.answer, self.at = answer, _now_ms()

    @property
    def expired(self) -> bool:
        """Nobody came for the answer in time. A call still running never expires."""
        return self.answer is not None and self.at < _now_ms() - PENDING_TTL_MS


def _crowded_out(cells: Mapping[str, _Cell], owner: tuple) -> str:
    """The id a full store gives up for a call of `owner`: from who holds the
    most with that call counted, `owner` before others who hold as many, the
    answer that came first, or without one the call made first. So whoever
    holds no more than an equal share of the room loses nothing to another.
    With more owners than room there is no such share, and the oldest goes."""
    held = Counter([owner, *(cell.owner for cell in cells.values())])
    most = max(held.values())
    of_most = [id for id, cell in cells.items() if held[cell.owner] == most]
    given = [id for id in of_most if cells[id].owner == owner] or of_most
    settled = [id for id in given if cells[id].answer is not None]
    return min(settled, key=lambda id: cells[id].at) if settled else given[0]


class _Pending:
    """Results that wait for whoever made the call."""

    def __init__(self, epoch: int):
        self.epoch, self.calls = epoch, 0
        self.cells: dict[str, _Cell] = {}

    def park(self, context: Context) -> tuple[str, _Cell]:
        owner = _owner(context)
        self._make_room(owner)
        self.calls += 1
        id, cell = f"p{self.epoch:x}-{self.calls}", _Cell(owner)
        self.cells[id] = cell
        return id, cell

    def _make_room(self, owner: tuple) -> None:
        self.cells = {id: cell for id, cell in self.cells.items() if not cell.expired}
        if len(self.cells) >= MAX_PENDING:
            del self.cells[_crowded_out(self.cells, owner)]

    def collect(self, id: str, context: Context) -> dict:
        cell = self.cells.get(id)
        if cell is None or cell.expired:
            return _refusal("unknown-pending", f"no pending result {id} (expired, already collected, or dropped "
                                               "to make room)")
        if cell.owner != _owner(context):
            return _refusal("not-owner", f"pending result {id} was started by another caller")
        if cell.answer is None:
            return {"pending": id}
        del self.cells[id]
        return cell.answer


class _Lease:
    """Who alone may write, and until when."""

    def __init__(self) -> None:
        self.held: Optional[dict] = None

    def refused(self, actor: str) -> Optional[dict]:
        """The refusal of what `actor` may not do now, or None."""
        held = self.held
        if held is None or held["until"] <= _now_ms() or held["actor"] == actor:
            return None
        return _refusal("leased", f"runtime is leased by {_dumps(held['actor'])}; "
                                  "writes by other actors are refused until the lease ends", dict(held))

    def take(self, actor: str, ttl_ms: float) -> dict:
        self.held = {"actor": actor, "until": _now_ms() + int(min(ttl_ms, MAX_LEASE_MS))}
        return dict(self.held)

    def release(self, actor: str) -> None:
        if self.held and self.held["actor"] == actor:
            self.held = None


# ---------------------------------------------------------------------------
# Operations: (state, request, context) -> an Answer, or the _Work that makes one
# ---------------------------------------------------------------------------


class _State:
    """What the operations of one runtime share."""

    def __init__(self, info: dict, stateless: bool, pending_after_ms: float):
        epoch = _now_ms()
        self.info, self.stateless = info, stateless
        self.patience = None if stateless else pending_after_ms / 1000  # seconds
        self.lock = threading.RLock()
        self.version = 0
        self.tools: dict[str, _Tool] = {}
        self.resources: dict[str, _Resource] = {}
        self.journal, self.pending, self.lease = _Journal(epoch), _Pending(epoch), _Lease()
        self.running: set[asyncio.Future] = set()  # an event loop keeps only weak references

    def record(self, entry: dict) -> None:
        if not self.stateless:
            with self.lock:
                self.journal.record(entry)


@dataclass
class _Work:
    """What is left of a request that passed every check: run its handler."""

    handler: _Handler
    args: dict
    context: Context
    finish: Callable[[dict], dict]  # the Answer to the request, from the handler's own
    may_pend: bool

    def run(self) -> dict:
        try:
            value = self.handler.call(self.args, self.context)
            return _answer_of_value(asyncio.run(value) if self.handler.is_async else value)
        except _FAILURES as e:
            return _answer_of_error(e)

    async def run_async(self) -> dict:
        try:
            if self.handler.is_async:
                return _answer_of_value(await self.handler.call(self.args, self.context))
            return _answer_of_value(await asyncio.to_thread(self.handler.call, self.args, self.context))
        except _FAILURES as e:
            return _answer_of_error(e)


def _ping(state: _State, _request: dict, _context: Context) -> dict:
    return {"ok": {"pong": True, "protocol": PROTOCOL, "version": state.version}}


def _manifest(state: _State, _request: dict, context: Context) -> dict:
    def described(declared: Mapping) -> list[dict]:
        return [d.described for d in _visible(declared, context).values()]
    return {"ok": {"protocol": PROTOCOL, "version": state.version, "app": state.info,
                   "tools": described(state.tools), "resources": described(state.resources)}}


def _refused_call(state: _State, name: str, args: dict, context: Context) -> Optional[dict]:
    tool = state.tools.get(name)
    if tool is None:
        return _refusal("unknown-tool", f"no tool named {name}", _known(state.tools, context))
    if not _allowed(tool.scopes, context.scopes):
        return _forbidden(name, tool.scopes, context)
    held = None if tool.read_only else state.lease.refused(context.actor)
    if held:
        return held
    problems = tool.validate(args) or tool.handler.problems(args)
    if problems:
        return _refusal("invalid-args", f"arguments do not match {name}'s input schema", _loads(_dumps(problems)))
    return None


def _call(state: _State, request: dict, context: Context) -> dict | _Work:
    name, args, started = request["tool"], request.get("args") or {}, _now_ms()

    def journaled(answer: dict) -> dict:
        pending = {"pending": answer["pending"]} if "pending" in answer else {}
        state.record({"kind": "autonomous/call", "actor": context.actor, "tool": name,
                      "outcome": _outcome(answer), "ms": _now_ms() - started, **pending})
        return answer
    try:
        refused = _refused_call(state, name, args, context)
    except Exception as e:  # a validator of the app's own
        refused = _answer_of_error(e)
    return journaled(refused) if refused else _Work(state.tools[name].handler, args, context, journaled, True)


def _read(state: _State, request: dict, context: Context) -> dict | _Work:
    uri = request["uri"]
    r = state.resources.get(uri)
    if r is None:
        return _refusal("unknown-resource", f"no resource {uri}", _known(state.resources, context))
    if not _allowed(r.scopes, context.scopes):
        return _forbidden(uri, r.scopes, context)

    def enveloped(answer: dict) -> dict:
        return {"ok": {"uri": uri, "mime": r.described["mime"], "value": answer["ok"]}} if "ok" in answer else answer
    return _Work(r.handler, {}, context, enveloped, False)


def _poll(state: _State, request: dict, context: Context) -> dict:
    return state.pending.collect(request["id"], context)


def _journal(state: _State, request: dict, context: Context) -> dict:
    if not _allowed(["read"], context.scopes):
        return _forbidden("journal", ["read"], context)
    limit = request.get("limit")
    return {"ok": state.journal.page(request.get("since") or 0, 100 if limit is None else limit)}


def _take_lease(state: _State, request: dict, context: Context) -> dict:
    if not _allowed(["write"], context.scopes):
        return _forbidden("lease", ["write"], context)
    answer = (state.lease.refused(context.actor)
              or {"ok": state.lease.take(context.actor, request.get("ttl-ms") or DEFAULT_LEASE_MS)})
    state.record({"kind": "autonomous/lease", "actor": context.actor, "outcome": _outcome(answer)})
    return answer


def _release(state: _State, _request: dict, context: Context) -> dict:
    state.lease.release(context.actor)
    state.record({"kind": "autonomous/release", "actor": context.actor})
    return {"ok": {"released": True}}


_STATELESS_OPS = {"ping": _ping, "manifest": _manifest, "call": _call, "read": _read}
_SYNC_OPS = {**_STATELESS_OPS, "journal": _journal, "lease": _take_lease, "release": _release}
_ALL_OPS = {**_SYNC_OPS, "poll": _poll}


def _begin(state: _State, request: Any, ops: Mapping) -> dict | _Work:
    """The Answer to a request that runs no handler, or the _Work of one that does."""
    ops = _STATELESS_OPS if state.stateless else ops
    try:
        refused = _refused_request(request, ops)
        if refused:
            return refused
        with state.lock:
            return ops[request["op"]](state, request, _context_of(request))
    except Exception as e:
        return _answer_of_error(e)


def _answer_of_done(done: asyncio.Future) -> dict:
    """The Answer of a call that ended, however it did."""
    if done.cancelled():
        return _refusal("tool-threw", "cancelled")
    e = done.exception()
    return done.result() if e is None else _answer_of_error(e)


def _parked(state: _State, running: asyncio.Future, context: Context) -> dict:
    """The pending Answer of a call that is still `running`."""
    with state.lock:
        id, cell = state.pending.park(context)

    def settled(done: asyncio.Future) -> None:
        state.running.discard(done)
        answer = _answer_of_done(done)
        with state.lock:
            cell.settle(answer)
        state.record({"kind": "autonomous/settled", "pending": id, "outcome": _outcome(answer)})
    state.running.add(running)
    running.add_done_callback(settled)
    return {"pending": id}


async def _settled(state: _State, work: _Work) -> dict:
    """The Answer of `work`: its own, or a pending one when it takes too long."""
    # A task of its own, so that a handler that was cancelled is told from a
    # caller that was.
    running = asyncio.ensure_future(work.run_async())
    try:
        done, _ = await asyncio.wait({running}, timeout=state.patience if work.may_pend else None)
    except asyncio.CancelledError:
        running.cancel()
        raise
    return _answer_of_done(running) if done else _parked(state, running, work.context)


# ---------------------------------------------------------------------------
# The runtime
# ---------------------------------------------------------------------------


class Autonomous:
    """The app as agents see it.

    stateless: for an app whose requests share no memory (several worker
    processes, serverless): it keeps no journal and honours no lease.
    pending_after_ms: under ASGI or a websocket, how long a call may run
    before it is answered as pending and collected later. Under WSGI every
    call runs to its end in the thread that serves the request.
    """

    def __init__(self, name: str, *, description: Optional[str] = None, version: Optional[str] = None,
                 stateless: bool = False, pending_after_ms: float = 25):
        if not name:
            raise TypeError("Autonomous needs a name")
        info = {"name": name, "description": description, "version": version}
        self._state = _State({k: v for k, v in info.items() if v is not None}, stateless, pending_after_ms)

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
        def declare(f: Callable) -> Callable:
            tool = _declared_tool(f, name=name, description=description, title=title, input=input, output=output,
                                  read_only=read_only, scopes=scopes, annotations=annotations, validate=validate)
            self._declare(self._state.tools, tool.handler.name, tool)
            return f
        return declare if fn is None else declare(fn)

    def resource(self, uri: str, *, name: Optional[str] = None, description: Optional[str] = None,
                 mime: str = "application/json", scopes: Optional[Iterable[str]] = None) -> Callable:
        """Decorator: let agents read what this function returns as `uri`."""
        def declare(fn: Callable) -> Callable:
            described = {"uri": uri, "name": name or fn.__name__,
                         "description": description or inspect.getdoc(fn) or "", "mime": mime}
            self._declare(self._state.resources, uri,
                          _Resource(_Handler(fn, uri), _declared_scopes(scopes, "read", uri), described))
            return fn
        return declare

    def _declare(self, declared: dict, id: str, what: Any) -> None:
        with self._state.lock:
            declared[id] = what
            self._state.version += 1

    def remove(self, id: str) -> None:
        """Take back tool or resource `id`."""
        with self._state.lock:
            if self._state.tools.pop(id, None) or self._state.resources.pop(id, None):
                self._state.version += 1

    def record(self, kind: str, *, actor: Optional[str] = None, **data: Any) -> None:
        """Journal what the app or a human did."""
        self._state.record({**_loads(_dumps(data)), "kind": kind, **({"actor": actor} if actor else {})})

    # -- answering ----------------------------------------------------------

    def answer(self, request: Any) -> dict:
        """The Answer to one Request, both plain data. Never raises. The
        handler runs in this thread to its end, so nothing is ever pending
        here: an event loop uses `answer_async`."""
        begun = _begin(self._state, request, _SYNC_OPS)
        return begun.finish(begun.run()) if isinstance(begun, _Work) else begun

    async def answer_async(self, request: Any) -> dict:
        """The Answer to one Request, on an event loop. A plain function runs
        in a worker thread. Never raises."""
        begun = _begin(self._state, request, _ALL_OPS)
        return begun.finish(await _settled(self._state, begun)) if isinstance(begun, _Work) else begun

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
        hello = _hello(token, runtime_id or f"py-{random.getrandbits(32):08x}", label, kind)
        await _Link(self, url, hello, on_status).run()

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
        return _encoded(self.answer).encode()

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

_RUNTIME_ID = re.compile(r"[A-Za-z0-9._-]{1,64}\Z")


def _backoff(attempt: int) -> float:
    """Seconds before redial `attempt` (from 0): doubling to 30, with jitter
    so that a fleet that lost its bridge does not come back in lockstep."""
    return min(30.0, 0.5 * 2 ** min(attempt, 30)) * random.uniform(0.5, 1)


def _nests_within(depth: int, x: Any) -> bool:
    """Do the lists and dicts of `x` nest at most `depth` deep?"""
    if not isinstance(x, (dict, list)):
        return True
    return depth > 0 and all(_nests_within(depth - 1, v) for v in (x.values() if isinstance(x, dict) else x))


def _unreadable(answer: dict, text: str) -> Optional[str]:
    """Why the bridge would not read `answer` from frame `text`, or None."""
    if not _nests_within(MAX_FRAME_DEPTH - 1, answer):  # the frame is a level too
        return f"the answer makes a frame that nests more than {MAX_FRAME_DEPTH} deep: ask for less, or flatten it"
    size = len(text.encode())
    if size > MAX_FRAME_BYTES:
        return f"the answer has {size} bytes, more than the {MAX_FRAME_BYTES} a frame may hold: ask for less"
    return None


def _response_frame(id: Any, answer: dict) -> str:
    """The frame that answers request `id`: with `answer`, or with why no
    frame can hold it."""
    def frame(a: dict) -> str:
        return f'{{"ws/type":"response","id":{_wire(id)},"answer":{_encoded(a)}}}'
    text = frame(answer)
    why = _unreadable(answer, text)
    return text if why is None else frame(_refusal("tool-threw", why))


def _keep(tasks: set, work: Awaitable) -> None:
    """Run `work` in the background, in `tasks` until it ends. Its socket may
    be gone by then, and that harms nobody."""
    task = asyncio.ensure_future(work)
    tasks.add(task)
    task.add_done_callback(lambda t: (tasks.discard(t), t.cancelled() or t.exception()))


def _websockets() -> tuple:
    """How to dial, and what a socket that fails raises."""
    try:
        from websockets.asyncio.client import connect
        from websockets.exceptions import WebSocketException
    except ImportError as e:
        raise ImportError("dialing a bridge needs the websockets package, 13 or newer: "
                          "pip install websockets") from e
    return connect, (OSError, WebSocketException, asyncio.TimeoutError)


def _hello(token: str, runtime_id: str, label: str, kind: str) -> dict:
    if not token:
        raise ValueError("connect needs a token")
    if not _RUNTIME_ID.match(runtime_id):  # a bridge would pick another at every dial
        raise ValueError(f"a runtime_id is 1 to 64 of [A-Za-z0-9._-]: {runtime_id}")
    return {"ws/type": "hello", "protocol": PROTOCOL, "token": token, "runtime/id": runtime_id,
            "runtime/kind": kind, "runtime/label": label}


def _is_fatal(error: dict) -> bool:
    """Would dialing again only repeat the refusal `error`?"""
    return isinstance(error.get("type"), str) and error["type"] in _FATAL


def _frame_in(text: str | bytes) -> dict:
    """The frame in `text`; an empty one, which says nothing, when there is none."""
    try:
        frame = _loads(text)
    except (ValueError, RecursionError):
        return {}
    return frame if isinstance(frame, dict) else {}


class _Link:
    """The connection of one runtime to one bridge, over one socket after
    another."""

    def __init__(self, runtime: Autonomous, url: str, hello: dict, on_status: Callable[[str, dict], Any]):
        self.runtime, self.url, self.hello, self.on_status = runtime, url, hello, on_status
        self.attempt = 0  # dials since the last welcome
        self.answering: set[asyncio.Future] = set()  # an event loop keeps only weak references
        self.closing: set[asyncio.Future] = set()

    # -- what is told ---------------------------------------------------------

    def say(self, status: str, info: dict) -> None:
        try:
            self.on_status(status, info)
        except Exception:  # an observer must not break the link
            pass

    def lost(self, reason: str) -> float:
        """Tell that the socket is gone, and answer the seconds until the next dial."""
        delay = _backoff(self.attempt)
        self.attempt += 1
        self.say("reconnecting", {"reason": reason, "in_seconds": delay, "attempt": self.attempt})
        return delay

    # -- one frame ------------------------------------------------------------

    def welcomed(self, frame: dict) -> None:
        self.attempt = 0
        self.say("open", {"target": frame.get("target"), "runtime_id": frame.get("runtime/id")})

    async def answer(self, socket: Any, frame: dict) -> None:
        reply = await self.runtime.answer_async(frame.get("request"))
        await socket.send(_response_frame(frame.get("id"), reply))

    # -- one socket -----------------------------------------------------------

    async def refusal_on(self, socket: Any) -> Optional[dict]:
        """Answer the bridge until it refuses this runtime, and return that
        error, or until the socket closes, and return None. A refusal is
        enough: not every server closes the socket after it."""
        async for text in socket:
            frame = _frame_in(text)
            kind = frame.get("ws/type")
            if kind == "welcome":
                self.welcomed(frame)
            elif kind == "request":
                _keep(self.answering, self.answer(socket, frame))
            elif kind == "refused":
                error = frame.get("error")
                return error if isinstance(error, dict) else {}
        return None

    async def serve(self, dial: Callable) -> Optional[dict]:
        """Dial one socket and serve it to its end: what `refusal_on` returns.
        Nobody waits for it to close."""
        socket = await dial(self.url, max_size=MAX_FRAME_BYTES, close_timeout=CLOSE_SECONDS)
        try:
            await socket.send(_wire(self.hello))
            return await self.refusal_on(socket)
        finally:
            _keep(self.closing, socket.close())

    # -- all of them ----------------------------------------------------------

    async def keep(self) -> None:
        """Serve one socket after another until a refusal that dialing again
        would only repeat."""
        dial, failures = _websockets()
        while True:
            self.say("connecting", {"url": self.url})
            try:
                error = await self.serve(dial)
                why = "closed" if error is None else _text_of(lambda: error["message"], "refused")
            except failures as e:
                error, why = None, str(e) or type(e).__name__
            if error and _is_fatal(error):
                self.say("refused", error)
                return
            await asyncio.sleep(self.lost(why))

    async def run(self) -> None:
        """`keep`, and however that ends, wait for the sockets that still close."""
        try:
            await self.keep()
        finally:
            if self.closing:
                await asyncio.wait(self.closing)
