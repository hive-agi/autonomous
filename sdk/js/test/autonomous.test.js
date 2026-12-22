import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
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

test('a recursive schema is checked to the bottom', () => {
  const check = validator({ type: 'object', properties: { next: { $ref: '#' }, n: { type: 'integer' } } })
  assert.equal(check({ n: 1, next: { n: 2, next: {} } }), null)
  assert.deepEqual(Object.keys(check({ next: { next: { n: 'x' } } })), ['next.next.n'])
})

test('a schema that asserts what the validator cannot check is refused, not ignored', () => {
  for (const s of [{ if: {} }, { type: 'text' }, { $ref: 'https://x.example/s' }, { $ref: '#/$defs/none' },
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
  assert.throws(() => app.handler(), TypeError)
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

test('without a token node serves this host only, and a proxied caller is not this host', async () => {
  await serving(createKit().nodeHandler(), async (url) => {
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
  const parsed = (body) => (req, res) => { req.body = body; req.resume(); handle(req, res) }
  for (const body of [{ op: 'ping' }, '{"op":"ping"}', Buffer.from('{"op":"ping"}')]) {
    await serving(parsed(body), async (url) => {
      const reply = await fetch(url, { method: 'POST', headers, body: '{}' })
      assert.equal((await reply.json()).ok.pong, true)
    })
  }
  await serving(handle, async (url) => {
    const reply = await fetch(url, { method: 'POST', headers, body: 'x'.repeat(4 * 1024 * 1024 + 1) })
    assert.equal(reply.status, 413)
  })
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
