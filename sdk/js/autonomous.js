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
const MAX_FRAME_BYTES = 4 * 1024 * 1024 // a bridge closes the socket on a longer one
const MAX_FRAME_DEPTH = 128 // a bridge reads none that nests deeper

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

/** What `f` answers, or `instead` when it throws. */
const attempt = (f, instead) => {
  try { return f() } catch { return instead }
}

/** Total: whatever was thrown has an Answer, even when reading it throws. Data that JSON cannot hold is left out. */
function answerOfError(e) {
  const message = attempt(() => String(e instanceof Error ? e.message : e), 'it failed, and its error has no text')
  if (!attempt(() => e instanceof Refusal, false)) return refusal('tool-threw', message)
  const type = attempt(() => String(e.type), 'tool-threw')
  return refusal(type, message, attempt(() => (e.data === undefined ? undefined : plain(e.data))))
}

/** The Answer a handler's result or error becomes. */
function answerOfValue(value) {
  try {
    return value instanceof Refusal ? answerOfError(value) : { ok: plain(value) }
  } catch (e) {
    return answerOfError(e)
  }
}

/** `answer` as JSON text. Total: this is the last step, and nothing answers for it. */
const encoded = (answer) => attempt(() => JSON.stringify(answer))
  ?? JSON.stringify(refusal('tool-threw', 'the answer cannot be written as JSON'))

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
// Requests and grants
// ---------------------------------------------------------------------------

const ANONYMOUS = 'anonymous'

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

/** Why `request` is none that `ops` can answer, or null. */
function refusedRequest(request, ops) {
  if (!isObject(request)) return refusal('bad-request', 'a request is a JSON object')
  const op = own(request, 'op') ? request.op : undefined
  if (typeof op !== 'string') return refusal('unknown-op', 'a request names its op, a string')
  if (!own(ops, op)) return refusal('unknown-op', `unknown op ${JSON.stringify(op)}`)
  const bad = badFields(request)
  return bad && refusal('bad-request', "request does not match its op's schema", bad)
}

const grantOf = (request) => ({
  actor: request.actor ?? ANONYMOUS,
  scopes: request.scopes ?? ['read'], // none named: least privilege
  session: request.session ?? undefined,
})

const forbidden = (what, required, grant) =>
  refusal('forbidden', `${what} requires scopes ${JSON.stringify(required)}`, { granted: grant.scopes })

/** What `grant` may see of the `declared` tools or resources. */
const visible = (declared, grant) => [...declared.values()].filter((d) => allowed(d.scopes, grant.scopes))

/** The names of those: a refusal must not tell the others. */
const known = (declared, grant) => visible(declared, grant).map((d) => d.id).sort()

// ---------------------------------------------------------------------------
// Declarations
// ---------------------------------------------------------------------------

const VALID_NAME = /^[A-Za-z0-9_-]{1,64}$/

const demand = (holds, message) => { if (!holds) throw new TypeError(message) }

function declaredTool(name, spec, handler) {
  demand(VALID_NAME.test(name), `a tool name is 1 to 64 of [A-Za-z0-9_-]: ${name}`)
  demand(spec?.description, `tool ${name} needs a description: it is all an agent knows of it`)
  demand(typeof handler === 'function', `tool ${name} needs a handler`)
  const annotations = { readOnlyHint: spec.readOnly === true, ...spec.annotations }
  const readOnly = annotations.readOnlyHint === true // what agents are told is what a lease goes by
  const scopes = spec.scopes ?? [readOnly ? 'read' : 'write']
  demand(isStrings(scopes), `the scopes of tool ${name} are an array of strings`)
  const input = { type: 'object', properties: {}, ...spec.input }
  demand(input.type === 'object', `the input of tool ${name} is a JSON Schema of type object`)
  const { title = name, description, output } = spec
  return {
    id: name, readOnly, scopes, handler,
    validate: spec.validate ?? validator(input),
    described: plain({ name, title, description, 'input-schema': input, 'output-schema': output, annotations, scopes }),
  }
}

function declaredResource(uri, spec, read) {
  demand(typeof uri === 'string' && uri !== '', 'a resource needs a uri')
  demand(typeof read === 'function', `resource ${uri} needs a read function`)
  const { name = uri, description = '', mime = 'application/json', scopes = ['read'] } = spec ?? {}
  demand(isStrings(scopes), `the scopes of resource ${uri} are an array of strings`)
  return { id: uri, scopes, read, described: { uri, name, description, mime } }
}

// ---------------------------------------------------------------------------
// What a runtime remembers. Each keeps one thing and knows no requests.
// ---------------------------------------------------------------------------

/** What happened: at most JOURNAL_CAP entries, oldest first. */
function createJournal(epoch) {
  let entries = []
  let seq = 0
  return {
    record(entry) {
      seq += 1
      entries.push({ ...entry, seq, at: Date.now() })
      if (entries.length > JOURNAL_CAP) entries = entries.slice(-JOURNAL_CAP)
    },
    page: (since, limit) =>
      ({ seq, epoch, entries: entries.filter((e) => e.seq > since).slice(0, Math.max(0, limit)) }),
  }
}

/** An empty name, or one only of characters that show nothing: spaces, controls, zero-width and bidi marks. */
const SHOWS_NOTHING = /^[\u0000-\u0020\u007f-\u00a0\u1680\u180e\u2000-\u200f\u2028-\u202f\u205f-\u206f\u3000\ufeff]*$/

const namesNobody = (actor) => actor === ANONYMOUS || SHOWS_NOTHING.test(actor)

/** Whose a pending result is: the actor's, or without one the session's. */
const ownerOf = ({ actor, session }) => JSON.stringify(namesNobody(actor) ? { session } : { actor })

/** How many results each owner has in `cells`, with the one `owner` is about to add. */
function heldWith(cells, owner) {
  const held = new Map([[owner, 1]])
  for (const cell of cells.values()) held.set(cell.owner, (held.get(cell.owner) ?? 0) + 1)
  return held
}

/**
 * The id a full store gives up for a call of `owner`: from who holds the most
 * with that call counted, `owner` before others who hold as many, the answer
 * that came first, or without one the call made first. So whoever holds no
 * more than an equal share of the room loses nothing to another. With more
 * owners than room there is no such share, and the oldest goes.
 */
function crowdedOut(cells, owner) {
  const held = heldWith(cells, owner)
  const most = Math.max(...held.values())
  const ofMost = [...cells].filter(([, cell]) => held.get(cell.owner) === most)
  const mine = ofMost.filter(([, cell]) => cell.owner === owner)
  const given = mine.length ? mine : ofMost
  const settled = given.filter(([, cell]) => cell.answer)
  const [id] = settled.length ? settled.reduce((a, b) => (b[1].at < a[1].at ? b : a)) : given[0]
  return id
}

/** Nobody came for the answer in time. A call still running never expires. */
const expired = (cell) => cell.answer !== null && cell.at < Date.now() - PENDING_TTL_MS

/** Results that wait for whoever made the call. */
function createPending(epoch) {
  const cells = new Map()
  let calls = 0

  const makeRoom = (owner) => {
    for (const [id, cell] of cells) if (expired(cell)) cells.delete(id)
    if (cells.size >= MAX_PENDING) cells.delete(crowdedOut(cells, owner))
  }

  return {
    /** The id under which the Answer of `running` waits for `grant`. */
    park(running, grant, onSettled) {
      const owner = ownerOf(grant)
      makeRoom(owner)
      const id = `p${epoch.toString(36)}-${calls += 1}`
      const cell = { owner, at: null, answer: null }
      cells.set(id, cell)
      running.catch(answerOfError).then((answer) => {
        Object.assign(cell, { answer, at: Date.now() })
        onSettled(id, answer)
      })
      return id
    },

    collect(id, grant) {
      const cell = cells.get(id)
      if (!cell || expired(cell)) {
        return refusal('unknown-pending',
          `no pending result ${id} (expired, already collected, or dropped to make room)`)
      }
      if (cell.owner !== ownerOf(grant)) return refusal('not-owner', `pending result ${id} was started by another caller`)
      if (!cell.answer) return { pending: id }
      cells.delete(id)
      return cell.answer
    },
  }
}

/** Who alone may write, and until when. */
function createLease() {
  let lease = null
  const another = (actor) => (lease && lease.until > Date.now() && lease.actor !== actor ? lease : null)
  return {
    /** The refusal of what `actor` may not do now, or null. */
    refused(actor) {
      const held = another(actor)
      return held && refusal('leased',
        `runtime is leased by ${JSON.stringify(held.actor)}; writes by other actors are refused until the lease ends`,
        { ...held })
    },
    take(actor, ttlMs) {
      lease = { actor, until: Date.now() + Math.min(ttlMs, MAX_LEASE_MS) }
      return { ...lease }
    },
    release(actor) { if (lease?.actor === actor) lease = null },
  }
}

// ---------------------------------------------------------------------------
// Operations, one group for each level: (request, grant) => Answer
// ---------------------------------------------------------------------------

/** What `running` answers, or null when that takes longer than `ms`. */
async function within(ms, running) {
  let timer
  const late = new Promise((resolve) => { timer = setTimeout(resolve, ms, null) })
  const answer = await Promise.race([running, late])
  clearTimeout(timer)
  return answer
}

/** The Answer of `work`, whatever it throws. Never rejects. */
const answerOf = (work) => (async () => work())().then(answerOfValue, answerOfError)

function refusedCall({ tools, lease }, name, args, grant) {
  const tool = tools.get(name)
  if (!tool) return refusal('unknown-tool', `no tool named ${name}`, { known: known(tools, grant) })
  if (!allowed(tool.scopes, grant.scopes)) return forbidden(name, tool.scopes, grant)
  const held = tool.readOnly ? null : lease.refused(grant.actor)
  if (held) return held
  const problems = tool.validate(args)
  return problems ? refusal('invalid-args', `arguments do not match ${name}'s input schema`, plain(problems)) : null
}

/** The Answer of a call that runs: its own, or a pending one when it takes too long. */
async function settle({ stateless, pendingAfterMs, pending, journal }, running, grant) {
  if (stateless) return running
  const onSettled = (id, a) => journal.record({ kind: 'autonomous/settled', pending: id, outcome: outcomeOf(a) })
  return await within(pendingAfterMs, running) ?? { pending: pending.park(running, grant, onSettled) }
}

function runTool({ tools }, request, args, grant) {
  const { handler } = tools.get(request.tool)
  return answerOf(() => handler(args, { ...grant, caller: request.caller ?? undefined }))
}

const callEntry = (request, grant, answer, ms) => ({
  kind: 'autonomous/call', actor: grant.actor, tool: request.tool, outcome: outcomeOf(answer), ms,
  ...(own(answer, 'pending') ? { pending: answer.pending } : {}),
})

const coreOps = (state) => ({
  ping: () => ({ ok: { pong: true, protocol: PROTOCOL, version: state.version } }),

  manifest: (_request, grant) => ({
    ok: {
      protocol: PROTOCOL,
      version: state.version,
      app: state.info,
      tools: visible(state.tools, grant).map((t) => t.described),
      resources: visible(state.resources, grant).map((r) => r.described),
    },
  }),

  async call(request, grant) {
    const started = Date.now()
    const args = request.args ?? {}
    const answer = refusedCall(state, request.tool, args, grant)
      ?? await settle(state, runTool(state, request, args, grant), grant)
    state.journal.record(callEntry(request, grant, answer, Date.now() - started))
    return answer
  },
})

const resourceOps = ({ resources }) => ({
  async read({ uri }, grant) {
    const r = resources.get(uri)
    if (!r) return refusal('unknown-resource', `no resource ${uri}`, { known: known(resources, grant) })
    if (!allowed(r.scopes, grant.scopes)) return forbidden(uri, r.scopes, grant)
    const answer = await answerOf(() => r.read(grant))
    return own(answer, 'ok') ? { ok: { uri, mime: r.described.mime, value: answer.ok } } : answer
  },
})

const asyncOps = ({ pending }) => ({
  poll: ({ id }, grant) => pending.collect(id, grant),
})

const journalOps = ({ journal }) => ({
  journal: ({ since, limit }, grant) => (allowed(['read'], grant.scopes)
    ? { ok: journal.page(since ?? 0, limit ?? 100) }
    : forbidden('journal', ['read'], grant)),
})

const leaseOps = ({ lease, journal }) => ({
  lease(request, grant) {
    if (!allowed(['write'], grant.scopes)) return forbidden('lease', ['write'], grant)
    const answer = lease.refused(grant.actor) ?? { ok: lease.take(grant.actor, request['ttl-ms'] ?? DEFAULT_LEASE_MS) }
    journal.record({ kind: 'autonomous/lease', actor: grant.actor, outcome: outcomeOf(answer) })
    return answer
  },

  release(_request, grant) {
    lease.release(grant.actor)
    journal.record({ kind: 'autonomous/release', actor: grant.actor })
    return { ok: { released: true } }
  },
})

const opsOf = (state) => ({
  ...coreOps(state),
  ...resourceOps(state),
  ...(state.stateless ? {} : { ...asyncOps(state), ...journalOps(state), ...leaseOps(state) }),
})

// ---------------------------------------------------------------------------
// The runtime
// ---------------------------------------------------------------------------

const NO_JOURNAL = { record() {} }

function createState({ pendingAfterMs = 25, stateless = false, ...info }) {
  const epoch = Date.now()
  return {
    info: plain(info),
    pendingAfterMs,
    stateless,
    version: 0,
    tools: new Map(),
    resources: new Map(),
    journal: stateless ? NO_JOURNAL : createJournal(epoch),
    pending: createPending(epoch),
    lease: createLease(),
  }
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
  demand(typeof options?.name === 'string' && options.name !== '', 'createAutonomous needs a name')
  const state = createState(options)
  const ops = opsOf(state)

  const app = {
    /**
     * Let agents call `handler(args, {actor, scopes, session, caller})`.
     * spec: description, input (a JSON Schema object), readOnly, scopes
     * (default: read when readOnly, else write), title, output, annotations,
     * validate ((args) => null or problems) in place of the built-in check.
     */
    tool(name, spec, handler) {
      state.tools.set(name, declaredTool(name, spec, handler))
      state.version += 1
      return app
    },

    /** Let agents read `read({actor, scopes, session})` as resource `uri`. */
    resource(uri, spec, read) {
      state.resources.set(uri, declaredResource(uri, spec, read))
      state.version += 1
      return app
    },

    /** Take back tool or resource `id`, e.g. when its component unmounts. */
    remove(id) {
      if (state.tools.delete(id) || state.resources.delete(id)) state.version += 1
      return app
    },

    /** Journal what the app or a human did: record({kind: 'shop/checkout', actor}). */
    record(entry) {
      demand(typeof entry?.kind === 'string', 'a journal entry needs a kind')
      state.journal.record(plain(entry))
      return app
    },

    /** The Answer to one Request, both plain data. Never rejects. */
    async answer(request) {
      try {
        return refusedRequest(request, ops) ?? await ops[request.op](request, grantOf(request))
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

const VALID_RUNTIME_ID = /^[A-Za-z0-9._-]{1,64}$/

const randomId = () => `js-${Math.random().toString(36).slice(2, 10).padEnd(8, '0')}`

const bytesOf = (text) => new TextEncoder().encode(text)

/** Do the arrays and objects of `x` nest at most `depth` deep? */
const nestsWithin = (depth, x) => x === null || typeof x !== 'object'
  || (depth > 0 && Object.values(x).every((v) => nestsWithin(depth - 1, v)))

/** Why the bridge would not read `answer` from frame `text`, or null. */
function unreadable(answer, text) {
  if (!nestsWithin(MAX_FRAME_DEPTH - 1, answer)) { // the frame is a level too
    return `the answer makes a frame that nests more than ${MAX_FRAME_DEPTH} deep: ask for less, or flatten it`
  }
  const bytes = bytesOf(text).byteLength
  return bytes <= MAX_FRAME_BYTES ? null
    : `the answer has ${bytes} bytes, more than the ${MAX_FRAME_BYTES} a frame may hold: ask for less`
}

/** The frame that answers request `id`: with `answer`, or with why no frame can hold it. */
function responseFrame(id, answer) {
  const frame = (a) => `{"ws/type":"response","id":${JSON.stringify(id ?? null)},"answer":${encoded(a)}}`
  const text = frame(answer)
  const why = unreadable(answer, text)
  return why === null ? text : frame(refusal('tool-threw', why))
}

const helloOf = ({ token, label, kind }, runtimeId) => {
  const browser = typeof document !== 'undefined'
  return {
    'ws/type': 'hello',
    protocol: PROTOCOL,
    token,
    'runtime/id': runtimeId,
    'runtime/kind': kind ?? (browser ? 'browser' : 'js'),
    'runtime/label': label ?? (browser ? document.title || 'browser tab' : 'javascript runtime'),
  }
}

/** Exponential, with jitter: many apps lose the same bridge at once. */
const redialDelay = (attempt, { baseMs = 500, maxMs = 30_000 } = {}) =>
  Math.min(maxMs, baseMs * 2 ** Math.min(attempt, 30)) * (0.5 + Math.random() / 2)

const ENDED = new Set(['refused', 'stopped'])

/** What the app is told of its link. An observer may stop the link, and nothing is said after `stopped`. */
function createStatus(onStatus = () => {}) {
  let status = 'idle'
  return {
    get now() { return status },
    get ended() { return ENDED.has(status) },
    say(next, detail = {}) {
      if (status === 'stopped') return
      status = next
      try { onStatus(next, detail) } catch { /* an observer must not break the link */ }
    },
  }
}

/** When to dial again: later each time, until `reset`. */
function createRetry(backoff) {
  let attempt = 0
  let timer = null
  return {
    next() {
      const inMs = redialDelay(attempt, backoff)
      attempt += 1
      return { inMs, attempt }
    },
    after(ms, dial) { timer = setTimeout(dial, ms) },
    cancel() { clearTimeout(timer) },
    reset() { attempt = 0 },
  }
}

/**
 * The one socket in use, and the next when that is gone. `open(link)` makes a
 * socket. Whatever is said may end the link, so `status` is asked after it.
 */
function createLink({ url, open, status, retry }) {
  let current = null // none between two dials, and none after the end
  const link = {
    uses: (ws) => ws === current,

    dial() {
      status.say('connecting', { url })
      if (!status.ended) current = open(link)
    },

    /** `ws` is gone. Its close, its error before it opened and a refusal say so; the first counts. */
    lost(ws, { code, reason }) {
      if (ws !== current) return
      current = null
      const next = retry.next()
      status.say('reconnecting', { code, reason, ...next })
      if (!status.ended) retry.after(next.inMs, link.dial)
    },

    end(last, detail) {
      const ws = current
      current = null
      retry.cancel()
      ws?.close(1000, 'bye')
      status.say(last, detail)
    },
  }
  return link
}

/** What to do with a frame of each type. One of a later protocol is not for us. */
const FRAMES = {
  welcome(_ws, frame, { status, retry }) {
    retry.reset()
    status.say('open', { target: frame.target, runtimeId: frame['runtime/id'] })
  },
  refused(ws, { error }, { link }) {
    if (FATAL.has(error?.type)) link.end('refused', error)
    else link.lost(ws, { reason: error?.message })
    ws.close(1000)
  },
  async request(ws, { id, request }, { app }) {
    const text = responseFrame(id, await app.answer(request))
    if (ws.readyState === 1) ws.send(text)
  },
}

async function onMessage(ws, data, parts) {
  if (!parts.link.uses(ws)) return
  const frame = JSON.parse(String(data))
  const type = frame?.['ws/type']
  if (own(FRAMES, type)) await FRAMES[type](ws, frame, parts)
}

/** A socket to `url` that says `hello` and hands what it hears to the link of `parts`. */
function openSocket(Socket, url, hello, parts) {
  const ws = new Socket(url)
  let opened = false
  ws.onopen = () => {
    opened = true
    ws.send(JSON.stringify(hello))
  }
  ws.onmessage = (event) => {
    onMessage(ws, event.data, parts).catch(() => {}) // no JSON, or the socket went away and a close event follows
  }
  ws.onerror = () => { // not every host closes a socket that never opened
    if (!opened) parts.link.lost(ws, { code: 1006, reason: '' })
  }
  ws.onclose = (event) => parts.link.lost(ws, event)
  return ws
}

/** What `connect` was given, checked: {url, Socket, runtimeId, hello}. */
function checkedConnection(opts) {
  const { url, token } = opts ?? {}
  demand(url && token, 'connect needs a url and a token')
  const Socket = opts.WebSocket ?? globalThis.WebSocket
  demand(Socket, 'no WebSocket here: pass one as opts.WebSocket')
  const runtimeId = opts.runtimeId ?? randomId()
  demand(VALID_RUNTIME_ID.test(runtimeId), `a runtimeId is 1 to 64 of [A-Za-z0-9._-]: ${runtimeId}`)
  return { url, Socket, runtimeId, hello: helloOf(opts, runtimeId) }
}

/**
 * Dial the bridge at `url` with the runtime token `token`, and dial again
 * whenever the socket closes, unless the bridge refused for good.
 * opts: runtimeId, label, kind, backoff {baseMs, maxMs}, WebSocket (a
 * constructor, for Node before 22), onStatus(status, info) with status
 * connecting, open, reconnecting, refused or stopped.
 * Answers {runtimeId, status, stop}. `stop` may be called from onStatus.
 */
function connect(app, opts) {
  const { url, Socket, runtimeId, hello } = checkedConnection(opts)
  const status = createStatus(opts.onStatus)
  const retry = createRetry(opts.backoff)
  const open = (link) => openSocket(Socket, url, hello, { app, link, status, retry })
  const link = createLink({ url, open, status, retry })
  link.dial()
  return {
    runtimeId,
    get status() { return status.now },
    stop() { link.end('stopped') },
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
    const bytes = typeof chunk === 'string' ? bytesOf(chunk) : chunk // after req.setEncoding('utf8')
    size += bytes.byteLength
    if (size > MAX_BODY_BYTES) return null
    text += decoder.decode(bytes, { stream: true })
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
    return new Response(encoded(reply.answer), { status: reply.status, headers: headersOf(reply) })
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

function nodeCaller(req) {
  const header = (k) => req.headers[k]
  const local = LOOPBACK.has(req.socket?.remoteAddress) && !header('x-forwarded-for') && !header('forwarded')
  return { method: req.method, header, local }
}

/** The reply to the body of `req`, read here or by the middleware before. */
async function answerBody(app, req) {
  const body = parsedBody(req)
  if (body === undefined) return answerChunks(app, req.iterator({ destroyOnReturn: false }))
  if (typeof body === 'string') return answerText(app, body)
  if (body instanceof Uint8Array) return answerText(app, new TextDecoder().decode(body))
  return { status: 200, answer: await app.answer(body) }
}

function send(res, reply) {
  if (res.destroyed || res.headersSent) return // nobody is there to be answered, or somebody did
  if (reply === TOO_LARGE) res.shouldKeepAlive = false // the rest of the body is still coming
  res.writeHead(reply.status, headersOf(reply))
  res.end(encoded(reply.answer))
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
    try {
      send(res, refusedCaller(nodeCaller(req), token) ?? await answerBody(app, req))
    } catch {
      res.destroy() // an error here is the server's: it must not end the process
    }
  }
}
