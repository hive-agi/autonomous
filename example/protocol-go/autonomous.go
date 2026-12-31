// Package main implements the autonomous protocol version 1 over HTTP using
// only the Go standard library.
package main

import (
	"bytes"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"mime"
	"net/http"
	"reflect"
	"regexp"
	"strings"
	"sync"
	"time"
)

// Refusal is an error answer the application or the runtime chooses.
type Refusal struct {
	Type    string
	Message string
	Data    any
}

func (r *Refusal) Error() string { return r.Message }

func refuse(typ, msg string, data any) *Refusal {
	return &Refusal{Type: typ, Message: msg, Data: data}
}

// AppInfo is what the manifest says about the application.
type AppInfo struct {
	Name        string
	Description string
	Version     string
}

// Tool is one declared tool and its handler.
type Tool struct {
	Name         string
	Title        string
	Description  string
	InputSchema  map[string]any
	OutputSchema map[string]any
	Annotations  map[string]any
	Scopes       []string
	Async        bool
	Run          func(actor *string, args map[string]any) (any, error)
}

// Resource is one declared resource and its reader.
type Resource struct {
	URI         string
	Name        string
	Description string
	Mime        string
	Scopes      []string
	Read        func() (any, error)
}

// owner is whose a pending answer is: the actor's, or, for a call without
// one, the session's.
type owner struct {
	actor   *string
	session *string
}

// key is equal for two owners exactly when they are the same.
func (o owner) key() string {
	if o.actor != nil {
		return "actor " + *o.actor
	}
	if o.session != nil {
		return "session " + *o.session
	}
	return ""
}

type pendingCall struct {
	owner     string
	number    int
	tool      string
	done      bool
	ans       map[string]any
	settledAt int64
}

// Runtime holds the declared tools, the journal, pending calls and the lease.
type Runtime struct {
	App       AppInfo
	Version   int
	Tools     []*Tool
	Resources []*Resource
	Now       func() time.Time

	mu          sync.Mutex
	seq         int
	epoch       int64
	entries     []map[string]any
	pendings    map[string]*pendingCall
	leaseActor  *string
	leaseUntil  int64
	nextPending int
	toolByName  map[string]*Tool
	rescByURI   map[string]*Resource
}

const (
	journalKeep = 500
	settledKeep = 10 * time.Minute
	pendingKeep = 1000
	maxBody     = 4 << 20
	maxLeaseMS  = 300000
	defLeaseMS  = 60000
)

// NewRuntime builds a runtime whose manifest version is version. It panics
// when a tool's input schema has a keyword that calls could not be held to.
func NewRuntime(app AppInfo, version int, tools []*Tool, resources []*Resource) *Runtime {
	if version < 1 {
		version = 1
	}
	rt := &Runtime{
		App:        app,
		Version:    version,
		Tools:      tools,
		Resources:  resources,
		epoch:      time.Now().UnixMilli(),
		pendings:   map[string]*pendingCall{},
		toolByName: map[string]*Tool{},
		rescByURI:  map[string]*Resource{},
	}
	for _, t := range tools {
		if err := checkInputSchema(t.InputSchema); err != nil {
			panic(fmt.Sprintf("tool %s: %v", t.Name, err))
		}
		rt.toolByName[t.Name] = t
	}
	for _, r := range resources {
		rt.rescByURI[r.URI] = r
	}
	return rt
}

func (rt *Runtime) nowMillis() int64 {
	if rt.Now != nil {
		return rt.Now().UnixMilli()
	}
	return time.Now().UnixMilli()
}

func effectiveScopes(t *Tool) []string {
	if len(t.Scopes) > 0 {
		return t.Scopes
	}
	if ro, _ := t.Annotations["readOnlyHint"].(bool); ro {
		return []string{"read"}
	}
	return []string{"write"}
}

func resourceScopes(r *Resource) []string {
	if len(r.Scopes) > 0 {
		return r.Scopes
	}
	return []string{"read"}
}

func readOnly(t *Tool) bool {
	ro, _ := t.Annotations["readOnlyHint"].(bool)
	return ro
}

func hasScope(scopes []string, want string) bool {
	for _, s := range scopes {
		if s == "admin" || s == want {
			return true
		}
	}
	return false
}

func covers(scopes, needed []string) bool {
	for _, n := range needed {
		if !hasScope(scopes, n) {
			return false
		}
	}
	return true
}

func sameActor(a, b *string) bool {
	if a == nil || b == nil {
		return a == nil && b == nil
	}
	return *a == *b
}

func cloneActor(a *string) *string {
	if a == nil {
		return nil
	}
	s := *a
	return &s
}

func okAnswer(v any) map[string]any {
	return map[string]any{"ok": v}
}

func errAnswer(typ, msg string) map[string]any {
	return map[string]any{"error": map[string]any{"type": typ, "message": msg}}
}

func refusalAnswer(r *Refusal) map[string]any {
	e := map[string]any{"type": r.Type, "message": r.Message}
	if r.Data != nil {
		e["data"] = r.Data
	}
	return map[string]any{"error": e}
}

// requestString is the string under key, nil when it is absent or null.
func requestString(req map[string]any, key string) (*string, bool) {
	v, present := req[key]
	if !present || v == nil {
		return nil, true
	}
	s, ok := v.(string)
	if !ok {
		return nil, false
	}
	return &s, true
}

// requestActor is who asks, nil for nobody: an empty name is no name.
func requestActor(req map[string]any) (*string, bool) {
	actor, ok := requestString(req, "actor")
	if actor != nil && *actor == "" {
		return nil, ok
	}
	return actor, ok
}

func requestScopes(req map[string]any) ([]string, bool) {
	v, present := req["scopes"]
	if !present || v == nil {
		return []string{"read"}, true
	}
	arr, ok := v.([]any)
	if !ok {
		return nil, false
	}
	out := make([]string, 0, len(arr))
	for _, x := range arr {
		s, ok := x.(string)
		if !ok {
			return nil, false
		}
		out = append(out, s)
	}
	return out, true
}

// HandleRequest answers one Request, which must be a decoded JSON object.
func (rt *Runtime) HandleRequest(req map[string]any) map[string]any {
	actor, ok := requestActor(req)
	if !ok {
		return errAnswer("bad-request", "actor must be a string or null")
	}
	session, ok := requestString(req, "session")
	if !ok {
		return errAnswer("bad-request", "session must be a string or null")
	}
	asker := owner{actor: actor, session: session}
	scopes, ok := requestScopes(req)
	if !ok {
		return errAnswer("bad-request", "scopes must be an array of strings")
	}
	op, ok := req["op"].(string)
	if !ok {
		return errAnswer("bad-request", "request needs a string op")
	}
	switch op {
	case "ping":
		return okAnswer(map[string]any{"pong": true, "protocol": 1, "version": rt.Version})
	case "manifest":
		return rt.handleManifest(scopes)
	case "call":
		return rt.handleCall(req, asker, scopes)
	case "read":
		return rt.handleRead(req, scopes)
	case "poll":
		return rt.handlePoll(req, asker)
	case "journal":
		return rt.handleJournal(req, scopes)
	case "lease":
		return rt.handleLease(req, actor, scopes)
	case "release":
		return rt.handleRelease(actor)
	default:
		return errAnswer("unknown-op", fmt.Sprintf("op %q is not supported", op))
	}
}

func (rt *Runtime) handleManifest(scopes []string) map[string]any {
	tools := []any{}
	for _, t := range rt.Tools {
		if !covers(scopes, effectiveScopes(t)) {
			continue
		}
		m := map[string]any{
			"name":         t.Name,
			"description":  t.Description,
			"input-schema": t.InputSchema,
			"scopes":       effectiveScopes(t),
		}
		if t.Title != "" {
			m["title"] = t.Title
		}
		if t.OutputSchema != nil {
			m["output-schema"] = t.OutputSchema
		}
		if len(t.Annotations) > 0 {
			m["annotations"] = t.Annotations
		}
		tools = append(tools, m)
	}
	resources := []any{}
	for _, r := range rt.Resources {
		if !covers(scopes, resourceScopes(r)) {
			continue
		}
		m := map[string]any{"uri": r.URI, "name": r.Name}
		if r.Description != "" {
			m["description"] = r.Description
		}
		if r.Mime != "" {
			m["mime"] = r.Mime
		}
		resources = append(resources, m)
	}
	app := map[string]any{"name": rt.App.Name, "description": rt.App.Description, "version": rt.App.Version}
	return okAnswer(map[string]any{
		"protocol":  1,
		"version":   rt.Version,
		"app":       app,
		"tools":     tools,
		"resources": resources,
	})
}

func (rt *Runtime) handleCall(req map[string]any, asker owner, scopes []string) map[string]any {
	start := rt.nowMillis()
	actor := asker.actor
	name, ok := req["tool"].(string)
	if !ok || name == "" {
		return errAnswer("bad-request", "a call needs a string tool")
	}
	record := func(outcome string, extra map[string]any) {
		fields := map[string]any{"tool": name, "outcome": outcome, "ms": rt.nowMillis() - start}
		for k, v := range extra {
			fields[k] = v
		}
		rt.addJournal("autonomous/call", actor, fields)
	}
	t := rt.toolByName[name]
	if t == nil {
		record("unknown-tool", nil)
		return errAnswer("unknown-tool", fmt.Sprintf("no tool named %q is declared", name))
	}
	if !covers(scopes, effectiveScopes(t)) {
		record("forbidden", nil)
		return errAnswer("forbidden", fmt.Sprintf("tool %s needs scopes %s", name, strings.Join(effectiveScopes(t), ", ")))
	}
	if !readOnly(t) {
		if holder, until, held := rt.activeLease(); held && !sameActor(holder, actor) {
			record("leased", nil)
			msg := fmt.Sprintf("another actor holds the write lease until %d", until)
			return map[string]any{"error": map[string]any{"type": "leased", "message": msg, "data": map[string]any{"until": until}}}
		}
	}
	args := map[string]any{}
	if v, present := req["args"]; present && v != nil {
		m, ok := v.(map[string]any)
		if !ok {
			record("invalid-args", nil)
			return errAnswer("invalid-args", "args must be an object")
		}
		args = m
	}
	if msg := validateSchema(t.InputSchema, args, "args"); msg != "" {
		record("invalid-args", nil)
		return errAnswer("invalid-args", msg)
	}
	if t.Async {
		id := rt.newPending(asker, name)
		record("pending", map[string]any{"pending": id})
		go rt.runPending(id, t, cloneActor(actor), args, start)
		return map[string]any{"pending": id}
	}
	res, rf := safeRun(t, actor, args)
	if rf != nil {
		record(rf.Type, nil)
		return refusalAnswer(rf)
	}
	record("ok", nil)
	return okAnswer(res)
}

func safeRun(t *Tool, actor *string, args map[string]any) (res any, rf *Refusal) {
	defer func() {
		if p := recover(); p != nil {
			res = nil
			rf = refuse("tool-threw", fmt.Sprintf("tool %s failed: %v", t.Name, p), nil)
		}
	}()
	v, err := t.Run(actor, args)
	if err != nil {
		var own *Refusal
		if errors.As(err, &own) {
			return nil, own
		}
		return nil, refuse("tool-threw", fmt.Sprintf("tool %s failed: %v", t.Name, err), nil)
	}
	return v, nil
}

func (rt *Runtime) newPending(asker owner, tool string) string {
	rt.mu.Lock()
	defer rt.mu.Unlock()
	rt.expirePendingsLocked(rt.nowMillis())
	rt.nextPending++
	id := fmt.Sprintf("p-%d", rt.nextPending)
	rt.pendings[id] = &pendingCall{owner: asker.key(), number: rt.nextPending, tool: tool}
	if len(rt.pendings) > pendingKeep {
		rt.dropPendingLocked(asker.key())
	}
	return id
}

// dropPendingLocked makes room for the call caller just made. The oldest
// answer goes of whoever holds the most, of caller when others hold as many,
// and of everybody when each holds one.
func (rt *Runtime) dropPendingLocked(caller string) {
	held := map[string]int{}
	for _, p := range rt.pendings {
		held[p.owner]++
	}
	most := caller
	for who, n := range held {
		if n > held[most] {
			most = who
		}
	}
	oldest := ""
	for id, p := range rt.pendings {
		theirs := p.owner == most || held[most] == 1
		if theirs && (oldest == "" || p.number < rt.pendings[oldest].number) {
			oldest = id
		}
	}
	delete(rt.pendings, oldest)
}

func (rt *Runtime) runPending(id string, t *Tool, actor *string, args map[string]any, start int64) {
	res, rf := safeRun(t, actor, args)
	outcome := "ok"
	ans := okAnswer(res)
	if rf != nil {
		outcome = rf.Type
		ans = refusalAnswer(rf)
	}
	now := rt.nowMillis()
	rt.mu.Lock()
	if p := rt.pendings[id]; p != nil {
		p.done = true
		p.ans = ans
		p.settledAt = now
	}
	rt.mu.Unlock()
	rt.addJournal("autonomous/settled", actor, map[string]any{
		"pending": id,
		"tool":    t.Name,
		"outcome": outcome,
		"ms":      now - start,
	})
}

func (rt *Runtime) expirePendingsLocked(now int64) {
	cutoff := now - settledKeep.Milliseconds()
	for id, p := range rt.pendings {
		if p.done && p.settledAt <= cutoff {
			delete(rt.pendings, id)
		}
	}
}

func (rt *Runtime) handlePoll(req map[string]any, asker owner) map[string]any {
	id, ok := req["id"].(string)
	if !ok || id == "" {
		return errAnswer("bad-request", "poll needs a string id")
	}
	rt.mu.Lock()
	rt.expirePendingsLocked(rt.nowMillis())
	p := rt.pendings[id]
	if p == nil {
		rt.mu.Unlock()
		return errAnswer("unknown-pending", fmt.Sprintf("no pending call has id %q", id))
	}
	if p.owner != asker.key() {
		rt.mu.Unlock()
		return errAnswer("not-owner", "this pending answer belongs to another caller")
	}
	if !p.done {
		rt.mu.Unlock()
		return map[string]any{"pending": id}
	}
	ans := p.ans
	delete(rt.pendings, id)
	rt.mu.Unlock()
	return ans
}

func (rt *Runtime) handleRead(req map[string]any, scopes []string) map[string]any {
	uri, ok := req["uri"].(string)
	if !ok || uri == "" {
		return errAnswer("bad-request", "read needs a string uri")
	}
	r := rt.rescByURI[uri]
	if r == nil {
		return errAnswer("unknown-resource", fmt.Sprintf("no resource at %q is declared", uri))
	}
	if !covers(scopes, resourceScopes(r)) {
		return errAnswer("forbidden", fmt.Sprintf("resource %s needs scopes %s", uri, strings.Join(resourceScopes(r), ", ")))
	}
	val, rf := safeRead(r)
	if rf != nil {
		return refusalAnswer(rf)
	}
	m := r.Mime
	if m == "" {
		m = "application/json"
	}
	return okAnswer(map[string]any{"uri": r.URI, "mime": m, "value": val})
}

func safeRead(r *Resource) (val any, rf *Refusal) {
	defer func() {
		if p := recover(); p != nil {
			val = nil
			rf = refuse("tool-threw", fmt.Sprintf("reading %s failed: %v", r.URI, p), nil)
		}
	}()
	v, err := r.Read()
	if err != nil {
		var own *Refusal
		if errors.As(err, &own) {
			return nil, own
		}
		return nil, refuse("tool-threw", fmt.Sprintf("reading %s failed: %v", r.URI, err), nil)
	}
	return v, nil
}

func (rt *Runtime) handleJournal(req map[string]any, scopes []string) map[string]any {
	if !hasScope(scopes, "read") {
		return errAnswer("forbidden", "journal needs scope read")
	}
	var since int64
	if v, present := req["since"]; present && v != nil {
		n, ok := asInt(v)
		if !ok {
			return errAnswer("bad-request", "since must be an integer")
		}
		since = n
	}
	limit := int64(100)
	if v, present := req["limit"]; present && v != nil {
		n, ok := asInt(v)
		if !ok {
			return errAnswer("bad-request", "limit must be an integer")
		}
		if n < 0 {
			n = 0
		}
		limit = n
	}
	rt.mu.Lock()
	seq := rt.seq
	epoch := rt.epoch
	out := []any{}
	for _, e := range rt.entries {
		s, _ := e["seq"].(int)
		if int64(s) > since && int64(len(out)) < limit {
			out = append(out, e)
		}
	}
	rt.mu.Unlock()
	return okAnswer(map[string]any{"seq": seq, "epoch": epoch, "entries": out})
}

func (rt *Runtime) activeLease() (*string, int64, bool) {
	rt.mu.Lock()
	defer rt.mu.Unlock()
	if rt.leaseActor != nil && rt.leaseUntil > rt.nowMillis() {
		return rt.leaseActor, rt.leaseUntil, true
	}
	return nil, 0, false
}

func (rt *Runtime) handleLease(req map[string]any, actor *string, scopes []string) map[string]any {
	if !hasScope(scopes, "write") {
		return errAnswer("forbidden", "lease needs scope write")
	}
	if actor == nil {
		return errAnswer("forbidden", "a lease needs a named actor")
	}
	ttl := int64(defLeaseMS)
	if v, present := req["ttl-ms"]; present && v != nil {
		n, ok := asInt(v)
		if !ok || n < 1 {
			return errAnswer("bad-request", "ttl-ms must be a positive integer")
		}
		ttl = n
	}
	if ttl > maxLeaseMS {
		ttl = maxLeaseMS
	}
	now := rt.nowMillis()
	rt.mu.Lock()
	if rt.leaseActor != nil && rt.leaseUntil > now && !sameActor(rt.leaseActor, actor) {
		until := rt.leaseUntil
		rt.mu.Unlock()
		return map[string]any{"error": map[string]any{"type": "leased", "message": "another actor holds the write lease", "data": map[string]any{"until": until}}}
	}
	holder := cloneActor(actor)
	rt.leaseActor = holder
	rt.leaseUntil = now + ttl
	until := rt.leaseUntil
	rt.mu.Unlock()
	rt.addJournal("autonomous/lease", actor, map[string]any{"until": until})
	return okAnswer(map[string]any{"actor": *actor, "until": until})
}

func (rt *Runtime) handleRelease(actor *string) map[string]any {
	released := false
	rt.mu.Lock()
	now := rt.nowMillis()
	if rt.leaseActor != nil && sameActor(rt.leaseActor, actor) && rt.leaseUntil > now {
		rt.leaseActor = nil
		rt.leaseUntil = 0
		released = true
	}
	rt.mu.Unlock()
	if released {
		rt.addJournal("autonomous/release", actor, nil)
	}
	return okAnswer(map[string]any{"released": true})
}

// Record adds an entry of the application's own to the journal.
func (rt *Runtime) Record(kind string, actor *string, fields map[string]any) {
	rt.addJournal(kind, actor, fields)
}

func (rt *Runtime) addJournal(kind string, actor *string, fields map[string]any) {
	rt.mu.Lock()
	defer rt.mu.Unlock()
	rt.seq++
	entry := map[string]any{"seq": rt.seq, "at": rt.nowMillis(), "kind": kind}
	if actor == nil {
		entry["actor"] = nil
	} else {
		entry["actor"] = *actor
	}
	for k, v := range fields {
		entry[k] = v
	}
	rt.entries = append(rt.entries, entry)
	if len(rt.entries) > journalKeep {
		rt.entries = rt.entries[len(rt.entries)-journalKeep:]
	}
}

func asInt(v any) (int64, bool) {
	switch n := v.(type) {
	case json.Number:
		if i, err := n.Int64(); err == nil {
			return i, true
		}
		if f, err := n.Float64(); err == nil && f == math.Trunc(f) && f >= math.MinInt64 && f <= math.MaxInt64 {
			return int64(f), true
		}
	case float64:
		if n == math.Trunc(n) && !math.IsInf(n, 0) && n >= math.MinInt64 && n <= math.MaxInt64 {
			return int64(n), true
		}
	case int:
		return int64(n), true
	case int64:
		return n, true
	}
	return 0, false
}

func asFloat(v any) (float64, bool) {
	switch n := v.(type) {
	case json.Number:
		f, err := n.Float64()
		return f, err == nil
	case float64:
		return n, true
	case int:
		return float64(n), true
	case int64:
		return float64(n), true
	}
	return 0, false
}

func typeMatches(t string, v any) bool {
	switch t {
	case "any":
		return true
	case "null":
		return v == nil
	case "string":
		_, ok := v.(string)
		return ok
	case "boolean":
		_, ok := v.(bool)
		return ok
	case "object":
		_, ok := v.(map[string]any)
		return ok
	case "array":
		_, ok := v.([]any)
		return ok
	case "number":
		_, ok := asFloat(v)
		return ok
	case "integer":
		_, ok := asInt(v)
		return ok
	}
	return true
}

func matchesType(t any, v any) bool {
	switch tt := t.(type) {
	case string:
		return typeMatches(tt, v)
	case []any:
		for _, x := range tt {
			if s, ok := x.(string); ok && typeMatches(s, v) {
				return true
			}
		}
		return false
	}
	return true
}

func valuesEqual(a, b any) bool {
	if fa, ok := asFloat(a); ok {
		if fb, ok := asFloat(b); ok {
			return fa == fb
		}
	}
	if sa, ok := a.(string); ok {
		sb, ok := b.(string)
		return ok && sa == sb
	}
	return reflect.DeepEqual(a, b)
}

// checkInputSchema is an error unless validateSchema can hold a call to all
// of schema, whose type must be object.
func checkInputSchema(schema map[string]any) error {
	if schema["type"] != "object" {
		return errors.New("the type of an input schema must be object")
	}
	return checkSchema(schema, "args")
}

func checkSchema(schema map[string]any, path string) error {
	for keyword, v := range schema {
		if !checkable(keyword, v) {
			return fmt.Errorf("%s: %s %v cannot be checked", path, keyword, v)
		}
	}
	for name, sub := range subschemas(schema) {
		if err := checkSchema(sub, path+name); err != nil {
			return err
		}
	}
	return nil
}

func subschemas(schema map[string]any) map[string]map[string]any {
	subs := map[string]map[string]any{}
	props, _ := schema["properties"].(map[string]any)
	for name, v := range props {
		subs["."+name], _ = v.(map[string]any)
	}
	if items, ok := schema["items"].(map[string]any); ok {
		subs["[]"] = items
	}
	if more, ok := schema["additionalProperties"].(map[string]any); ok {
		subs[".*"] = more
	}
	return subs
}

// checkable tells whether validateSchema acts on keyword with value v, or
// the keyword only describes.
func checkable(keyword string, v any) bool {
	switch keyword {
	case "title", "description", "default", "examples":
		return true
	case "type":
		return knownType(v)
	case "enum":
		_, ok := v.([]any)
		return ok
	case "required":
		names, ok := v.([]any)
		return ok && all(names, func(x any) bool { return typeMatches("string", x) })
	case "properties":
		props, ok := v.(map[string]any)
		for _, p := range props {
			ok = ok && typeMatches("object", p)
		}
		return ok
	case "items":
		return typeMatches("object", v)
	case "additionalProperties":
		return typeMatches("object", v) || typeMatches("boolean", v)
	case "minLength", "maxLength":
		return typeMatches("integer", v)
	case "minimum", "maximum":
		return typeMatches("number", v)
	case "pattern":
		s, ok := v.(string)
		_, err := regexp.Compile(s)
		return ok && err == nil
	}
	return false
}

func knownType(t any) bool {
	if several, ok := t.([]any); ok {
		return all(several, func(x any) bool { _, one := x.(string); return one && knownType(x) })
	}
	name, _ := t.(string)
	return strings.Contains(" null string boolean object array number integer ", " "+name+" ") && name != ""
}

func all(xs []any, holds func(any) bool) bool {
	for _, x := range xs {
		if !holds(x) {
			return false
		}
	}
	return true
}

// validateSchema checks the subset of JSON Schema that tools normally use:
// type, enum, properties, required, additionalProperties, items, minLength,
// maxLength, pattern, minimum and maximum. It returns "" when valid.
func validateSchema(schema map[string]any, value any, path string) string {
	if schema == nil {
		return ""
	}
	if t, present := schema["type"]; present && !matchesType(t, value) {
		return fmt.Sprintf("%s must be of type %v", path, t)
	}
	if enum, ok := schema["enum"].([]any); ok {
		found := false
		for _, e := range enum {
			if valuesEqual(e, value) {
				found = true
				break
			}
		}
		if !found {
			return fmt.Sprintf("%s must be one of %v", path, enum)
		}
	}
	if s, ok := value.(string); ok {
		if n, ok := asInt(schema["minLength"]); ok && int64(len([]rune(s))) < n {
			return fmt.Sprintf("%s must be at least %d characters long", path, n)
		}
		if n, ok := asInt(schema["maxLength"]); ok && int64(len([]rune(s))) > n {
			return fmt.Sprintf("%s must be at most %d characters long", path, n)
		}
		if pat, ok := schema["pattern"].(string); ok {
			if re, err := regexp.Compile(pat); err == nil && !re.MatchString(s) {
				return fmt.Sprintf("%s must match %s", path, pat)
			}
		}
	}
	if num, ok := asFloat(value); ok {
		if min, ok := asFloat(schema["minimum"]); ok && num < min {
			return fmt.Sprintf("%s must be at least %v", path, min)
		}
		if max, ok := asFloat(schema["maximum"]); ok && num > max {
			return fmt.Sprintf("%s must be at most %v", path, max)
		}
	}
	if m, ok := value.(map[string]any); ok {
		if req, ok := schema["required"].([]any); ok {
			for _, r := range req {
				name, ok := r.(string)
				if !ok {
					continue
				}
				if _, present := m[name]; !present {
					return fmt.Sprintf("%s.%s is required", path, name)
				}
			}
		}
		props, _ := schema["properties"].(map[string]any)
		for k, v := range m {
			if props != nil {
				if ps, ok := props[k].(map[string]any); ok {
					if msg := validateSchema(ps, v, path+"."+k); msg != "" {
						return msg
					}
					continue
				}
			}
			if ap, present := schema["additionalProperties"]; present {
				if b, ok := ap.(bool); ok && !b {
					return fmt.Sprintf("%s.%s is not allowed", path, k)
				}
				if ps, ok := ap.(map[string]any); ok {
					if msg := validateSchema(ps, v, path+"."+k); msg != "" {
						return msg
					}
				}
			}
		}
	}
	if arr, ok := value.([]any); ok {
		if items, ok := schema["items"].(map[string]any); ok {
			for i, v := range arr {
				if msg := validateSchema(items, v, fmt.Sprintf("%s[%d]", path, i)); msg != "" {
					return msg
				}
			}
		}
	}
	return ""
}

// NewHTTPHandler is the HTTP transport. token is the only bearer it accepts;
// when token is empty every request is refused.
func NewHTTPHandler(rt *Runtime, token string) http.Handler {
	var tokenHash [32]byte
	if token != "" {
		tokenHash = sha256.Sum256([]byte(token))
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeHTTPError(w, http.StatusMethodNotAllowed, "bad-request", "use POST")
			return
		}
		if len(r.Header.Values("Origin")) > 0 {
			writeHTTPError(w, http.StatusForbidden, "auth/forbidden", "requests with an Origin header are refused")
			return
		}
		mt, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
		if err != nil || !strings.EqualFold(mt, "application/json") {
			writeHTTPError(w, http.StatusUnsupportedMediaType, "bad-request", "content-type must be application/json")
			return
		}
		if !validBearer(r.Header.Get("Authorization"), tokenHash) {
			writeHTTPError(w, http.StatusUnauthorized, "auth/unauthorized", "missing or wrong bearer token")
			return
		}
		body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
		if err != nil {
			var tooBig *http.MaxBytesError
			if errors.As(err, &tooBig) {
				writeHTTPError(w, http.StatusRequestEntityTooLarge, "bad-request", "request body is too large")
				return
			}
			writeHTTPError(w, http.StatusBadRequest, "bad-request", "could not read the request body")
			return
		}
		dec := json.NewDecoder(bytes.NewReader(body))
		dec.UseNumber()
		var raw any
		if err := dec.Decode(&raw); err != nil {
			writeHTTPError(w, http.StatusBadRequest, "bad-request", "body is not JSON")
			return
		}
		var extra any
		if err := dec.Decode(&extra); err != io.EOF {
			writeHTTPError(w, http.StatusBadRequest, "bad-request", "body must hold one JSON value")
			return
		}
		req, isObject := raw.(map[string]any)
		if !isObject {
			writeJSON(w, http.StatusOK, errAnswer("bad-request", "request must be a JSON object"))
			return
		}
		writeJSON(w, http.StatusOK, rt.HandleRequest(req))
	})
}

func validBearer(header string, tokenHash [32]byte) bool {
	if tokenHash == ([32]byte{}) {
		return false
	}
	parts := strings.SplitN(header, " ", 2)
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Bearer") {
		return false
	}
	got := sha256.Sum256([]byte(parts[1]))
	return subtle.ConstantTimeCompare(got[:], tokenHash[:]) == 1
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	body, err := json.Marshal(v)
	if err != nil {
		body, _ = json.Marshal(errAnswer("tool-threw", "the answer is not a JSON value"))
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_, _ = w.Write(append(body, '\n'))
}

func writeHTTPError(w http.ResponseWriter, status int, typ, msg string) {
	writeJSON(w, status, errAnswer(typ, msg))
}
