// Command protocol-go serves the autonomous protocol version 1 over HTTP.
// Start it with -kit to expose the conformance kit, or without to serve a
// small to-do list application.
package main

import (
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"sync"
	"time"
)

func main() {
	addr := flag.String("addr", "127.0.0.1:3000", "address to listen on")
	path := flag.String("path", "/autonomous", "URL path of the endpoint")
	tokenEnv := flag.String("token-env", "AUTONOMOUS_TOKEN", "environment variable holding the bearer token")
	kit := flag.Bool("kit", false, "serve the conformance kit instead of the to-do app")
	flag.Parse()

	token := os.Getenv(*tokenEnv)
	if token == "" {
		log.Fatalf("-token-env %s is empty: set it to the secret the bridge sends", *tokenEnv)
	}

	var rt *Runtime
	if *kit {
		rt = kitRuntime()
	} else {
		rt = todoRuntime()
	}
	mux := http.NewServeMux()
	mux.Handle(*path, NewHTTPHandler(rt, token))
	ln, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatal(err)
	}
	log.Printf("autonomous protocol v1 on http://%s%s", ln.Addr(), *path)
	if err := http.Serve(ln, mux); err != nil {
		log.Fatal(err)
	}
}

func kitRuntime() *Runtime {
	var noteMu sync.Mutex
	note := ""
	readNote := func() string {
		noteMu.Lock()
		defer noteMu.Unlock()
		return note
	}
	emptySchema := map[string]any{"type": "object", "properties": map[string]any{}}
	return NewRuntime(
		AppInfo{Name: "autonomous-kit", Description: "The autonomous protocol conformance kit", Version: "1"},
		1,
		[]*Tool{
			{
				Name: "kit_echo", Description: "Answer the text it is given", Scopes: []string{"read"},
				InputSchema: map[string]any{
					"type": "object",
					"properties": map[string]any{
						"text": map[string]any{"type": "string", "minLength": 1},
						"mood": map[string]any{"type": "string", "enum": []any{"calm", "loud"}},
					},
					"required": []any{"text"},
				},
				Run: func(actor *string, args map[string]any) (any, error) {
					return map[string]any{"text": args["text"]}, nil
				},
			},
			{
				Name: "kit_add", Description: "Add two integers", Scopes: []string{"read"},
				InputSchema: map[string]any{
					"type": "object",
					"properties": map[string]any{
						"a": map[string]any{"type": "integer"},
						"b": map[string]any{"type": "integer"},
					},
					"required": []any{"a", "b"},
				},
				Run: func(actor *string, args map[string]any) (any, error) {
					a, _ := asInt(args["a"])
					b, _ := asInt(args["b"])
					return map[string]any{"sum": a + b}, nil
				},
			},
			{
				Name: "kit_whoami", Description: "Say who is calling", Scopes: []string{"read"},
				InputSchema: emptySchema,
				Run: func(actor *string, args map[string]any) (any, error) {
					var who any
					if actor != nil {
						who = *actor
					}
					return map[string]any{"actor": who}, nil
				},
			},
			{
				Name: "kit_set", Description: "Replace the note", Scopes: []string{"write"},
				InputSchema: map[string]any{
					"type":       "object",
					"properties": map[string]any{"value": map[string]any{"type": "string"}},
					"required":   []any{"value"},
				},
				Run: func(actor *string, args map[string]any) (any, error) {
					v, _ := args["value"].(string)
					noteMu.Lock()
					note = v
					noteMu.Unlock()
					return map[string]any{"value": v}, nil
				},
			},
			{
				Name: "kit_refuse", Description: "Refuse with a reason of the app's own", Scopes: []string{"read"},
				InputSchema: emptySchema,
				Run: func(actor *string, args map[string]any) (any, error) {
					return nil, refuse("kit/closed", "the shop is closed", map[string]any{"opens": 9})
				},
			},
			{
				Name: "kit_fail", Description: "Break", Scopes: []string{"read"},
				InputSchema: emptySchema,
				Run: func(actor *string, args map[string]any) (any, error) {
					panic("kit failure")
				},
			},
			{
				Name: "kit_slow", Description: "Finish a moment later", Scopes: []string{"read"},
				InputSchema: emptySchema, Async: true,
				Run: func(actor *string, args map[string]any) (any, error) {
					time.Sleep(200 * time.Millisecond)
					return map[string]any{"done": true}, nil
				},
			},
			{
				Name: "kit_admin", Description: "Needs a scope of the app's own", Scopes: []string{"kit/danger"},
				InputSchema: emptySchema,
				Run: func(actor *string, args map[string]any) (any, error) {
					return map[string]any{"did": true}, nil
				},
			},
		},
		[]*Resource{{
			URI: "kit://note", Name: "note", Description: "The note kit_set writes", Mime: "application/json",
			Scopes: []string{"read"},
			Read:   func() (any, error) { return map[string]any{"value": readNote()}, nil },
		}},
	)
}

func todoRuntime() *Runtime {
	var mu sync.Mutex
	items := []any{}
	type item = map[string]any
	return NewRuntime(
		AppInfo{Name: "todo-go", Description: "A small to-do list served by the Go example runtime.", Version: "1"},
		1,
		[]*Tool{
			{
				Name: "todo_list", Description: "List the to-do items. Read-only.", Scopes: []string{"read"},
				Annotations: map[string]any{"readOnlyHint": true},
				InputSchema: map[string]any{"type": "object", "properties": map[string]any{}, "additionalProperties": false},
				Run: func(actor *string, args map[string]any) (any, error) {
					mu.Lock()
					defer mu.Unlock()
					out := make([]any, len(items))
					copy(out, items)
					return map[string]any{"items": out, "count": len(out)}, nil
				},
			},
			{
				Name: "todo_add", Description: "Add an item to the to-do list. Changes the list.", Scopes: []string{"write"},
				InputSchema: map[string]any{
					"type": "object",
					"properties": map[string]any{
						"text": map[string]any{"type": "string", "minLength": 1, "maxLength": 200},
					},
					"required": []any{"text"}, "additionalProperties": false,
				},
				Run: func(actor *string, args map[string]any) (any, error) {
					text, _ := args["text"].(string)
					mu.Lock()
					defer mu.Unlock()
					it := item{"id": len(items) + 1, "text": text, "done": false}
					items = append(items, it)
					return map[string]any{"item": it, "count": len(items)}, nil
				},
			},
			{
				Name: "todo_done", Description: "Mark the item with this id as done. Changes the list.", Scopes: []string{"write"},
				InputSchema: map[string]any{
					"type":       "object",
					"properties": map[string]any{"id": map[string]any{"type": "integer", "minimum": 1}},
					"required":   []any{"id"}, "additionalProperties": false,
				},
				Run: func(actor *string, args map[string]any) (any, error) {
					id, _ := asInt(args["id"])
					mu.Lock()
					defer mu.Unlock()
					for _, v := range items {
						it := v.(item)
						if n, _ := it["id"].(int); int64(n) == id {
							it["done"] = true
							return map[string]any{"item": it}, nil
						}
					}
					return nil, refuse("todo/no-such-item", fmt.Sprintf("no item has id %d", id), nil)
				},
			},
		},
		[]*Resource{{
			URI: "todo://items", Name: "items", Description: "The to-do list as JSON", Mime: "application/json",
			Scopes: []string{"read"},
			Read: func() (any, error) {
				mu.Lock()
				defer mu.Unlock()
				out := make([]any, len(items))
				copy(out, items)
				return map[string]any{"items": out, "count": len(out)}, nil
			},
		}},
	)
}
