# autonomous for JavaScript

Let AI agents operate your app through the tools it declares, and nothing
else. One file, no dependencies, TypeScript types included. Works in browsers,
Node 20+, Deno, Bun and workers, with any framework or none.

Copy [`autonomous.js`](autonomous.js) and `autonomous.d.ts` into your project
(the package is not on npm yet).

```js
import { createAutonomous, refuse } from './autonomous.js'

export const agents = createAutonomous({ name: 'shop', description: 'The web shop' })
  .tool('cart_add', {
    description: 'Put a product in the cart',
    input: {
      type: 'object',
      properties: { sku: { type: 'string' }, qty: { type: 'integer', minimum: 1 } },
      required: ['sku'],
    },
  }, ({ sku, qty = 1 }, { actor }) => {
    if (!catalog.has(sku)) return refuse('shop/unknown-sku', `no product ${sku}`)
    return cart.add(sku, qty, actor)
  })
  .resource('shop://cart', { description: 'What is in the cart' }, () => cart.items())
```

Arguments are checked against `input` before the handler runs, and the agent
is told what to fix. A handler may be async. It returns any JSON value; it
refuses with `refuse(type, message, data)`, returned or thrown.

## In a page: dial the bridge

```js
agents.connect({ url: 'wss://bridge.example/autonomous/ws', token })
```

The connection redials by itself. Each tab is an instance that agents see and
can attach to. `connect` returns `{ runtimeId, status, stop() }`, and
`onStatus` reports `connecting`, `open`, `reconnecting`, `refused`, `stopped`.
It may call `stop()`: nothing is dialed and nothing reported after `stopped`.

Tools belong to the module that owns the state, not to a component, so any
framework works the same. A tool that only makes sense while something is on
screen can come and go with it:

```js
useEffect(() => {                                    // React; onMounted/onUnmounted in Vue
  agents.tool('checkout_pay', spec, pay)
  return () => { agents.remove('checkout_pay') }
}, [])
```

The token reaches everyone who can open the page. Serve it to people who may
be driven by an agent, and see [security](../../doc/security.md).

## In a server: let the bridge call

```js
app.post('/autonomous', agents.nodeHandler({ token: process.env.SHOP_TOKEN }))   // Express
http.createServer(agents.nodeHandler({ token })).listen(3000)                     // node:http

export const POST = agents.handler({ token })                                     // Next.js route
app.post('/autonomous', (c) => agents.handler({ token })(c.req.raw))              // Hono
Deno.serve(agents.handler({ token }))                                             // Deno; Bun: { fetch: .. }
```

Then:

```sh
bb serve --url https://shop.example/autonomous --token-env SHOP_TOKEN
```

The handler checks the token, refuses browsers, and throws when there is none
or it is blank: an unset variable must not open the endpoint.

For development, `{ loopback: true }` in place of a token serves every process
of this host and nothing beyond it. Never use it behind a reverse proxy on the
same host: one that adds no `x-forwarded-for` makes the whole network look like
this host. `handler` cannot see where a request comes from, so it always needs
a token.

**Serverless, or several replicas?** Pass `stateless: true` to
`createAutonomous`. The app then offers what it can keep: tools and
resources, no pending results, journal or lease.

## What agents may do

A tool needs scope `write`, or `read` with `readOnly: true`, unless it names
its own: `scopes: ['shop/refund']`. The bridge decides who has which; the
handler's second argument says who is asking.

```js
agents.record({ kind: 'shop/checkout', actor: user.id })   // journal what a human did
```

## Another JSON Schema dialect

The built-in validator covers the assertions that matter for tool arguments
(types, enums, ranges, patterns, required and additional properties,
`allOf`/`anyOf`/`oneOf`/`not`, local `$ref`). A schema with an assertion it
does not know is refused when the tool is declared, never ignored. Bring your
own with `validate`:

```js
import { z } from 'zod'
const Args = z.object({ sku: z.string() })
agents.tool('cart_add', {
  description: 'Put a product in the cart',
  input: z.toJSONSchema(Args),
  validate: (args) => {
    const { error } = Args.safeParse(args)
    return error ? Object.fromEntries(error.issues.map((i) => [i.path.join('.'), [i.message]])) : null
  },
}, handler)
```

Tests: `node --test` here, `bb test-sdk js` at the root for conformance.
