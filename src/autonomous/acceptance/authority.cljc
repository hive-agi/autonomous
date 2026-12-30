(ns autonomous.acceptance.authority
  "Project an authority document into per-persona capabilities.

   The document is one EDN map another project releases: `:registry-version`,
   `:schema-version`, `:atomic-capabilities` and `:composites`, a map of
   persona name to the names its composite role holds.
   A persona's capabilities are derived here from that projection \u2014 the
   INTERSECTION of its composite with the atomic capabilities the same document
   declares \u2014 so no member is written down by hand and a system role that
   rides along inside a composite (`\"staff\"`) never reads as a
   capability.

   Pure. Data in, a capability set out.")

(defn capability-name
  "Normalize a capability or persona name from the projection."
  [c]
  (cond
    (string? c) c
    (or (keyword? c) (symbol? c)) (name c)))

(defn- atomic-capabilities [contract]
  (into #{} (keep capability-name) (:atomic-capabilities contract)))

(defn capabilities-of
  "The capabilities `persona` holds in `contract`, or nil when the projection
   has no such persona.

   The composite is authoritative; the atomic set bounds it. Intersecting the
   two is exactly 'what this persona may do', and it is why a role name in the
   composite cannot leak into a capability check."
  [contract persona]
  (when (and contract persona)
    (let [atoms     (atomic-capabilities contract)
          composite (get (:composites contract) (capability-name persona))]
      (when composite
        (into #{} (comp (map capability-name) (filter atoms)) composite)))))

(defn projected?
  "Does `contract` carry the composites a capability question needs? A revision
   anchor alone does not: it says which registry version is pinned, not who may
   do what."
  [contract]
  (boolean (seq (:composites contract))))

(defn granted?
  "Does `persona` hold `capability` in `contract`? False for an unprojected
   contract, an unknown persona, or a capability the composite does not carry."
  [contract persona capability]
  (contains? (or (capabilities-of contract persona) #{}) (capability-name capability)))

(defn format-line
  "The authority identity a plan can print: which registry revision and which
   projection schema answered the capability question. Kept apart from the wire
   line on purpose — a change in who may write must not look like a change in
   what a write is."
  [contract]
  (when contract
    {:authority/id      :authority/contract
     :authority/version (:registry-version contract)
     :authority/schema  (:schema-version contract)}))

(defn defect
  "Check a declared capability against the pinned projection.
   A denial requires a known persona and a named atomic capability."
  [contract {:authority/keys [persona capability expect] :or {expect :granted}}]
  (let [capability (capability-name capability)
        denied? (= :denied expect)
        held (capabilities-of contract persona)
        reason (cond
                 (not (contains? #{:granted :denied} expect)) :invalid-authority-expectation
                 (nil? contract) :no-authority-anchor
                 (not (projected? contract)) :no-authority-projection
                 (nil? held) :unknown-persona
                 (and denied? (not (contains? (atomic-capabilities contract) capability)))
                 :unknown-capability
                 (contains? held capability) (when denied? :unexpected-grant)
                 :else (when-not denied? :not-granted))]
    (when reason
      (cond-> {:reason reason :want {:persona persona :capability capability}}
        (= :invalid-authority-expectation reason) (assoc :authority/expect expect)
        (= :no-authority-projection reason) (assoc :pinned (:contract/version contract))
        (= :unknown-persona reason) (assoc :known (vec (sort (map str (keys (:composites contract))))))
        (contains? #{:unexpected-grant :not-granted} reason) (assoc :held (vec (sort held)))))))
