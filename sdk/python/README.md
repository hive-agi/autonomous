# autonomous for Python

Let AI agents operate your app through the tools it declares, and nothing
else. One file, Python 3.10+, no dependencies.

```sh
pip install "autonomous-runtime @ git+https://github.com/hive-agi/autonomous#subdirectory=sdk/python"
```

or copy [`autonomous.py`](autonomous.py). (It is not on PyPI yet.)

```python
from autonomous import Autonomous, Context, Refusal

agents = Autonomous("shop", description="The web shop")

@agents.tool
def cart_add(sku: str, ctx: Context, qty: int = 1) -> dict:
    "Put a product in the cart."
    if sku not in catalog:
        raise Refusal("shop/unknown-sku", f"no product {sku}")
    return cart.add(sku, qty, by=ctx.actor)

@agents.resource("shop://cart")
def cart_items():
    "What is in the cart"
    return cart.items()
```

The type hints are the input schema, the docstring is the description, and
arguments are checked before the function runs. A parameter annotated
`Context` receives who is asking and is never shown to the agent. Functions may
be `async`. Give `input=` (a JSON Schema), `description=`, `scopes=` or
`read_only=True` to `@agents.tool(...)` when the signature is not enough.

## Let the bridge call your app

```python
app.wsgi_app = agents.wsgi(app.wsgi_app, token=os.environ["SHOP_TOKEN"])      # Flask
application = agents.wsgi(get_wsgi_application(), token=...)                   # Django, wsgi.py
app.mount("/autonomous", agents.asgi(token=...))                              # FastAPI, Starlette
application = agents.asgi(get_asgi_application(), token=...)                   # Django, asgi.py
```

Around an app they answer `/autonomous` (`path=`) and pass everything else on.
Then:

```sh
bb serve --url https://shop.example/autonomous --token-env SHOP_TOKEN
```

The endpoint checks the token, refuses browsers, and raises when there is none
or it is blank: a missing variable must not open it.

For development, `loopback=True` in place of a token serves every process of
this host and nothing beyond it. Never use it behind a reverse proxy on the
same host: one that adds no `x-forwarded-for` makes the whole network look like
this host.

**Several worker processes?** `Autonomous("shop", stateless=True)`. The app
then offers what it can keep: tools and resources, no pending results, journal
or lease.

## Or dial the bridge

For a script, a worker, a desktop app: anything that cannot be called.

```python
await agents.connect("wss://bridge.example/autonomous/ws", token)              # on your loop
agents.connect_in_background("wss://bridge.example/autonomous/ws", token)      # on a thread
```

This needs `pip install websockets` (13 or newer). It redials by itself and
returns only when the bridge refuses for good.

## What agents may do

A tool needs scope `write`, or `read` with `read_only=True`, unless it names
its own: `scopes=["shop/refund"]`. The bridge decides who has which.

```python
agents.record("shop/checkout", actor=user.id)     # journal what a human did
```

Tests: `python -W error -m unittest discover -s tests` here, `bb test-sdk python`
at the root for conformance.
