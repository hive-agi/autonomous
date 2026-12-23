// The autonomous protocol for JavaScript: let agents operate this app through
// the tools it declares, and nothing else. One file, no dependencies, for
// browsers, Node 20+, Deno, Bun and workers. Specification: doc/protocol.md.
//
//   import { createAutonomous, refuse } from './autonomous.js'
//
//   const app = createAutonomous({ name: 'shop' })
//     .tool('cart_add', {
//       description: 'Put a product in the cart',
//       input: { type: 'object', properties: { sku: { type: 'string' } }, required: ['sku'] },
//     }, ({ sku }, { actor }) => cart.add(sku, actor))
//     .resource('shop://cart', { description: 'The cart' }, () => cart.items())
//
//   app.connect({ url: 'wss://bridge.example/autonomous/ws', token })   // dial a bridge
//   app.handler({ token })                                              // or serve (Request) => Response
//   app.nodeHandler({ token })                                          // or serve (req, res)

export const PROTOCOL = 1

const DEFAULT_LEASE_MS = 60_000
const MAX_LEASE_MS = 300_000
const PENDING_TTL_MS = 10 * 60_000 // counted from the end of the call
const MAX_PENDING = 1000
const JOURNAL_CAP = 500
const MAX_BODY_BYTES = 4 * 1024 * 1024
const MAX_FRAME_CHARS = 4 * 1024 * 1024 // a bridge closes the socket on a longer one

const own = (o, k) => Object.prototype.hasOwnProperty.call(o, k)
const isObject = (x) => x !== null && typeof x === 'object' && !Array.isArray(x)

// ---------------------------------------------------------------------------
// Answers
// ---------------------------------------------------------------------------

/** A reason of the app's own not to do what was asked. Throw it or return it. */
export class Refusal extends Error {
  constructor(type, message, data) {
    super(message)
    this.name = 'Refusal'
    this.type = type
    this.data = data
  }
}

/** A Refusal of `type` whose `message` tells the agent what to change. */
export const refuse = (type, message, data) => new Refusal(type, message, data)

const refusal = (type, message, data) => ({
  error: data === undefined ? { type, message } : { type, message, data },
})

/** `value` as the JSON data it becomes on the wire; undefined is null. */
function plain(value) {
  const text = JSON.stringify(value)
  return text === undefined ? null : JSON.parse(text)
}

function answerOfError(e) {
  if (e instanceof Refusal) return refusal(e.type, e.message, e.data === undefined ? undefined : plain(e.data))
  return refusal('tool-threw', e instanceof Error ? e.message : String(e))
}

/** The Answer a handler's result or error becomes. */
function answerOfValue(value) {
  try {
    return value instanceof Refusal ? answerOfError(value) : { ok: plain(value) }
  } catch (e) {
    return answerOfError(e)
  }
}

const outcomeOf = (a) => (own(a, 'ok') ? 'ok' : own(a, 'pending') ? 'pending' : a.error.type)

// ---------------------------------------------------------------------------
// JSON Schema: the assertions tool inputs use. A schema that asserts
// something this does not check is refused when the tool is declared, never
// ignored; pass `validate` to bring a full validator.
// ---------------------------------------------------------------------------

const ANNOTATIONS = new Set(['$schema', '$id', '$comment', '$defs', 'definitions', 'title', 'description',
  'default', 'examples', 'format', 'deprecated', 'readOnly', 'writeOnly', 'contentEncoding', 'contentMediaType'])

const TYPES = {
  string: (v) => typeof v === 'string',
  number: (v) => typeof v === 'number' && Number.isFinite(v),
  integer: (v) => Number.isInteger(v),
  boolean: (v) => typeof v === 'boolean',
  object: isObject,
  array: Array.isArray,
  null: (v) => v === null,
}

function same(a, b) {
  if (a === b) return true
  if (Array.isArray(a)) return Array.isArray(b) && a.length === b.length && a.every((x, i) => same(x, b[i]))
  if (!isObject(a) || !isObject(b)) return false
  const keys = Object.keys(a)
  return keys.length === Object.keys(b).length && keys.every((k) => own(b, k) && same(a[k], b[k]))
}

/** Exact for integers; 0.3 is a multiple of 0.1 although its double is not. */
function isMultiple(v, n) {
  if (Number.isInteger(v) && Number.isInteger(n)) return v % n === 0
  const q = v / n
  return Math.abs(q - Math.round(q)) <= 4 * Number.EPSILON * Math.max(1, Math.abs(q))
}

const length = (s) => [...s].length
const at = (path, k) => (path === '' ? String(k) : `${path}.${k}`)
const when = (applies, holds, message) => (v, path, report) => {
  if (applies(v) && !holds(v)) report(path, message)
}

const passes = (check, v) => {
  let ok = true
  check(v, '', () => { ok = false })
  return ok
}

const ASSERTIONS = {
  type(t) {
    const names = [].concat(t)
    for (const n of names) if (!own(TYPES, n)) throw new TypeError(`unknown JSON Schema type ${JSON.stringify(n)}`)
    return when(() => true, (v) => names.some((n) => TYPES[n](v)), `should be ${names.join(' or ')}`)
  },
  enum: (values) => when(() => true, (v) => values.some((x) => same(x, v)), `should be one of ${JSON.stringify(values)}`),
  const: (value) => when(() => true, (v) => same(value, v), `should be ${JSON.stringify(value)}`),
  minLength: (n) => when(TYPES.string, (v) => length(v) >= n, `should have at least ${n} characters`),
  maxLength: (n) => when(TYPES.string, (v) => length(v) <= n, `should have at most ${n} characters`),
  pattern: (p) => {
    const re = new RegExp(p, 'u')
    return when(TYPES.string, (v) => re.test(v), `should match ${p}`)
  },
  minimum: (n) => when(TYPES.number, (v) => v >= n, `should be at least ${n}`),
  maximum: (n) => when(TYPES.number, (v) => v <= n, `should be at most ${n}`),
  exclusiveMinimum: (n) => when(TYPES.number, (v) => v > n, `should be more than ${n}`),
  exclusiveMaximum: (n) => when(TYPES.number, (v) => v < n, `should be less than ${n}`),
  multipleOf(n) {
    if (!(n > 0)) throw new TypeError(`multipleOf must be more than 0: ${n}`)
    return when(TYPES.number, (v) => isMultiple(v, n), `should be a multiple of ${n}`)
  },
  minItems: (n) => when(TYPES.array, (v) => v.length >= n, `should have at least ${n} items`),
  maxItems: (n) => when(TYPES.array, (v) => v.length <= n, `should have at most ${n} items`),
  uniqueItems: (on) => when(TYPES.array, (v) => !on || v.every((x, i) => !v.slice(0, i).some((y) => same(x, y))),
    'should have no duplicates'),
  minProperties: (n) => when(isObject, (v) => Object.keys(v).length >= n, `should have at least ${n} properties`),
  maxProperties: (n) => when(isObject, (v) => Object.keys(v).length <= n, `should have at most ${n} properties`),
  required: (keys) => (v, path, report) => {
    if (isObject(v)) for (const k of keys) if (!own(v, k)) report(at(path, k), 'missing required key')
  },
  properties(props, _schema, compile) {
    const checks = Object.entries(props).map(([k, s]) => [k, compile(s)])
    return (v, path, report) => {
      if (isObject(v)) for (const [k, check] of checks) if (own(v, k)) check(v[k], at(path, k), report)
    }
  },
  additionalProperties(s, schema, compile) {
    if (schema.patternProperties) throw new TypeError('unsupported JSON Schema keyword patternProperties')
    const known = schema.properties ?? {}
    const check = compile(s)
    return (v, path, report) => {
      if (isObject(v)) for (const k of Object.keys(v)) if (!own(known, k)) check(v[k], at(path, k), report)
    }
  },
  items(s, _schema, compile) {
    const check = compile(s)
    return (v, path, report) => {
      if (Array.isArray(v)) v.forEach((x, i) => check(x, at(path, i), report))
    }
  },
  allOf(schemas, _schema, compile) {
    const checks = schemas.map(compile)
    return (v, path, report) => checks.forEach((check) => check(v, path, report))
  },
  anyOf(schemas, _schema, compile) {
    const checks = schemas.map(compile)
    return when(() => true, (v) => checks.some((c) => passes(c, v)), 'should match one of the allowed shapes')
  },
  oneOf(schemas, _schema, compile) {
    const checks = schemas.map(compile)
    return when(() => true, (v) => checks.filter((c) => passes(c, v)).length === 1,
      'should match exactly one of the allowed shapes')
  },
  not(s, _schema, compile) {
    const check = compile(s)
    return when(() => true, (v) => !passes(check, v), 'should not match this shape')
  },
  $ref(ref, _schema, _compile, root, refs) {
    if (!refs.has(ref)) {
      if (ref !== '#' && !ref.startsWith('#/')) throw new TypeError(`unsupported JSON Schema $ref ${ref}`)
      const target = ref.split('/').slice(1)
        .map((k) => decodeURIComponent(k).replaceAll('~1', '/').replaceAll('~0', '~'))
        .reduce((s, k) => (isObject(s) || Array.isArray(s)) && own(s, k) ? s[k] : undefined, root)
      if (target === undefined) throw new TypeError(`JSON Schema $ref ${ref} names nothing`)
      refs.set(ref, null) // a recursive schema finds this entry and waits for it
      refs.set(ref, compileSchema(target, root, refs))
    }
    return (v, path, report) => refs.get(ref)(v, path, report)
  },
}

function compileSchema(schema, root = schema, refs = new Map()) {
  if (schema === true) return () => {}
  if (schema === false) return (_v, path, report) => report(path, 'is not allowed')
  if (!isObject(schema)) throw new TypeError('a JSON Schema is an object or a boolean')
  const checks = []
  for (const [k, operand] of Object.entries(schema)) {
    if (own(ASSERTIONS, k)) checks.push(ASSERTIONS[k](operand, schema, (s) => compileSchema(s, root, refs), root, refs))
    else if (!ANNOTATIONS.has(k)) {
      throw new TypeError(`unsupported JSON Schema keyword ${k}: pass a validate function that checks it`)
    }
  }
  return (v, path, report) => checks.forEach((check) => check(v, path, report))
}

/** (value) => null, or {path: [messages]} saying what does not match `schema`. */
export function validator(schema) {
  const check = compileSchema(schema)
  return (value) => {
    const problems = new Map()
    check(value, '', (path, message) => problems.set(path, [...(problems.get(path) ?? []), message]))
    return problems.size ? Object.fromEntries(problems) : null
  }
}

// ---------------------------------------------------------------------------
// The runtime
// ---------------------------------------------------------------------------

const VALID_NAME = /^[A-Za-z0-9_-]{1,64}$/

const allowed = (required, granted) => granted.includes('admin') || required.every((s) => granted.includes(s))

const isStrings = (x) => Array.isArray(x) && x.every((s) => typeof s === 'string')
const optional = (holds) => (x) => x === undefined || x === null || holds(x)

const FIELDS = {
  actor: optional(TYPES.string),
  session: optional(TYPES.string),
  scopes: (x) => x === undefined || isStrings(x),
}

const OP_FIELDS = {
  call: { tool: TYPES.string, args: optional(isObject), caller: optional(isObject) },
  read: { uri: TYPES.string },
  poll: { id: TYPES.string },
  journal: { since: optional(TYPES.integer), limit: optional(TYPES.integer) },
  lease: { 'ttl-ms': optional((x) => TYPES.integer(x) && x >= 1) },
}

function badFields(request) {
  const fields = { ...FIELDS, ...OP_FIELDS[request.op] }
  const bad = Object.keys(fields).filter((k) => !fields[k](own(request, k) ? request[k] : undefined))
  return bad.length ? Object.fromEntries(bad.map((k) => [k, ['is missing or of the wrong type']])) : null
}

/**
 * The app as agents see it.
 *
 * options: name, description, version; `pendingAfterMs` (default 25), how long
 * a call may run before it is answered as pending and collected later;
 * `stateless: true` for an app whose requests share no memory (serverless):
 * every call is awaited, and there is no journal and no lease.
 */
export function createAutonomous(options) {
  const { pendingAfterMs = 25, stateless = false, ...info } = options ?? {}
  if (typeof info.name !== 'string' || info.name === '') throw new TypeError('createAutonomous needs a name')

  const epoch = Date.now()
  const tools = new Map()
  const resources = new Map()
  const pending = new Map()
  let version = 0
  let entries = []
  let seq = 0
  let lease = null
  let calls = 0

  const record = (entry) => {
    if (stateless) return
    seq += 1
    entries.push({ ...entry, seq, at: Date.now() })
    if (entries.length > JOURNAL_CAP) entries = entries.slice(-JOURNAL_CAP)
  }

  const holder = () => (lease && lease.until > Date.now() ? lease : null)

  const leased = (l) => refusal('leased',
    `runtime is leased by ${JSON.stringify(l.actor)}; writes by other actors are refused until the lease ends`,
    { actor: l.actor, until: l.until })

  const forbidden = (what, required, grant) =>
    refusal('forbidden', `${what} requires scopes ${JSON.stringify(required)}`, { granted: grant.scopes })

  /** The names in `declared` that `grant` may see: a refusal must not tell the others. */
  const known = (declared, grant) =>
    [...declared].filter(([, d]) => allowed(d.scopes, grant.scopes)).map(([name]) => name).sort()

  /** Nobody came for the answer in time. A call still running never expires. */
  const expired = (cell) => cell.answer !== null && cell.at < Date.now() - PENDING_TTL_MS

  function park(running, grant) {
    const id = `p${epoch.toString(36)}-${calls += 1}`
    const cell = { actor: grant.actor, session: grant.session, at: null, answer: null }
    for (const [k, c] of pending) if (expired(c)) pending.delete(k)
    if (pending.size >= MAX_PENDING) pending.delete(pending.keys().next().value) // the oldest
    pending.set(id, cell)
    running.then((a) => {
      cell.answer = a
      cell.at = Date.now()
      record({ kind: 'autonomous/settled', pending: id, outcome: outcomeOf(a) })
    })
    return { pending: id }
  }

  /** The Answer of `running`, or a pending one when it takes too long. */
  async function settle(running, grant) {
    if (stateless) return running
    let timer
    const late = new Promise((resolve) => { timer = setTimeout(resolve, pendingAfterMs, null) })
    const answer = await Promise.race([running, late])
    clearTimeout(timer)
    return answer ?? park(running, grant)
  }

  function refusedCall(tool, name, args, grant) {
    if (!tool) return refusal('unknown-tool', `no tool named ${name}`, { known: known(tools, grant) })
    if (!allowed(tool.scopes, grant.scopes)) return forbidden(name, tool.scopes, grant)
    const held = holder()
    if (held && held.actor !== grant.actor && !tool.readOnly) return leased(held)
    const problems = tool.validate(args)
    return problems ? refusal('invalid-args', `arguments do not match ${name}'s input schema`, plain(problems)) : null
  }

  async function call(request, grant) {
    const started = Date.now()
    const args = request.args ?? {}
    const tool = tools.get(request.tool)
    const run = async () => tool.handler(args, { ...grant, caller: request.caller ?? undefined })
    const answer = refusedCall(tool, request.tool, args, grant)
      ?? await settle(run().then(answerOfValue, answerOfError), grant)
    record({
      kind: 'autonomous/call', actor: grant.actor, tool: request.tool, outcome: outcomeOf(answer),
      ms: Date.now() - started, ...(own(answer, 'pending') ? { pending: answer.pending } : {}),
    })
    return answer
  }

  const ops = {
    ping: () => ({ ok: { pong: true, protocol: PROTOCOL, version } }),

    manifest: (_request, grant) => ({
      ok: {
        protocol: PROTOCOL,
        version,
        app: info,
        tools: [...tools.values()].filter((t) => allowed(t.scopes, grant.scopes)).map((t) => t.described),
        resources: [...resources.values()].filter((r) => allowed(r.scopes, grant.scopes)).map((r) => r.described),
      },
    }),

    call,

    async read(request, grant) {
      const r = resources.get(request.uri)
      if (!r) return refusal('unknown-resource', `no resource ${request.uri}`, { known: known(resources, grant) })
      if (!allowed(r.scopes, grant.scopes)) return forbidden(request.uri, r.scopes, grant)
      const answer = await (async () => r.read(grant))().then(answerOfValue, answerOfError)
      return own(answer, 'ok') ? { ok: { uri: r.described.uri, mime: r.described.mime, value: answer.ok } } : answer
    },
  }

  if (!stateless) {
    Object.assign(ops, {
      poll(request, grant) {
        const cell = pending.get(request.id)
        if (!cell || expired(cell)) {
          return refusal('unknown-pending', `no pending result ${request.id} (expired or already collected)`)
        }
        const owns = cell.actor === 'anonymous'
          ? cell.session === grant.session && grant.actor === 'anonymous'
          : cell.actor === grant.actor
        if (!owns) return refusal('not-owner', `pending result ${request.id} was started by another caller`)
        if (!cell.answer) return { pending: request.id }
        pending.delete(request.id)
        return cell.answer
      },

      journal(request, grant) {
        if (!allowed(['read'], grant.scopes)) return forbidden('journal', ['read'], grant)
        const since = request.since ?? 0
        const newer = entries.filter((e) => e.seq > since).slice(0, Math.max(0, request.limit ?? 100))
        return { ok: { seq, epoch, entries: newer } }
      },

      lease(request, grant) {
        if (!allowed(['write'], grant.scopes)) return forbidden('lease', ['write'], grant)
        const held = holder()
        const answer = held && held.actor !== grant.actor
          ? leased(held)
          : { ok: { ...(lease = { actor: grant.actor, until: Date.now() + Math.min(request['ttl-ms'] ?? DEFAULT_LEASE_MS, MAX_LEASE_MS) }) } }
        record({ kind: 'autonomous/lease', actor: grant.actor, outcome: outcomeOf(answer) })
        return answer
      },

      release(_request, grant) {
        if (lease && lease.actor === grant.actor) lease = null
        record({ kind: 'autonomous/release', actor: grant.actor })
        return { ok: { released: true } }
      },
    })
  }

  const app = {
    /**
     * Let agents call `handler(args, {actor, scopes, session, caller})`.
     * spec: description, input (a JSON Schema object), readOnly, scopes
     * (default: read when readOnly, else write), title, output, annotations,
     * validate ((args) => null or problems) in place of the built-in check.
     */
    tool(name, spec, handler) {
      if (!VALID_NAME.test(name)) throw new TypeError(`a tool name is 1 to 64 of [A-Za-z0-9_-]: ${name}`)
      if (!spec?.description) throw new TypeError(`tool ${name} needs a description: it is all an agent knows of it`)
      if (typeof handler !== 'function') throw new TypeError(`tool ${name} needs a handler`)
      const annotations = { readOnlyHint: spec.readOnly === true, ...spec.annotations }
      const readOnly = annotations.readOnlyHint === true // what agents are told is what a lease goes by
      const scopes = spec.scopes ?? [readOnly ? 'read' : 'write']
      if (!isStrings(scopes)) throw new TypeError(`the scopes of tool ${name} are an array of strings`)
      const input = { type: 'object', properties: {}, ...spec.input }
      if (input.type !== 'object') throw new TypeError(`the input of tool ${name} is a JSON Schema of type object`)
      tools.set(name, {
        readOnly,
        scopes,
        handler,
        validate: spec.validate ?? validator(input),
        described: plain({
          name,
          title: spec.title ?? name,
          description: spec.description,
          'input-schema': input,
          'output-schema': spec.output,
          annotations,
          scopes,
        }),
      })
      version += 1
      return app
    },

    /** Let agents read `read({actor, scopes, session})` as resource `uri`. */
    resource(uri, spec, read) {
      if (typeof uri !== 'string' || uri === '') throw new TypeError('a resource needs a uri')
      if (typeof read !== 'function') throw new TypeError(`resource ${uri} needs a read function`)
      const { name = uri, description = '', mime = 'application/json', scopes = ['read'] } = spec ?? {}
      if (!isStrings(scopes)) throw new TypeError(`the scopes of resource ${uri} are an array of strings`)
      resources.set(uri, { scopes, read, described: { uri, name, description, mime } })
      version += 1
      return app
    },

    /** Take back tool or resource `id`, e.g. when its component unmounts. */
    remove(id) {
      if (tools.delete(id) || resources.delete(id)) version += 1
      return app
    },

    /** Journal what the app or a human did: record({kind: 'shop/checkout', actor}). */
    record(entry) {
      if (typeof entry?.kind !== 'string') throw new TypeError('a journal entry needs a kind')
      record(plain(entry))
      return app
    },

    /** The Answer to one Request, both plain data. Never rejects. */
    async answer(request) {
      if (!isObject(request)) return refusal('bad-request', 'a request is a JSON object')
      if (!own(request, 'op') || !own(ops, request.op)) {
        return refusal('unknown-op', `unknown op ${JSON.stringify(request.op ?? null)}`)
      }
      const bad = badFields(request)
      if (bad) return refusal('bad-request', "request does not match its op's schema", bad)
      const grant = {
        actor: request.actor ?? 'anonymous',
        scopes: request.scopes ?? ['read'], // none named: least privilege
        session: request.session ?? undefined,
      }
      try {
        return await ops[request.op](request, grant)
      } catch (e) {
        return answerOfError(e)
      }
    },

    connect: (opts) => connect(app, opts),
    handler: (opts) => fetchHandler(app, opts),
    nodeHandler: (opts) => nodeHandler(app, opts),
  }
  return app
}

// ---------------------------------------------------------------------------
// Websocket binding: the app dials the bridge
// ---------------------------------------------------------------------------

// ws/replaced: another instance uses this runtime id; dialing would only take it back.
const FATAL = new Set(['auth/unauthorized', 'ws/unknown-target', 'ws/unsupported-protocol', 'ws/replaced'])

const randomId = () => `js-${Math.random().toString(36).slice(2, 10).padEnd(8, '0')}`

function responseFrame(id, answer) {
  const text = JSON.stringify({ 'ws/type': 'response', id, answer })
  return text.length <= MAX_FRAME_CHARS
    ? text
    : responseFrame(id, refusal('tool-threw', `the answer has ${text.length} characters, more than the ${MAX_FRAME_CHARS} a frame may hold: ask for less`))
}

/**
 * Dial the bridge at `url` with the runtime token `token`, and dial again
 * whenever the socket closes, unless the bridge refused for good.
 * opts: runtimeId, label, kind, backoff {baseMs, maxMs}, WebSocket (a
 * constructor, for Node before 22), onStatus(status, info) with status
 * connecting, open, reconnecting, refused or stopped.
 * Answers {runtimeId, status, stop}.
 */
function connect(app, opts) {
  const { url, token, label, runtimeId = randomId(), onStatus = () => {} } = opts ?? {}
  if (!url || !token) throw new TypeError('connect needs a url and a token')
  const Socket = opts.WebSocket ?? globalThis.WebSocket
  if (!Socket) throw new TypeError('no WebSocket here: pass one as opts.WebSocket')
  const browser = typeof document !== 'undefined'
  const { baseMs = 500, maxMs = 30_000 } = opts.backoff ?? {}
  const hello = {
    'ws/type': 'hello',
    protocol: PROTOCOL,
    token,
    'runtime/id': runtimeId,
    'runtime/kind': opts.kind ?? (browser ? 'browser' : 'js'),
    'runtime/label': label ?? (browser ? document.title || 'browser tab' : 'javascript runtime'),
  }
  let status = 'idle'
  let attempt = 0
  let socket = null
  let timer = null
  let ended = false

  const say = (s, detail = {}) => {
    status = s
    try { onStatus(s, detail) } catch { /* an observer must not break the link */ }
  }

  async function onFrame(ws, frame) {
    switch (frame?.['ws/type']) {
      case 'welcome':
        attempt = 0
        return say('open', { target: frame.target, runtimeId: frame['runtime/id'] })
      case 'refused':
        if (ws === socket && FATAL.has(frame.error?.type)) {
          ended = true
          say('refused', frame.error)
        }
        return undefined
      case 'request': {
        const text = responseFrame(frame.id, await app.answer(frame.request))
        if (ws.readyState === 1) ws.send(text)
        return undefined
      }
      default: // a frame of a later protocol: not for us
        return undefined
    }
  }

  function dial() {
    say('connecting', { url })
    const ws = new Socket(url)
    socket = ws
    ws.onopen = () => ws.send(JSON.stringify(hello))
    ws.onmessage = (event) => {
      let frame
      try { frame = JSON.parse(String(event.data)) } catch { return }
      onFrame(ws, frame).catch(() => {}) // the socket went away: a close event follows
    }
    ws.onerror = () => {} // a close event always follows
    ws.onclose = (event) => {
      if (ended) return
      const inMs = Math.min(maxMs, baseMs * 2 ** Math.min(attempt, 30)) * (0.5 + Math.random() / 2)
      attempt += 1
      say('reconnecting', { code: event.code, reason: event.reason, inMs, attempt })
      timer = setTimeout(dial, inMs)
    }
  }

  dial()
  return {
    runtimeId,
    get status() { return status },
    stop() {
      ended = true
      clearTimeout(timer)
      socket?.close(1000, 'bye')
      say('stopped')
    },
  }
}

// ---------------------------------------------------------------------------
// HTTP binding: the app serves one POST URL
// ---------------------------------------------------------------------------

/** Equality whose time says nothing about where the strings differ. */
function sameSecret(expected, presented) {
  let diff = expected.length ^ presented.length
  for (let i = 0; i < presented.length; i += 1) {
    diff |= presented.charCodeAt(i) ^ expected.charCodeAt(i % expected.length)
  }
  return diff === 0
}

const refused = (status, type, message, headers) => ({ status, answer: refusal(type, message), headers })

/**
 * Why this caller is no bridge, or null. The request itself names the actor
 * and scopes, so the bearer token is all that stands between the endpoint and
 * whoever can reach it; and a browser is never a bridge.
 */
function refusedCaller({ method, header, local }, token) {
  if (method !== 'POST') return refused(405, 'bad-request', 'POST a Request as JSON', { allow: 'POST' })
  if (header('origin')) return refused(403, 'auth/forbidden', 'a browser may not call this endpoint')
  if ((header('content-type') ?? '').split(';')[0].trim().toLowerCase() !== 'application/json') {
    return refused(415, 'bad-request', 'the content type must be application/json')
  }
  if (token === undefined) {
    return local ? null : refused(403, 'auth/forbidden', 'this endpoint serves its own host alone')
  }
  const [scheme, ...rest] = (header('authorization') ?? '').split(' ')
  return scheme.toLowerCase() === 'bearer' && sameSecret(token, rest.join(' ').trim())
    ? null
    : refused(401, 'auth/unauthorized', 'a valid bearer token is required', { 'www-authenticate': 'Bearer' })
}

/** An unset environment variable must not open the endpoint. */
function checkedToken(opts) {
  if (opts && own(opts, 'token') && (typeof opts.token !== 'string' || opts.token.trim() === '')) {
    throw new TypeError('the endpoint token is blank: set it')
  }
  return opts?.token
}

const TOO_LARGE = refused(413, 'bad-request', 'the request body is too large')
const UNREADABLE = refused(400, 'bad-request', 'the request body could not be read')

/** The text of async iterable `chunks` of bytes, or null past the limit. */
async function textOf(chunks) {
  const decoder = new TextDecoder()
  let text = ''
  let size = 0
  for await (const chunk of chunks) {
    size += chunk.byteLength
    if (size > MAX_BODY_BYTES) return null
    text += decoder.decode(chunk, { stream: true })
  }
  return text + decoder.decode()
}

async function answerText(app, text) {
  if (text === null) return TOO_LARGE
  let request
  try { request = JSON.parse(text) } catch { return refused(400, 'bad-request', 'the body must be one JSON value') }
  return { status: 200, answer: await app.answer(request) }
}

/** A peer that goes away in the middle of its body is no reason to reject. */
async function answerChunks(app, chunks) {
  let text
  try { text = await textOf(chunks) } catch { return UNREADABLE }
  return answerText(app, text)
}

const headersOf = (reply) => ({ 'content-type': 'application/json', 'cache-control': 'no-store', ...reply.headers })

async function* chunksOf(stream) {
  const reader = stream.getReader()
  try {
    for (;;) {
      const { done, value } = await reader.read()
      if (done) return
      yield value
    }
  } finally {
    await reader.cancel().catch(() => {})
  }
}

/**
 * (Request) => Promise<Response>, for workers, Deno, Bun, Hono, Next.js and
 * whatever speaks fetch. The token is required: a fetch handler cannot tell
 * where its caller is.
 */
function fetchHandler(app, opts) {
  const token = checkedToken(opts)
  if (token === undefined) throw new TypeError('handler needs a token: the secret the bridge presents')
  return async (request) => {
    const caller = { method: request.method, header: (k) => request.headers.get(k), local: false }
    const reply = refusedCaller(caller, token)
      ?? await (request.body ? answerChunks(app, chunksOf(request.body)) : answerText(app, ''))
    return new Response(JSON.stringify(reply.answer), { status: reply.status, headers: headersOf(reply) })
  }
}

const LOOPBACK = new Set(['127.0.0.1', '::1', '::ffff:127.0.0.1'])

/**
 * What middleware such as express.json() made of the body, or undefined when
 * the body is still to be read. Express 4 leaves {} where no parser matched.
 */
function parsedBody({ body, readableDidRead }) {
  const untouched = isObject(body) && Object.keys(body).length === 0 && readableDidRead === false
  return untouched ? undefined : body
}

/**
 * (req, res), for node:http, Express, Fastify's raw pair and Connect.
 * {loopback: true} instead of a token serves every process of this host and
 * nothing beyond it. Never use it behind a reverse proxy on the same host: one
 * that adds no forwarding header makes the whole network look like this host.
 */
function nodeHandler(app, opts) {
  const token = checkedToken(opts)
  if (token === undefined && opts?.loopback !== true) {
    throw new TypeError('nodeHandler needs a token: the secret the bridge presents; { loopback: true } serves this host alone')
  }
  return async (req, res) => {
    const header = (k) => req.headers[k]
    const local = LOOPBACK.has(req.socket?.remoteAddress) && !header('x-forwarded-for') && !header('forwarded')
    let reply = refusedCaller({ method: req.method, header, local }, token)
    if (!reply) {
      const body = parsedBody(req)
      if (body === undefined) reply = await answerChunks(app, req.iterator({ destroyOnReturn: false }))
      else if (typeof body === 'string') reply = await answerText(app, body)
      else if (body instanceof Uint8Array) reply = await answerText(app, new TextDecoder().decode(body))
      else reply = { status: 200, answer: await app.answer(body) }
      if (reply === TOO_LARGE) res.shouldKeepAlive = false // the rest of the body is still coming
    }
    if (res.destroyed) return // nobody is there to be answered
    res.writeHead(reply.status, headersOf(reply))
    res.end(JSON.stringify(reply.answer))
  }
}
