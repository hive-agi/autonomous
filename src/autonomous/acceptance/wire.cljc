(ns autonomous.acceptance.wire
  "Project a domain spec's DECLARED wire into the operation inventory a
   binding is checked against.

   The authority here is an artifact another repository generates and releases
   \u2014 `funeraria.domain.generated.reference`, `:domain/id :reference/v1`,
   `:domain/version \"0.1.0\"`. It is READ (autonomous.acceptance.artifact) and
   projected here; it is never transcribed. That distinction is the whole
   point of this namespace: a fixture that lists an operation the artifact does
   not export makes a generated case assert a wire that does not exist, and the
   plan then measures a fabricated contract.

   Pure: a spec map in, an inventory out, so the same projection is what a
   ClojureScript build and a JVM run compute."
  (:require [clojure.string :as str]))

(defn operations-of
  "Every qualified operation the spec DECLARES, as a set.

   The generated `:operations` map is namespace-mapped (`#:reference.v1{...}`),
   so its keys already carry the domain namespace: `:reference.v1/get-group`.
   Nothing is inferred from a type, a field or a doc string."
  [spec]
  (into #{} (keys (:operations spec))))

(defn inventory
  "The wire a spec declares: identity, version, intake format, provenance and
   the operation set a binding may name.

   `:wire/format` states how the artifact was READ (a `def spec` EDN form in a
   `.cljc` file), which is a fact about the intake. It makes no claim about a
   transport: this projection says what operations exist, never over which verb
   or path \u2014 those belong to a served-route document."
  [spec]
  (let [meta (:metadata spec)]
    {:wire/id         (:domain/id spec)
     :wire/version    (:domain/version spec)
     :wire/format     :domain-spec/edn
     :wire/source     (:source meta)
     :wire/files      (vec (:proto/files meta))
     :wire/operations (operations-of spec)}))

(defn declared?
  "Does inventory `inv` declare `op`? An absent inventory declares nothing,
   which callers must distinguish from an empty one \u2014 see `anchored?`."
  [inv op]
  (boolean (and inv op (contains? (:wire/operations inv) op))))

(defn anchored?
  "Is `inv` an intake, or nil? nil is the legacy caller: no wire anchor was
   supplied, so wire membership is not a rule that can be applied."
  [inv]
  (some? inv))

(defn undeclared
  "The members of `ops` the inventory does not declare, in the order given."
  [inv ops]
  (into [] (remove #(declared? inv %)) ops))

(defn describe
  "One line naming what the inventory is, for a refusal message."
  [inv]
  (when inv
    (str (pr-str (:wire/id inv)) " v" (:wire/version inv)
         " (" (count (:wire/operations inv)) " declared operations)")))

(defn format-line
  "The intake identity a plan can print: where the wire came from and what it
   is. Independence of revision is what lets a reader tell a wire change from
   an authority change."
  [inv]
  (when inv
    {:wire/id      (:wire/id inv)
     :wire/version (:wire/version inv)
     :wire/format  (:wire/format inv)
     :wire/source  (:wire/source inv)}))

(defn- qualified-name
  "The printed name of `k` without a leading colon: `:reference.v1/get-group`
   reads as \"reference.v1/get-group\", which is what a Proto RPC is called in
   the document that declares it."
  [k]
  (let [s (str k)]
    (if (str/starts-with? s ":") (subs s 1) s)))

(defn readable-set
  "The declared operations, sorted, as strings \u2014 the shape a refusal carries
   so an operator can read the gap without diffing a file."
  [inv]
  (vec (sort (map qualified-name (:wire/operations inv)))))
