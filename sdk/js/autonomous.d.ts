/** The autonomous protocol for JavaScript. Specification: doc/protocol.md. */

export const PROTOCOL: 1

export type Json = null | boolean | number | string | Json[] | { [key: string]: Json }
export type JsonSchema = { [keyword: string]: unknown }

/** Problems by path, e.g. {"items.0.sku": ["missing required key"]}. */
export type Problems = { [path: string]: string[] }

export interface Grant {
  /** Who is asking, as the bridge authenticated them. */
  actor: string
  scopes: string[]
  session?: string
}

export interface CallContext extends Grant {
  /** Which step of which agent run issued the call, when the bridge knows. */
  caller?: { [key: string]: Json }
}

export type Answer =
  | { ok: Json }
  | { pending: string }
  | { error: { type: string; message: string; data?: Json } }

export class Refusal extends Error {
  constructor(type: string, message: string, data?: unknown)
  readonly type: string
  readonly data?: unknown
}

export function refuse(type: string, message: string, data?: unknown): Refusal

/** (value) => null when it matches `schema`, else the problems. */
export function validator(schema: JsonSchema | boolean): (value: unknown) => Problems | null

export interface ToolSpec {
  /** All an agent knows of the tool: say what it does and when to use it. */
  description: string
  title?: string
  /** A JSON Schema of type object. */
  input?: JsonSchema
  output?: JsonSchema
  /** True for a tool that changes nothing: it needs scope read, not write. */
  readOnly?: boolean
  scopes?: string[]
  annotations?: { [key: string]: Json }
  /** In place of the built-in JSON Schema check. */
  validate?: (args: unknown) => Problems | null
}

export interface ResourceSpec {
  name?: string
  description?: string
  mime?: string
  scopes?: string[]
}

export interface Options {
  name: string
  description?: string
  version?: string
  /** How long a call may run before it is answered as pending. Default 25. */
  pendingAfterMs?: number
  /** For an app whose requests share no memory: no pending, journal or lease. */
  stateless?: boolean
}

export type Status = 'idle' | 'connecting' | 'open' | 'reconnecting' | 'refused' | 'stopped'

export interface ConnectOptions {
  url: string
  /** A runtime token: `autonomous token --actor <app> --scopes runtime`. */
  token: string
  runtimeId?: string
  label?: string
  kind?: string
  backoff?: { baseMs?: number; maxMs?: number }
  onStatus?: (status: Status, info: { [key: string]: unknown }) => void
  WebSocket?: new (url: string) => unknown
}

export interface Connection {
  readonly runtimeId: string
  readonly status: Status
  stop(): void
}

export interface Autonomous {
  tool<Args = { [key: string]: any }>(
    name: string,
    spec: ToolSpec,
    handler: (args: Args, context: CallContext) => unknown,
  ): Autonomous
  resource(uri: string, spec: ResourceSpec | undefined, read: (grant: Grant) => unknown): Autonomous
  /** Take back a tool or a resource. */
  remove(id: string): Autonomous
  /** Journal what the app or a human did. */
  record(entry: { kind: string; actor?: string; [key: string]: unknown }): Autonomous
  /** The Answer to one Request. Never rejects. */
  answer(request: unknown): Promise<Answer>
  connect(options: ConnectOptions): Connection
  /** (Request) => Promise<Response>. */
  handler(options: { token: string }): (request: any) => Promise<any>
  /** (req, res), for node:http and Express. loopback serves this host alone, without a token. */
  nodeHandler(options: { token: string } | { loopback: true }): (req: any, res: any) => Promise<void>
}

export function createAutonomous(options: Options): Autonomous
