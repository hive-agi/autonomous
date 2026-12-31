// A link dials again once for each socket that failed, whichever events the
// host's WebSocket tells of it.
import assert from 'node:assert/strict'
import { createServer } from 'node:net'
import { test } from 'node:test'
import { createKit } from '../conformance/kit.js'

const backoff = { baseMs: 1, maxMs: 1 }
const soon = (ms = 40) => new Promise((done) => { setTimeout(done, ms) })

/**
 * What a link said, and when it has said enough. `holds(n)` waits for `n`
 * entries, however slow the machine is; past `ms` it gives up, and the
 * assertion after it shows what is missing.
 */
const listener = () => {
  const seen = []
  let look = () => {}
  return {
    seen,
    hear(entry) {
      seen.push(entry)
      look()
    },
    holds: (n, ms = 10000) => new Promise((done) => {
      const limit = setTimeout(done, ms)
      look = () => {
        if (seen.length < n) return
        clearTimeout(limit)
        done()
      }
      look()
    }),
  }
}

/** A socket that never opens and tells `events` of it, in order. */
const failing = (events, made) => class {
  readyState = 0
  constructor() {
    made.push(this)
    if (made.length > 3) return // this one hangs
    setTimeout(() => {
      for (const e of events) this[`on${e}`]?.(e === 'close' ? { code: 1006, reason: '' } : { type: e })
    }, 0)
  }
  send() {}
  close() {}
}

for (const events of [['error'], ['close'], ['error', 'close'], ['error', 'error']]) {
  test(`a socket that never opened and told ${events.join(', ')} is dialed again once`, async () => {
    const made = []
    const { seen, hear, holds } = listener()
    const link = createKit().connect({
      url: 'ws://b/', token: 't', WebSocket: failing(events, made), backoff, onStatus: (s, info) => hear([s, info.code]),
    })
    await holds(7)
    await soon() // a dial too many would come now
    const again = ['reconnecting', 1006]
    const dial = ['connecting', undefined]
    assert.deepEqual(seen, [dial, again, dial, again, dial, again, dial])
    assert.equal(made.length, 4)
    link.stop()
  })
}

test('an error on an open socket leaves the end to its close', async () => {
  const made = []
  class Open {
    readyState = 1
    constructor() { made.push(this) }
    send() {}
    close() {}
  }
  const { seen, hear, holds } = listener()
  const link = createKit().connect({ url: 'ws://b/', token: 't', WebSocket: Open, backoff, onStatus: hear })
  made[0].onopen()
  made[0].onerror({ type: 'error' })
  await soon()
  assert.deepEqual(seen, ['connecting'])
  made[0].onclose({ code: 1006, reason: '' })
  await holds(3)
  await soon()
  assert.deepEqual(seen, ['connecting', 'reconnecting', 'connecting'])
  link.stop()
})

test('a stopped link stays stopped when its socket fails late', async () => {
  const made = []
  const link = createKit().connect({ url: 'ws://b/', token: 't', WebSocket: failing([], made), backoff })
  link.stop()
  made[0].onerror({ type: 'error' })
  await soon()
  assert.equal(made.length, 1)
  assert.equal(link.status, 'stopped')
})

test('a bridge that is not there yet is dialed until it is', { skip: !globalThis.WebSocket }, async () => {
  const free = await new Promise((done) => {
    const s = createServer().listen(0, '127.0.0.1', () => { const { port } = s.address(); s.close(() => done(port)) })
  })
  const seen = []
  const link = createKit().connect({
    url: `ws://127.0.0.1:${free}/`, token: 't', backoff: { baseMs: 5, maxMs: 5 }, onStatus: (s) => seen.push(s),
  })
  for (let i = 0; i < 100 && seen.length < 7; i += 1) await soon(20)
  link.stop()
  assert.deepEqual(seen.slice(0, 7), ['connecting', 'reconnecting', 'connecting', 'reconnecting', 'connecting', 'reconnecting', 'connecting'])
})
