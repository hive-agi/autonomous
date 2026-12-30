package main

import (
	"encoding/json"
	"fmt"
	"math"
	"net/http"
	"strings"
	"sync"
	"testing"
)

// ask sends one Request as JSON and decodes the Answer.
func ask(t *testing.T, h http.Handler, body string) map[string]any {
	t.Helper()
	rec := post(t, h, "secret", body, nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("%s: status %d, body %s", body, rec.Code, rec.Body.String())
	}
	var got map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("%s: %v", body, err)
	}
	return got
}

func errorType(answer map[string]any) string {
	e, _ := answer["error"].(map[string]any)
	s, _ := e["type"].(string)
	return s
}

func TestALeaseGoesByReadOnlyHintAlone(t *testing.T) {
	h := NewHTTPHandler(kitRuntime(), "secret")
	ask(t, h, `{"op":"lease","actor":"ada","scopes":["write"]}`)
	if got := errorType(ask(t, h, `{"op":"call","tool":"kit_count","args":{"by":1},"actor":"eve"}`)); got != "leased" {
		t.Errorf("a tool that changes something under scope read: %q, want leased", got)
	}
	if got := ask(t, h, `{"op":"call","tool":"kit_admin","actor":"eve","scopes":["kit/danger"]}`); got["ok"] == nil {
		t.Errorf("a read-only tool under another scope is held up: %v", got)
	}
}

func TestReleaseNeedsNoScopeAndSaysTheSame(t *testing.T) {
	h := NewHTTPHandler(kitRuntime(), "secret")
	ask(t, h, `{"op":"lease","actor":"ada","scopes":["write"]}`)
	for _, actor := range []string{"eve", "ada", "ada"} {
		got := ask(t, h, fmt.Sprintf(`{"op":"release","actor":%q,"scopes":[]}`, actor))
		if ok, _ := got["ok"].(map[string]any); ok["released"] != true {
			t.Errorf("release by %s: %v", actor, got)
		}
		if held := bobIsHeldUp(t, h); held != (actor == "eve") {
			t.Fatalf("after release by %s the lease is held: %v", actor, held)
		}
	}
}

func bobIsHeldUp(t *testing.T, h http.Handler) bool {
	t.Helper()
	return errorType(ask(t, h, `{"op":"call","tool":"kit_set","args":{"value":"x"},"actor":"bob","scopes":["write"]}`)) == "leased"
}

func TestAResultThatIsNoJSONIsStillAnswered(t *testing.T) {
	broken := &Tool{Name: "broken", InputSchema: map[string]any{"type": "object"}, Scopes: []string{"read"},
		Run: func(*string, map[string]any) (any, error) { return math.NaN(), nil }}
	h := NewHTTPHandler(NewRuntime(AppInfo{}, 1, []*Tool{broken}, nil), "secret")
	if got := errorType(ask(t, h, `{"op":"call","tool":"broken"}`)); got != "tool-threw" {
		t.Errorf("%q, want tool-threw", got)
	}
}

func TestAnAnonymousCallBelongsToItsSession(t *testing.T) {
	h := NewHTTPHandler(kitRuntime(), "secret")
	id, _ := ask(t, h, `{"op":"call","tool":"kit_slow","session":"s-1"}`)["pending"].(string)
	if got := errorType(ask(t, h, fmt.Sprintf(`{"op":"poll","id":%q,"session":"s-2"}`, id))); got != "not-owner" {
		t.Errorf("another session: %q, want not-owner", got)
	}
	if got := ask(t, h, fmt.Sprintf(`{"op":"poll","id":%q,"session":"s-1"}`, id)); got["error"] != nil {
		t.Errorf("its own session: %v", got)
	}
}

func TestAnEmptyActorNameIsNoName(t *testing.T) {
	h := NewHTTPHandler(kitRuntime(), "secret")
	id, _ := ask(t, h, `{"op":"call","tool":"kit_slow","actor":"","session":"s-1"}`)["pending"].(string)
	if got := errorType(ask(t, h, fmt.Sprintf(`{"op":"poll","id":%q,"actor":"","session":"s-2"}`, id))); got != "not-owner" {
		t.Errorf("an empty name in another session: %q, want not-owner", got)
	}
	if got := ask(t, h, fmt.Sprintf(`{"op":"poll","id":%q,"session":"s-1"}`, id)); got["error"] != nil {
		t.Errorf("nobody in its own session: %v", got)
	}
	if got := errorType(ask(t, h, `{"op":"lease","actor":"","scopes":["write"]}`)); got != "forbidden" {
		t.Errorf("a lease for an empty name: %q, want forbidden", got)
	}
}

func TestHTTPRefusalsNameTheirType(t *testing.T) {
	h := NewHTTPHandler(kitRuntime(), "secret")
	if rec := post(t, h, "wrong", `{}`, nil); !strings.Contains(rec.Body.String(), `"auth/unauthorized"`) {
		t.Errorf("wrong token: %s", rec.Body)
	}
	if rec := post(t, h, "secret", `{}`, map[string]string{"Origin": "https://ev.il"}); !strings.Contains(rec.Body.String(), `"auth/forbidden"`) {
		t.Errorf("origin: %s", rec.Body)
	}
}

func TestOneCallerCannotPushOutAnothersAnswers(t *testing.T) {
	rt := kitRuntime()
	ada, eve := "ada", "eve"
	first := rt.newPending(owner{actor: &ada}, "t")
	for i := 0; i < 2*pendingKeep; i++ {
		rt.newPending(owner{actor: &eve}, "t")
	}
	if len(rt.pendings) != pendingKeep {
		t.Errorf("%d answers are kept, want %d", len(rt.pendings), pendingKeep)
	}
	if rt.pendings[first] == nil {
		t.Error("ada's one answer went to make room for eve's")
	}
}

func TestASchemaThatCannotBeCheckedIsRefusedWhenDeclared(t *testing.T) {
	for _, schema := range []map[string]any{
		{"type": "object", "properties": map[string]any{"a": map[string]any{"multipleOf": 2}}},
		{"type": "object", "properties": map[string]any{"a": map[string]any{"pattern": "("}}},
		{"type": "array"},
	} {
		func() {
			defer func() {
				if recover() == nil {
					t.Errorf("%v was accepted", schema)
				}
			}()
			NewRuntime(AppInfo{}, 1, []*Tool{{Name: "a", InputSchema: schema}}, nil)
		}()
	}
}

func TestTheTodoListIsReadWhileItChanges(t *testing.T) {
	h := NewHTTPHandler(todoRuntime(), "secret")
	ask(t, h, `{"op":"call","tool":"todo_add","args":{"text":"milk"},"scopes":["write"]}`)
	var wg sync.WaitGroup
	for w := 0; w < 8; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 200; i++ {
				post(t, h, "secret", `{"op":"call","tool":"todo_list"}`, nil)
				post(t, h, "secret", `{"op":"call","tool":"todo_done","args":{"id":1},"scopes":["write"]}`, nil)
			}
		}()
	}
	wg.Wait()
}
