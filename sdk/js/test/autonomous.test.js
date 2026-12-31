import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createServer, request as httpRequest } from 'node:http'
import { createAutonomous, refuse, validator } from '../autonomous.js'
import { createKit } from '../conformance/kit.js'

const agent = { actor: 'ada', scopes: ['read', 'write'] }
const JSON_TYPE = { 'content-type': 'application/json' }

test('the validator says where and what, and accepts what matches', () => {
  const check = validator({
    type: 'object',
    properties: {
      sku: { type: 'string', minLength: 2, pattern: '^[a-z]+$' },
      qty: { type: 'integer', minimum: 1, maximum: 9 },
      tags: { type: 'array', items: { enum: ['a', 'b'] }, uniqueItems: true },
      to: { $ref: '#/$defs/address' },
      when: { anyOf: [{ type: 'null' }, { type: 'string' }] },
    },
    required: ['sku'],
    additionalProperties: false,
    $defs: { address: { type: 'object', properties: { zip: { type: 'string' } }, required: ['zip'] } },
  })
  assert.equal(check({ sku: 'ab', qty: 1, tags: ['a', 'b'], to: { zip: '1' }, when: null }), null)
  const rows = [
    [{}, 'sku'], [{ sku: 'a' }, 'sku'], [{ sku: 'A1' }, 'sku'], [{ sku: 'ab', qty: 1.5 }, 'qty'],
    [{ sku: 'ab', qty: 10 }, 'qty'], [{ sku: 'ab', tags: ['c'] }, 'tags.0'], [{ sku: 'ab', tags: ['a', 'a'] }, 'tags'],
    [{ sku: 'ab', to: {} }, 'to.zip'], [{ sku: 'ab', when: 3 }, 'when'], [{ sku: 'ab', extra: 1 }, 'extra'],
    [[], ''], [null, ''],
  ]
  for (const [value, path] of rows) assert.deepEqual(Object.keys(check(value)), [path], JSON.stringify(value))
})

test('a multiple is one whatever its double says, and an integer is exact', () => {
  const rows = [[0.1, 0.3, true], [0.01, 19.99, true], [0.1, 0.35, false], [2, 9007199254740991, false],
    [2, 9007199254740990, true], [3, -9, true], [1e-300, 0, true]]
  for (const [n, v, ok] of rows) assert.equal(validator({ multipleOf: n })(v) === null, ok, `${v} of ${n}`)
})

test('a recursive schema is checked to the bottom', () => {
  const check = validator({ type: 'object', properties: { next: { $ref: '#' }, n: { type: 'integer' } } })
  assert.equal(check({ n: 1, next: { n: 2, next: {} } }), null)
  assert.deepEqual(Object.keys(check({ next: { next: { n: 'x' } } })), ['next.next.n'])
})

test('a schema that asserts what the validator cannot check is refused, not ignored', () => {
  for (const s of [{ if: {} }, { multipleOf: 0 }, { type: 'text' }, { $ref: 'https://x.example/s' }, { $ref: '#/$defs/none' },
    { patternProperties: {}, additionalProperties: false }, { properties: { a: { contains: {} } } }]) {
    assert.throws(() => validator(s), TypeError, JSON.stringify(s))
  }
})

test('inherited names are neither arguments, tools nor ops', async () => {
  const app = createAutonomous({ name: 'x' }).tool('t', {
    description: 'd', input: { properties: { constructor: { type: 'string' } }, required: ['toString'] },
  }, () => 1)
  assert.equal((await app.answer({ op: 'constructor', ...agent })).error.type, 'unknown-op')
  assert.equal((await app.answer({ op: 'call', tool: 'constructor', ...agent })).error.type, 'unknown-tool')
  assert.deepEqual((await app.answer({ op: 'call', tool: 't', args: {}, ...agent })).error.data,
    { toString: ['missing required key'] })
})

test('what a tool declares is checked when it is declared', () => {
  const app = createAutonomous({ name: 'x' })
  const spec = { description: 'd' }
  assert.throws(() => createAutonomous({}), TypeError)
  assert.throws(() => app.tool('has space', spec, () => 1), TypeError)
  assert.throws(() => app.tool('t', {}, () => 1), TypeError)
  assert.throws(() => app.tool('t', spec), TypeError)
  assert.throws(() => app.tool('t', { ...spec, input: { type: 'array' } }, () => 1), TypeError)
  assert.throws(() => app.tool('t', { ...spec, scopes: 'read' }, () => 1), TypeError)
})

test('a result crosses as JSON, whatever the handler returned', async () => {
  const cyclic = {}
  cyclic.self = cyclic
  const rows = [
    [() => undefined, { ok: null }],
    [() => ({ at: new Date(0), no: undefined }), { ok: { at: '1970-01-01T00:00:00.000Z' } }],
    [() => { throw refuse('shop/closed', 'closed') }, { error: { type: 'shop/closed', message: 'closed' } }],
    [async () => refuse('shop/closed', 'closed', { opens: 9 }),
      { error: { type: 'shop/closed', message: 'closed', data: { opens: 9 } } }],
  ]
  for (const [handler, answer] of rows) {
    const app = createAutonomous({ name: 'x' }).tool('t', { description: 'd' }, handler)
    assert.deepEqual(await app.answer({ op: 'call', tool: 't', ...agent }), answer)
  }
  const app = createAutonomous({ name: 'x' }).tool('t', { description: 'd' }, () => cyclic)
  assert.equal((await app.answer({ op: 'call', tool: 't', ...agent })).error.type, 'tool-threw')
})

test('a refusal names only what its caller may see', async () => {
  const app = createKit()
  const known = async (request) => (await app.answer(request)).error.data.known
  assert.deepEqual(await known({ op: 'call', tool: 'x', scopes: ['kit/danger'] }), ['kit_admin'])
  assert.equal((await known({ op: 'call', tool: 'x', scopes: ['read'] })).includes('kit_set'), false)
  assert.deepEqual(await known({ op: 'read', uri: 'x', scopes: ['read'] }), ['kit://note'])
})

test('a lease goes by what agents are told of a tool', async () => {
  const app = createAutonomous({ name: 'x' })
    .tool('peek', { description: 'd', annotations: { readOnlyHint: true } }, () => 1)
    .tool('poke', { description: 'd', readOnly: true, annotations: { readOnlyHint: false } }, () => 1)
  await app.answer({ op: 'lease', ...agent })
  const eve = { actor: 'eve', scopes: ['read', 'write'] }
  assert.deepEqual(await app.answer({ op: 'call', tool: 'peek', ...eve }), { ok: 1 })
  assert.equal((await app.answer({ op: 'call', tool: 'poke', ...eve })).error.type, 'leased')
})

test('the time to collect an answer counts from the end of its call', async (t) => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'] })
  const turn = async () => { for (let i = 0; i < 10; i += 1) await Promise.resolve() }
  let finish
  const app = createAutonomous({ name: 'x' }).tool('slow', { description: 'd' }, () => new Promise((r) => { finish = r }))
  const begin = async () => {
    const answer = app.answer({ op: 'call', tool: 'slow', ...agent })
    await turn()
    t.mock.timers.tick(25)
    return (await answer).pending
  }
  const poll = (id) => app.answer({ op: 'poll', id, ...agent })
  const first = await begin()
  t.mock.timers.tick(3_600_000)
  const finishFirst = finish
  const second = await begin() // sweeps what expired
  assert.deepEqual(await poll(first), { pending: first }, 'an hour long and still running')
  finishFirst('done')
  await turn()
  t.mock.timers.tick(9 * 60_000)
  assert.deepEqual(await poll(first), { ok: 'done' })
  finish('done')
  await turn()
  t.mock.timers.tick(10 * 60_000 + 1)
  assert.equal((await poll(second)).error.type, 'unknown-pending')
})

test('calls that never end do not pile up', async () => {
  const app = createAutonomous({ name: 'x', pendingAfterMs: 0 })
    .tool('stuck', { description: 'd' }, () => new Promise(() => {}))
  const call = () => app.answer({ op: 'call', tool: 'stuck', ...agent })
  const first = (await call()).pending
  let last
  for (let i = 0; i < 10; i += 1) last = (await Promise.all(Array.from({ length: 100 }, call))).at(-1).pending
  assert.equal((await app.answer({ op: 'poll', id: first, ...agent })).error.type, 'unknown-pending')
  assert.deepEqual(await app.answer({ op: 'poll', id: last, ...agent }), { pending: last })
})

test('scopes that are not a list of names are refused, never read as a grant', async () => {
  const app = createKit()
  for (const scopes of [null, 'admin', ['read', 1], { 0: 'admin' }]) {
    assert.equal((await app.answer({ op: 'call', tool: 'kit_admin', actor: 'a', scopes })).error.type, 'bad-request')
  }
})

test('a stateless app awaits every call and has no memory to offer', async () => {
  const app = createKit({ stateless: true })
  assert.deepEqual(await app.answer({ op: 'call', tool: 'kit_slow', ...agent }), { ok: { done: true } })
  for (const op of ['poll', 'journal', 'lease', 'release']) {
    assert.equal((await app.answer({ op, id: 'x', ...agent })).error.type, 'unknown-op')
  }
})

test('removing and registering change the version a bridge watches', async () => {
  const app = createKit()
  const version = async () => (await app.answer({ op: 'ping' })).ok.version
  const before = await version()
  app.remove('kit_echo')
  assert.equal(await version(), before + 1)
  app.remove('kit_echo')
  assert.equal(await version(), before + 1)
  assert.equal((await app.answer({ op: 'call', tool: 'kit_echo', ...agent })).error.type, 'unknown-tool')
})

test('the journal keeps what the app records beside the calls', async () => {
  const app = createKit()
  app.record({ kind: 'shop/checkout', actor: 'human' })
  await app.answer({ op: 'call', tool: 'kit_add', args: { a: 1, b: 2 }, ...agent })
  const { ok } = await app.answer({ op: 'journal', ...agent })
  assert.deepEqual(ok.entries.map((e) => [e.seq, e.kind, e.actor]),
    [[1, 'shop/checkout', 'human'], [2, 'autonomous/call', 'ada']])
  assert.throws(() => app.record({}), TypeError)
})

const post = (headers, body = '{"op":"ping"}') =>
  new Request('http://app.example/autonomous', { method: 'POST', headers: { ...JSON_TYPE, ...headers }, body })

test('the endpoint serves the bridge and refuses everyone else', async () => {
  const handle = createKit().handler({ token: 's3cret' })
  const bearer = { authorization: 'Bearer s3cret' }
  const rows = [
    [post(bearer), 200],
    [post(bearer, 'not json'), 400],
    [post({}), 401],
    [post({ authorization: 'Bearer s3cres' }), 401],
    [post({ authorization: 'Bearer s3crets3cret' }), 401],
    [post({ authorization: 'Bearer ' }), 401],
    [post({ authorization: 's3cret' }), 401],
    [post({ ...bearer, origin: 'https://evil.example' }), 403],
    [post({ ...bearer, 'content-type': 'text/plain' }), 415],
    [new Request('http://app.example/autonomous', { headers: bearer }), 405],
    [post(bearer, `{"op":"${'x'.repeat(4 * 1024 * 1024)}"}`), 413],
  ]
  for (const [request, status] of rows) {
    const reply = await handle(request)
    assert.equal(reply.status, status)
    assert.equal(Object.hasOwn(await reply.json(), status === 200 ? 'ok' : 'error'), true)
  }
})

test('a blank or missing token never opens an endpoint', () => {
  const app = createKit()
  for (const token of ['', '  ', undefined, null]) {
    assert.throws(() => app.handler({ token }), TypeError)
    assert.throws(() => app.nodeHandler({ token }), TypeError)
  }
  for (const opts of [undefined, {}, { loopback: false }, { token: '', loopback: true }]) {
    assert.throws(() => app.handler(opts), TypeError)
    assert.throws(() => app.nodeHandler(opts), TypeError)
  }
})

async function serving(listener, f) {
  const server = createServer(listener)
  await new Promise((resolve) => { server.listen(0, '127.0.0.1', resolve) })
  try {
    return await f(`http://127.0.0.1:${server.address().port}/`)
  } finally {
    server.closeAllConnections()
    server.close()
  }
}

test('an endpoint asked to serves its own host without a token, and a proxied caller is not its host', async () => {
  await serving(createKit().nodeHandler({ loopback: true }), async (url) => {
    const status = async (headers) =>
      (await fetch(url, { method: 'POST', headers: { ...JSON_TYPE, ...headers }, body: '{"op":"ping"}' })).status
    assert.equal(await status({}), 200)
    assert.equal(await status({ 'x-forwarded-for': '203.0.113.9' }), 403)
    assert.equal(await status({ forwarded: 'for=203.0.113.9' }), 403)
  })
})

test('a body Express has parsed already is answered, and one too large is refused', async () => {
  const handle = createKit().nodeHandler({ token: 's3cret' })
  const headers = { ...JSON_TYPE, authorization: 'Bearer s3cret' }
  const parsed = (body) => (req, res) => { req.resume().on('end', () => { req.body = body; handle(req, res) }) }
  for (const body of [{ op: 'ping' }, '{"op":"ping"}', Buffer.from('{"op":"ping"}')]) {
    await serving(parsed(body), async (url) => {
      const reply = await fetch(url, { method: 'POST', headers, body: '{}' })
      assert.equal((await reply.json()).ok.pong, true)
    })
  }
  for (const [body, type] of [[[1], 'bad-request'], [null, 'bad-request'], [7, 'bad-request'], [{}, 'unknown-op']]) {
    await serving(parsed(body), async (url) => {
      const reply = await fetch(url, { method: 'POST', headers, body: '{"op":"ping"}' })
      assert.equal((await reply.json()).error.type, type, JSON.stringify(body))
    })
  }
  const untouched = (req, res) => { req.body = {}; handle(req, res) } // Express 4, no parser matched
  await serving(untouched, async (url) => {
    const reply = await fetch(url, { method: 'POST', headers, body: '{"op":"ping"}' })
    assert.equal((await reply.json()).ok.pong, true)
  })
  await serving(handle, async (url) => {
    const reply = await fetch(url, { method: 'POST', headers, body: 'x'.repeat(4 * 1024 * 1024 + 1) })
    assert.equal(reply.status, 413)
  })
})

test('a peer that goes away in the middle of its body is not an unhandled rejection', async () => {
  const unhandled = []
  const note = (e) => unhandled.push(e)
  process.on('unhandledRejection', note)
  try {
    const app = createKit()
    let settled
    const handle = app.nodeHandler({ loopback: true })
    await serving((req, res) => { settled = handle(req, res) }, async (url) => {
      const req = httpRequest(url, { method: 'POST', headers: { ...JSON_TYPE, 'content-length': 100 } })
      req.on('error', () => {})
      req.write('{"op":')
      await soon(50)
      req.destroy()
      await soon(50)
      await settled
      const reply = await fetch(url, { method: 'POST', headers: JSON_TYPE, body: '{"op":"ping"}' })
      assert.equal((await reply.json()).ok.pong, true, 'and the endpoint lives on')
    })
    const broken = new ReadableStream({ pull(c) { c.error(new Error('gone')) } })
    const reply = await app.handler({ token: 't' })(new Request('http://x/', {
      method: 'POST', headers: { ...JSON_TYPE, authorization: 'Bearer t' }, body: broken, duplex: 'half',
    }))
    assert.equal(reply.status, 400)
    await soon()
    assert.deepEqual(unhandled, [])
  } finally {
    process.off('unhandledRejection', note)
  }
})

/** A socket the test plays the bridge on. */
class FakeSocket {
  static all = []
  constructor(url) { this.url = url; this.sent = []; this.readyState = 1; FakeSocket.all.push(this) }
  send(text) { this.sent.push(JSON.parse(text)) }
  close(code) { this.readyState = 3; this.onclose?.({ code, reason: '' }) }
  hear(frame) { this.onmessage({ data: typeof frame === 'string' ? frame : JSON.stringify(frame) }) }
}
const soon = (ms = 5) => new Promise((resolve) => { setTimeout(resolve, ms) })

test('a connection says hello, answers requests and dials again under its id', async () => {
  FakeSocket.all = []
  const seen = []
  const link = createKit().connect({
    url: 'ws://bridge/', token: 'aut_x', label: 'tab', WebSocket: FakeSocket,
    backoff: { baseMs: 1, maxMs: 2 }, onStatus: (s) => { seen.push(s); throw new Error('observer') },
  })
  const [first] = FakeSocket.all
  first.onopen()
  assert.deepEqual(first.sent[0], {
    'ws/type': 'hello', protocol: 1, token: 'aut_x', 'runtime/id': link.runtimeId, 'runtime/kind': 'js', 'runtime/label': 'tab',
  })
  first.hear({ 'ws/type': 'welcome', target: 'shop', 'runtime/id': link.runtimeId })
  first.hear('not json')
  first.hear({ 'ws/type': 'from-the-future' })
  first.hear({ 'ws/type': 'request', id: 7, request: { op: 'ping' } })
  await soon()
  assert.equal(first.sent.length, 2)
  assert.deepEqual([first.sent[1].id, first.sent[1].answer.ok.pong], [7, true])
  first.close(1006)
  await soon(20)
  const second = FakeSocket.all[1]
  second.onopen()
  assert.equal(second.sent[0]['runtime/id'], link.runtimeId)
  link.stop()
  await soon(20)
  assert.equal(FakeSocket.all.length, 2)
  assert.deepEqual(seen, ['connecting', 'open', 'reconnecting', 'connecting', 'stopped'])
})

test('an answer no frame can hold is refused, and a socket that went away harms nothing', async () => {
  FakeSocket.all = []
  const app = createAutonomous({ name: 'x' }).tool('big', { description: 'd', readOnly: true }, () => 'x'.repeat(5e6))
  const link = app.connect({ url: 'ws://b/', token: 't', WebSocket: FakeSocket })
  const [ws] = FakeSocket.all
  ws.onopen()
  ws.hear({ 'ws/type': 'request', id: 1, request: { op: 'call', tool: 'big' } })
  await soon()
  assert.equal(ws.sent[1].id, 1)
  assert.equal(ws.sent[1].answer.error.type, 'tool-threw')
  ws.send = () => { throw new Error('closed') }
  ws.hear({ 'ws/type': 'request', id: 2, request: { op: 'ping' } })
  await soon() // node fails the test on an unhandled rejection
  link.stop()
})

test('a refusal dialing again would only repeat ends the connection', async () => {
  for (const [type, dials] of [['auth/unauthorized', 1], ['ws/unsupported-protocol', 1], ['ws/replaced', 1], ['ws/hello-timeout', 2]]) {
    FakeSocket.all = []
    const link = createKit().connect({ url: 'ws://b/', token: 't', WebSocket: FakeSocket, backoff: { baseMs: 1, maxMs: 1 } })
    FakeSocket.all[0].onopen()
    FakeSocket.all[0].hear({ 'ws/type': 'refused', error: { type, message: 'no' } })
    FakeSocket.all[0].close(4401)
    await soon(20)
    assert.equal(FakeSocket.all.length, dials, type)
    link.stop()
  }
})

test('a refusal is enough to dial again, whether a close follows or not', async () => {
  FakeSocket.all = []
  class Hanging extends FakeSocket {
    close() { this.readyState = 2 } // the other side never ends the connection
  }
  const seen = []
  const link = createKit().connect({
    url: 'ws://b/', token: 't', WebSocket: Hanging, backoff: { baseMs: 1, maxMs: 1 }, onStatus: (s, info) => seen.push([s, info.reason]),
  })
  const [first] = FakeSocket.all
  first.onopen()
  first.hear({ 'ws/type': 'refused', error: { type: 'ws/bad-frame', message: 'not a frame' } })
  await soon(20)
  assert.equal(FakeSocket.all.length, 2)
  assert.deepEqual(seen[1], ['reconnecting', 'not a frame'])
  first.onclose({ code: 4400, reason: 'late' }) // of a socket nobody uses any more
  await soon(20)
  assert.equal(FakeSocket.all.length, 2)
  link.stop()
  FakeSocket.all[1].hear({ 'ws/type': 'refused', error: { type: 'ws/bad-frame', message: 'too late' } })
  await soon(20)
  assert.equal(FakeSocket.all.length, 2, 'stopped is stopped')
})

test('stop is the last word, whichever status it is called from', async () => {
  const bridge = {
    refuses: (ws) => ws.hear({ 'ws/type': 'refused', error: { type: 'ws/bad-frame', message: 'no' } }),
    closes: (ws) => ws.close(1006),
    welcomes: (ws) => ws.hear({ 'ws/type': 'welcome', target: 'shop' }),
    'ends it': (ws) => ws.hear({ 'ws/type': 'refused', error: { type: 'auth/unauthorized', message: 'no' } }),
  }
  const rows = [
    ['connecting', 2, 'closes', 1],
    ['reconnecting', 1, 'refuses', 1],
    ['reconnecting', 1, 'closes', 1],
    ['open', 1, 'welcomes', 1],
    ['refused', 1, 'ends it', 1],
  ]
  for (const [status, nth, does, dials] of rows) {
    FakeSocket.all = []
    const seen = []
    const onStatus = (s) => {
      seen.push(s)
      if (s === status && seen.filter((x) => x === s).length === nth) link.stop()
    }
    const link = createKit().connect({ url: 'ws://b/', token: 't', WebSocket: FakeSocket, backoff: { baseMs: 1, maxMs: 1 }, onStatus })
    bridge[does](FakeSocket.all[0])
    await soon(20)
    const what = `${status} ${nth}, the bridge ${does}`
    assert.equal(FakeSocket.all.length, dials, what)
    assert.deepEqual([seen.at(-1), seen.filter((s) => s === 'stopped').length, link.status], ['stopped', 1, 'stopped'], what)
    assert.ok(FakeSocket.all.every((ws) => ws.readyState !== 1), `${what}: no socket is left open`)
    link.stop()
    bridge.welcomes(FakeSocket.all[0]) // what was on its way when the socket closed
    await soon()
    assert.deepEqual([seen.at(-1), seen.filter((s) => s === 'stopped').length], ['stopped', 1], `${what}: nothing follows`)
  }
})

const sleep = (ms) => new Promise((resolve) => { setTimeout(resolve, ms) })
/** `x`, whose property `k` cannot be read. */
const trapped = (x, k) => Object.defineProperty(x, k, { get() { throw new Error('trap') } })
const circular = () => { const c = {}; c.self = c; return c }
const nested = (depth) => JSON.parse('['.repeat(depth) + ']'.repeat(depth))

test('whatever a tool throws, and whenever, its caller gets an answer', async () => {
  const thrown = {
    circular: [() => refuse('shop/down', 'try later', circular()), { type: 'shop/down', message: 'try later' }],
    bigint: [() => refuse('shop/down', 'try later', { id: 10n }), { type: 'shop/down', message: 'try later' }],
    textless: [() => Object.create(null), { type: 'tool-threw', message: 'it failed, and its error has no text' }],
    'a type without text': [() => refuse(Object.create(null), 'm'), { type: 'tool-threw', message: 'm' }],
    'a type that throws': [() => trapped(refuse('a/b', 'm'), 'type'), { type: 'tool-threw', message: 'm' }],
    'a message that throws': [() => trapped(refuse('a/b', 'm'), 'message'),
      { type: 'a/b', message: 'it failed, and its error has no text' }],
    'data that throws': [() => trapped(refuse('a/b', 'm'), 'data'), { type: 'a/b', message: 'm' }],
    'a proxy that throws': [() => new Proxy({}, { getPrototypeOf() { throw new Error('trap') } }),
      { type: 'tool-threw', message: 'it failed, and its error has no text' }],
  }
  for (const [name, [make, error]] of Object.entries(thrown)) {
    for (const ms of [0, 30]) { // answered at once, and after the call went pending
      const app = createAutonomous({ name: 'x', pendingAfterMs: 5 })
        .tool('t', { description: 'd' }, async () => { if (ms) await sleep(ms); throw make() })
      let answer = await app.answer({ op: 'call', tool: 't', ...agent })
      while (answer.pending) { await sleep(10); answer = await app.answer({ op: 'poll', id: answer.pending, ...agent }) }
      assert.deepEqual(answer, { error }, `${name} after ${ms} ms`)
    }
  }
})

test('an op or an answer nested too deep is refused, and the server lives on', async () => {
  const deep = `{"op":${'['.repeat(5000)}${']'.repeat(5000)}}`
  const app = createAutonomous({ name: 'x' }).tool('t', { description: 'd' }, () => nested(20000))
  assert.equal((await app.answer(JSON.parse(deep))).error.type, 'unknown-op')
  assert.equal((await app.answer({ op: 'call', tool: 't', ...agent })).error.type, 'tool-threw')
  const server = createServer(app.nodeHandler({ loopback: true }))
  await new Promise((resolve) => { server.listen(0, '127.0.0.1', resolve) })
  const url = `http://127.0.0.1:${server.address().port}`
  const post = async (body) => (await fetch(url, { method: 'POST', headers: JSON_TYPE, body })).json()
  assert.equal((await post(deep)).error.type, 'unknown-op')
  assert.equal((await post('{"op":"ping"}')).ok.pong, true)
  server.closeAllConnections()
  server.close()
})

test('a body already set to text is read as it is', async () => {
  const handle = createAutonomous({ name: 'x' }).tool('t', { description: 'd' }, ({ s }) => s).nodeHandler({ loopback: true })
  const server = createServer((req, res) => { req.setEncoding('utf8'); return handle(req, res) })
  await new Promise((resolve) => { server.listen(0, '127.0.0.1', resolve) })
  const reply = await fetch(`http://127.0.0.1:${server.address().port}`, {
    method: 'POST', headers: JSON_TYPE, body: JSON.stringify({ op: 'call', tool: 't', args: { s: 'é☀' }, ...agent }),
  })
  assert.deepEqual(await reply.json(), { ok: 'é☀' })
  server.closeAllConnections()
  server.close()
})

const ROOM = JSON.parse(readFileSync(new URL('../../../test/golden/domain/pending-room.json', import.meta.url), 'utf8'))
const byEach = ({ by, callers }) => (callers ? Array.from({ length: callers }, (_, i) => `${by}-${i}`) : [by])

/** The ids of the calls of one row, by actor, in the order they were made. */
async function startCalls(app, calls, finish) {
  const ids = {}
  for (const group of calls) {
    const actors = byEach(group).flatMap((actor) => Array(group.n).fill(actor))
    const tool = group.end ? 'ends' : 'runs'
    const answers = await Promise.all(actors.map((actor) => app.answer({ op: 'call', tool, actor })))
    answers.forEach(({ pending }, i) => { (ids[actors[i]] ??= []).push(pending) })
    finish.splice(0).forEach((f) => f())
    await sleep(1)
  }
  return ids
}

for (const { says, calls, lost } of ROOM.rows) {
  test(`a full store: ${says}`, async () => {
    const finish = []
    const app = createAutonomous({ name: 'x', pendingAfterMs: 0 })
      .tool('ends', { description: 'd', readOnly: true }, () => new Promise((resolve) => { finish.push(resolve) }))
      .tool('runs', { description: 'd', readOnly: true }, () => new Promise(() => {}))
    const gone = {}
    for (const [actor, ids] of Object.entries(await startCalls(app, calls, finish))) {
      for (const [i, id] of ids.entries()) {
        const { error } = await app.answer({ op: 'poll', id, actor })
        if (error) {
          assert.match(error.message, /dropped to make room/);
          (gone[actor] ??= []).push(i)
        }
      }
    }
    assert.deepEqual(gone, Object.fromEntries(Object.entries(lost)
      .map(([actor, [from, to]]) => [actor, Array.from({ length: to - from }, (_, i) => from + i)])))
  })
}

test('a frame is measured in the bytes the socket counts', async () => {
  const sent = []
  class Socket {
    constructor() { this.readyState = 1; Socket.last = this }
    send(text) { sent.push(text) }
    close() {}
  }
  const link = createAutonomous({ name: 'x' })
    .tool('t', { description: 'd', readOnly: true }, () => '☀'.repeat(1_450_000)) // 1.45 M characters, 4.35 MB
    .connect({ url: 'ws://x.example', token: 't', WebSocket: Socket })
  Socket.last.onmessage({ data: JSON.stringify({ 'ws/type': 'request', id: 7, request: { op: 'call', tool: 't' } }) })
  while (!sent.length) await sleep(5)
  const frame = JSON.parse(sent[0])
  assert.deepEqual([frame.id, frame['ws/type'], frame.answer.error?.type], [7, 'response', 'tool-threw'])
  assert.match(frame.answer.error.message, /has 43500\d\d bytes/)
  link.stop()
})

test('an answer nested deeper than a frame may be is refused before it is sent', async () => {
  FakeSocket.all = []
  const app = createAutonomous({ name: 'x' })
    .tool('deep', { description: 'd', readOnly: true }, ({ n }) => nested(n))
    .tool('keyed', { description: 'd', readOnly: true }, () => ({ a: [{ b: nested(124) }] }))
  const link = app.connect({ url: 'ws://b/', token: 't', WebSocket: FakeSocket })
  const [ws] = FakeSocket.all
  const answerTo = async (tool, args) => {
    ws.hear({ 'ws/type': 'request', id: 1, request: { op: 'call', tool, args } })
    await soon()
    return ws.sent.at(-1).answer
  }
  assert.deepEqual(await answerTo('deep', { n: 126 }), { ok: nested(126) }) // the frame and the answer are two more
  for (const [tool, args] of [['deep', { n: 127 }], ['deep', { n: 1000 }], ['keyed', {}]]) {
    const { error } = await answerTo(tool, args)
    assert.equal(error?.type, 'tool-threw')
    assert.match(error.message, /more than 128 deep/)
  }
  link.stop()
})

test('a runtimeId the bridge would not take is refused here, not renamed at every dial', () => {
  const app = createAutonomous({ name: 'x' })
  assert.throws(() => app.connect({ url: 'ws://x.example', token: 't', runtimeId: 'tab:1', WebSocket: class {} }), /runtimeId/)
})
