(ns autonomous.acceptance.artifact
  "Read a released artifact as DATA, verify its identity, and project it.

   Two artifacts matter to this compiler and both are somebody else's output:

     - a generated DomainSpec (`.cljc`, `(ns X)` then `(def spec <edn>)`)
     - an authz-contract projection (`.edn`, one bare map)

   Neither is required as a namespace and neither is transcribed here. The
   spec is READ out of its source file exactly as `hive-domain.module/read-spec`
   reads it: a form at a time with `*read-eval*` bound to false, so a generated
   artifact can never execute anything in the process that audits it.

   No path is baked in. A caller supplies one, so a development checkout path
   never reaches production: an application points this at whatever copy of the
   artifact it ships, and a test points it at the released one.

   Boundary. Answers `autonomous.domain.answer`: {:ok value} or a refusal."
  (:require [autonomous.domain.answer :as answer]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io PushbackReader]
           [java.security MessageDigest]))

(defn- eof [] ::eof)

(defn- read-forms
  "Every form in file `f`, read as data with eval disabled."
  [f]
  (binding [*read-eval* false]
    (with-open [r (PushbackReader. (io/reader f))]
      (loop [acc []]
        (let [form (read {:eof (eof)} r)]
          (if (= (eof) form) acc (recur (conj acc form))))))))

(defn- def-spec
  "The value of the `(def spec <edn>)` form among `forms`, or nil."
  [forms]
  (some (fn [form]
          (when (and (seq? form) (= 'def (first form)) (= 'spec (second form)))
            (last form)))
        forms))

(defn- forms-of
  "Ok of every form in file `f`, or the refusal reading it earns."
  [f]
  (try
    (answer/ok (read-forms f))
    (catch Exception e
      (answer/refusal :artifact/unreadable
                      (str "cannot read " (str f) ": " (ex-message e))
                      {:path (str f)}))))

(defn- spec-of-path
  "Ok of the `(def spec ...)` value among `forms`, or the refusal a generated
   file with no spec form earns."
  [path forms]
  (if-let [s (def-spec forms)]
    (answer/ok s)
    (answer/refusal :artifact/no-spec
                    (str "the emitted file has no def-spec form: " path)
                    {:path path})))

(defn read-spec
  "Ok of the `spec` value in the generated DomainSpec file at `path`.

   Refuses :artifact/missing, :artifact/unreadable, :artifact/no-spec \u2014 a
   generated file whose shape changed is a refusal, never an empty spec that
   would make every operation look undeclared."
  [path]
  (let [f (io/file path)]
    (cond
      (str/blank? (str path))
      (answer/refusal :artifact/missing "no artifact path was supplied" {})

      (not (.isFile f))
      (answer/refusal :artifact/missing
                      (str "no generated artifact at " (str f))
                      {:path (str f)})

      :else
      (answer/bind (forms-of f) (partial spec-of-path (str f))))))

(defn read-edn
  "Ok of the single EDN value in file `path` (an authz-contract projection is
   one bare map). Same no-eval rule."
  [path]
  (let [f (io/file path)]
    (cond
      (str/blank? (str path))
      (answer/refusal :artifact/missing "no artifact path was supplied" {})

      (not (.isFile f))
      (answer/refusal :artifact/missing (str "no artifact at " (str f)) {:path (str f)})

      :else
      (try
        (binding [*read-eval* false]
          (with-open [r (PushbackReader. (io/reader f))]
            (answer/ok (read {:eof (eof)} r))))
        (catch Exception e
          (answer/refusal :artifact/unreadable
                          (str "cannot read " (str f) ": " (ex-message e))
                          {:path (str f)}))))))

(defn sha256
  "Lower-case hex SHA-256 of the bytes of file `path`, or nil."
  [path]
  (let [f (io/file path)]
    (when (.isFile f)
      (let [d (MessageDigest/getInstance "SHA-256")]
        (with-open [in (io/input-stream f)]
          (let [buf (byte-array 65536)]
            (loop []
              (let [n (.read in buf)]
                (when (pos? n) (.update d buf 0 n) (recur))))))
        (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest d)))))))

(defn verify
  "Ok of `value` when the artifact at `path` matches the identity `pin` names,
   or a refusal naming the field that drifted.

   `pin` is {:artifact/sha256 \u2026 :artifact/wire-id \u2026
             :artifact/wire-version \u2026}, every key optional. A pin is how a
   checkout difference becomes a named refusal instead of a silent re-baseline:
   the wrong artifact is a different contract, not a new normal.

   The identity fields are read from `value` by `id-of` \u2014 supplied by the
   caller, because a DomainSpec keeps them at :domain/* and an authz projection
   at :contract/*."
  [path pin value id-of]
  ;; the pin's keys are read into DIFFERENTLY named locals: destructuring
  ;; :artifact/sha256 into a local called `sha256` shadows the digest function
  ;; of that name, and the pin's hex string is then called as one.
  (let [want-digest  (:artifact/sha256 pin)
        want-id      (:artifact/wire-id pin)
        want-version (:artifact/wire-version pin)
        actual       (sha256 path)
        {:keys [id version]} (id-of value)]
    (cond
      (and want-digest (not= want-digest actual))
      (answer/refusal :artifact/drift
                      (str "artifact digest drifted: expected " want-digest
                           ", found " (or actual "nothing"))
                      {:artifact/sha256 {:want want-digest :got actual} :path (str path)})

      (and want-id (not= want-id id))
      (answer/refusal :artifact/drift
                      (str "artifact declares " (pr-str id) ", not " (pr-str want-id))
                      {:artifact/wire-id {:want want-id :got id} :path (str path)})

      (and want-version (not= want-version version))
      (answer/refusal :artifact/drift
                      (str "artifact declares version " (pr-str version)
                           ", not " (pr-str want-version))
                      {:artifact/wire-version {:want want-version :got version}
                       :path (str path)})

      :else (answer/ok value))))

(defn domain-id-of
  "Identity of a generated DomainSpec."
  [spec]
  {:id (:domain/id spec) :version (:domain/version spec)})

(defn contract-id-of
  "Identity of an authz-contract projection."
  [contract]
  {:id :authz/contract :version (:registry-version contract)})
