package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

func post(t *testing.T, h http.Handler, token, body string, headers map[string]string) *httptest.ResponseRecorder {
	t.Helper()
	req := httptest.NewRequest(http.MethodPost, "/autonomous", strings.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	return rec
}

func TestProtocolAndTransport(t *testing.T) {
	rt := kitRuntime()
	h := NewHTTPHandler(rt, "secret")
	check := func(body, want string) map[string]any {
		t.Helper()
		rec := post(t, h, "secret", body, nil)
		if rec.Code != http.StatusOK {
			t.Fatalf("%s: status %d, body %s", body, rec.Code, rec.Body.String())
		}
		var got map[string]any
		if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
			t.Fatalf("%s: %v", body, err)
		}
		b, _ := json.Marshal(got)
		if want != "" && !strings.Contains(string(b), want) {
			t.Fatalf("%s: got %s, want substring %s", body, b, want)
		}
		return got
	}
	check(`{"op":"ping"}`, `"protocol":1`)
	check(`{"op":"manifest"}`, `"autonomous-kit"`)
	check(`{"op":"call","tool":"kit_add","args":{"a":2,"b":40}}`, `"sum":42`)
	check(`{"op":"call","tool":"kit_nope"}`, `"unknown-tool"`)
	check(`{"op":"call","tool":"kit_echo","args":{}}`, `"invalid-args"`)
	check(`{"op":"call","tool":"kit_refuse"}`, `"kit/closed"`)
	check(`{"op":"call","tool":"kit_fail"}`, `"tool-threw"`)
	check(`{"op":"call","tool":"kit_slow"}`, `"pending"`)
	check(`{"op":"read","uri":"kit://note"}`, `"kit://note"`)
	check(`{"op":"journal","limit":5}`, `"entries"`)
	check(`{"op":"lease","ttl-ms":5000,"actor":"ada","scopes":["read","write"]}`, `"ada"`)
	check(`{"op":"release","actor":"ada","scopes":["read","write"]}`, `"released":true`)
	check(`{"op":"nope"}`, `"unknown-op"`)

	// HTTP refusals
	if rec := post(t, h, "", `{"op":"ping"}`, nil); rec.Code != http.StatusUnauthorized {
		t.Fatalf("no token: %d", rec.Code)
	}
	if rec := post(t, h, "wrong", `{"op":"ping"}`, nil); rec.Code != http.StatusUnauthorized {
		t.Fatalf("wrong token: %d", rec.Code)
	}
	if rec := post(t, h, "secret", `{"op":"ping"}`, map[string]string{"Origin": "https://ev.il"}); rec.Code != http.StatusForbidden {
		t.Fatalf("origin: %d", rec.Code)
	}
	if rec := post(t, h, "secret", `{"op":"ping"}`, map[string]string{"Content-Type": "text/plain"}); rec.Code != http.StatusUnsupportedMediaType {
		t.Fatalf("content type: %d", rec.Code)
	}
	if rec := post(t, h, "secret", `{"op":`, nil); rec.Code != http.StatusBadRequest {
		t.Fatalf("bad json: %d", rec.Code)
	}
	get := httptest.NewRequest(http.MethodGet, "/autonomous", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, get)
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("GET: %d", rec.Code)
	}
}

func TestConcurrentCallsAndJournal(t *testing.T) {
	rt := kitRuntime()
	h := NewHTTPHandler(rt, "secret")
	const workers = 24
	const each = 20
	var wg sync.WaitGroup
	errs := make(chan error, workers*each)
	for w := 0; w < workers; w++ {
		wg.Add(1)
		go func(w int) {
			defer wg.Done()
			for i := 0; i < each; i++ {
				body, _ := json.Marshal(map[string]any{
					"op": "call", "tool": "kit_add",
					"args":   map[string]any{"a": w, "b": i},
					"actor":  fmt.Sprintf("w%d", w),
					"scopes": []string{"read", "write"},
				})
				rec := post(t, h, "secret", string(body), nil)
				if rec.Code != 200 {
					errs <- fmt.Errorf("status %d", rec.Code)
					continue
				}
				var got map[string]any
				if err := json.NewDecoder(bytes.NewReader(rec.Body.Bytes())).Decode(&got); err != nil {
					errs <- err
					continue
				}
				okMap, _ := got["ok"].(map[string]any)
				sum, _ := asInt(okMap["sum"])
				if sum != int64(w+i) {
					errs <- fmt.Errorf("w%d i%d: sum %d", w, i, sum)
				}
				// Also read the journal concurrently.
				jrec := post(t, h, "secret", `{"op":"journal","limit":10}`, nil)
				if jrec.Code != 200 {
					errs <- fmt.Errorf("journal status %d", jrec.Code)
				}
			}
		}(w)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatal(err)
	}

	// All calls must be in the journal, in strictly increasing sequence.
	rec := post(t, h, "secret", `{"op":"journal","since":0,"limit":1000}`, nil)
	var page map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &page); err != nil {
		t.Fatal(err)
	}
	okMap := page["ok"].(map[string]any)
	entries := okMap["entries"].([]any)
	if len(entries) != workers*each {
		t.Fatalf("journal has %d entries, want %d", len(entries), workers*each)
	}
	var prev int64
	for _, e := range entries {
		seq, _ := asInt(e.(map[string]any)["seq"])
		if seq <= prev {
			t.Fatalf("seq went backward: %d after %d", seq, prev)
		}
		prev = seq
	}
}

func TestConcurrentLeaseAndPending(t *testing.T) {
	rt := kitRuntime()
	h := NewHTTPHandler(rt, "secret")
	var wg sync.WaitGroup
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			actor := fmt.Sprintf("a%d", i)
			body := fmt.Sprintf(`{"op":"lease","ttl-ms":50,"actor":%q,"scopes":["write"]}`, actor)
			post(t, h, "secret", body, nil)
			post(t, h, "secret", fmt.Sprintf(`{"op":"release","actor":%q,"scopes":["write"]}`, actor), nil)
			rec := post(t, h, "secret", fmt.Sprintf(`{"op":"call","tool":"kit_slow","actor":%q,"scopes":["read"]}`, actor), nil)
			var got map[string]any
			_ = json.Unmarshal(rec.Body.Bytes(), &got)
			if id, ok := got["pending"].(string); ok {
				body, _ := json.Marshal(map[string]any{"op": "poll", "id": id, "actor": actor, "scopes": []string{"read"}})
				post(t, h, "secret", string(body), nil)
			}
		}(i)
	}
	wg.Wait()
}
