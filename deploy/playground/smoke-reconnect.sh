#!/usr/bin/env bash
# Check, before a deploy, that a todo image survives a silently lost bridge.
#
#   deploy/playground/smoke-reconnect.sh TODO_IMAGE BRIDGE_IMAGE [WAIT_SECS]
#
# Runs both images in docker with the pod's restrictions and freshly minted
# tokens. The bridge is cut off the network BEFORE it is replaced, so the
# backend gets no FIN and no RST: its socket is half-open, the failure that
# hid the tools at autonomous.buddhilw.com. Passes when the backend redials the
# new bridge on its own and `backend__todos_add` answers over MCP.
# Everything it starts is removed on exit. Its host ports are ephemeral, on 127.0.0.1.
set -euo pipefail
todo_image=${1:?usage: smoke-reconnect.sh TODO_IMAGE BRIDGE_IMAGE [WAIT_SECS]}
bridge_image=${2:?usage: smoke-reconnect.sh TODO_IMAGE BRIDGE_IMAGE [WAIT_SECS]}
wait_secs=${3:-150}
cd "$(dirname "$0")/../.."

id=pgsmoke-$$
dir=$(mktemp -d)
cleanup() {
  docker rm -f "$id-todo" "$id-bridge" >/dev/null 2>&1 || true
  docker network rm "$id" >/dev/null 2>&1 || true
  rm -rf "$dir"
}
trap cleanup EXIT

bb -cp src:bridge/src:deploy/playground -m tokens "$dir" >/dev/null
# Throwaway tokens: readable by the image user, also under userns-remap.
chmod 755 "$dir"; chmod 644 "$dir"/*
docker network create "$id" >/dev/null
sandbox=(--user 65532:65532 --read-only --tmpfs /tmp --cap-drop ALL
         --security-opt no-new-privileges --network "$id")

start_bridge() {
  docker run -d --name "$id-bridge" "${sandbox[@]}" --network-alias bridge -p 127.0.0.1::7891 \
    -v "$dir/autonomous.edn:/etc/autonomous/autonomous.edn:ro" "$bridge_image" >/dev/null
}

# The host side of a container port: an ephemeral one on 127.0.0.1, so this
# also works on rootless docker, where container addresses are unreachable.
addr_of() { docker port "$1" "$2" | head -1; }

# rpc METHOD PARAMS: one MCP request in a fresh session; prints the answer.
rpc() {
  local url auth session
  url="http://$(addr_of "$id-bridge" 7891)/mcp"
  auth="Authorization: Bearer $(cat "$dir/agent-token")"
  local h=(-H "$auth" -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream')
  session=$(curl -sS -m 10 -D - -o /dev/null "${h[@]}" "$url" -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"smoke","version":"1"}}}' \
    | tr -d '\r' | awk 'tolower($1)=="mcp-session-id:"{print $2}')
  curl -sS -m 10 "${h[@]}" -H "Mcp-Session-Id: $session" "$url" \
    -d "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"$1\",\"params\":$2}"
}

# wait_tools SECS: wait until the bridge lists the backend's tools.
wait_tools() {
  local start=$SECONDS
  while ((SECONDS - start < $1)); do
    if rpc tools/list '{}' 2>/dev/null | grep -q backend__todos_add; then
      echo "$((SECONDS - start))s"
      return 0
    fi
    sleep 2
  done
  return 1
}

start_bridge
# Both forms of the tokens, so images older than *_TOKEN_FILE can be checked too.
docker run -d --name "$id-todo" "${sandbox[@]}" -p 127.0.0.1::8090 -v "$dir:/etc/autonomous-backend:ro" \
  -e TODO_BIND=0.0.0.0:8090 -e JOLT_MAX_HEAP=off \
  -e AUTONOMOUS_WS_URL=ws://bridge:7890/autonomous/ws \
  -e AUTONOMOUS_BACKEND_TOKEN_FILE=/etc/autonomous-backend/backend-token \
  -e PLAYGROUND_AGENT_TOKEN_FILE=/etc/autonomous-backend/agent-token \
  -e AUTONOMOUS_BACKEND_TOKEN="$(cat "$dir/backend-token")" \
  -e PLAYGROUND_AGENT_TOKEN="$(cat "$dir/agent-token")" \
  -e PLAYGROUND_MCP_URL=http://bridge:7891/mcp "$todo_image" >/dev/null

took=$(wait_tools 60) || { echo "FAIL: the backend never connected" >&2; docker logs "$id-todo" >&2; exit 1; }
echo "ok: connected after $took"

docker network disconnect "$id" "$id-bridge"
docker rm -f "$id-bridge" >/dev/null
start_bridge
echo "bridge replaced behind a half-open socket"

took=$(wait_tools "$wait_secs") || { echo "FAIL: no redial within ${wait_secs}s" >&2; docker logs "$id-todo" >&2; exit 1; }
echo "ok: redialed after $took"

rpc tools/call '{"name":"backend__todos_add","arguments":{"text":"smoke"}}' > "$dir/add.json"
if grep -q '"isError":true' "$dir/add.json" || ! grep -q smoke "$dir/add.json"; then
  echo "FAIL: todos_add answered $(cat "$dir/add.json")" >&2
  exit 1
fi
echo "ok: backend__todos_add works over MCP"
curl -sS -m 10 -w '\nhealthz %{http_code}\n' "http://$(addr_of "$id-todo" 8090)/healthz"
