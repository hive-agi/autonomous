import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createAutonomous } from '../autonomous.js'

const OWNERS = JSON.parse(readFileSync(new URL('../../../test/golden/domain/pending-owner.json', import.meta.url), 'utf8'))
const sleep = (ms) => new Promise((resolve) => { setTimeout(resolve, ms) })

/** An app whose one tool runs until the test ends the call: `finish[i]` ends the i-th. */
function waiting() {
  const finish = []
  const app = createAutonomous({ name: 'x', pendingAfterMs: 0 })
    .tool('t', { description: 'd', readOnly: true }, () => new Promise((resolve) => { finish.push(resolve) }))
  return { app, finish }
}

test('a full store gives up the answer that came first, not the call that was made first', async () => {
  const { app, finish } = waiting()
  const call = async () => (await app.answer({ op: 'call', tool: 't', actor: 'ada' })).pending
  const [first, second] = [await call(), await call()]
  finish[1](2)
  await sleep(5)
  finish[0](1)
  await sleep(5)
  for (let i = 0; i < 999; i += 1) await call()
  const poll = (id) => app.answer({ op: 'poll', id, actor: 'ada' })
  assert.equal((await poll(second)).error?.type, 'unknown-pending')
  assert.deepEqual(await poll(first), { ok: 1 })
})

for (const { says, call, poll, collects } of OWNERS.rows) {
  test(`who may collect: ${says}`, async () => {
    const { app, finish } = waiting()
    const { pending } = await app.answer({ op: 'call', tool: 't', ...call })
    finish[0](1)
    await sleep(1)
    const { ok, error } = await app.answer({ op: 'poll', id: pending, ...poll })
    assert.deepEqual([ok, error?.type], collects ? [1, undefined] : [undefined, 'not-owner'])
  })
}
