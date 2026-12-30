// The conformance kit (resources/autonomous/protocol/v1/kit.json) on this SDK.
//
//   KIT_TOKEN=.. node kit.js connect ws://127.0.0.1:7070/autonomous/ws
//   KIT_TOKEN=.. node kit.js serve           prints the URL it serves (no KIT_TOKEN: this host alone)
//   KIT_TOKEN=.. node kit.js serve-fetch     the same through the fetch handler
import { createServer } from 'node:http'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createAutonomous, refuse } from '../autonomous.js'

const kit = JSON.parse(readFileSync(
  new URL('../../../resources/autonomous/protocol/v1/kit.json', import.meta.url), 'utf8'))

/** `depth` arrays, one inside the other. */
const nested = (depth) => {
  let value = []
  for (let i = 1; i < depth; i += 1) value = [value]
  return value
}

export function createKit(options = {}) {
  let note = ''
  let count = 0
  const handlers = {
    kit_echo: ({ text }) => ({ text }),
    kit_add: ({ a, b }) => ({ sum: a + b }),
    kit_whoami: (_args, { actor }) => ({ actor }),
    kit_set: ({ value }) => { note = value; return { value } },
    kit_count: ({ by }) => ({ count: count += by }),
    kit_refuse: () => refuse('kit/closed', 'the shop is closed', { opens: 9 }),
    kit_fail: () => { throw new Error('kit failure') },
    kit_slow: () => new Promise((resolve) => { setTimeout(resolve, 200, { done: true }) }),
    kit_admin: () => ({ did: true }),
    kit_both: () => ({ did: 'both' }),
    kit_deep: ({ depth }) => nested(depth),
  }
  const app = createAutonomous({ ...kit.app, ...options })
  for (const t of kit.tools) {
    app.tool(t.name, {
      description: t.description, input: t['input-schema'], scopes: t.scopes, annotations: t.annotations,
    }, handlers[t.name])
  }
  const reads = { 'kit://note': () => ({ value: note }), 'kit://safe': () => ({ open: false }) }
  for (const r of kit.resources) app.resource(r.uri, r, reads[r.uri])
  return app
}

/** A node:http listener over fetch handler `handle`. */
const overFetch = (handle) => async (req, res) => {
  try {
    const body = req.method === 'GET' ? undefined : req
    const reply = await handle(new Request(`http://127.0.0.1${req.url}`,
      { method: req.method, headers: req.headers, body, duplex: 'half' }))
    res.writeHead(reply.status, Object.fromEntries(reply.headers))
    res.end(await reply.text())
  } catch {
    res.destroy()
  }
}

function main([mode, url]) {
  const token = process.env.KIT_TOKEN
  if (mode === 'connect') {
    createKit().connect({ url, token, onStatus: (s, info) => console.error(s, JSON.stringify(info)) })
    return
  }
  const app = createKit()
  const listener = mode === 'serve-fetch'
    ? overFetch(app.handler({ token }))
    : app.nodeHandler(token ? { token } : { loopback: true })
  const server = createServer(listener)
  server.listen(0, '127.0.0.1', () => console.log(`http://127.0.0.1:${server.address().port}/autonomous`))
}

if (process.argv[1] === fileURLToPath(import.meta.url)) main(process.argv.slice(2))
