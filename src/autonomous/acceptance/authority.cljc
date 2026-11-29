(ns autonomous.acceptance.authority
  "Project an authz-contract projection into per-persona capabilities.

   The authority is `libs/auth-contract/resources/authz_contract/contract.edn`,
   the kcctl projection of `terraform/keycloak-terraform/services/registry.yaml`.
   A persona's capabilities are derived here from that projection \u2014 the
   INTERSECTION of its composite with the atomic capabilities the same document
   declares \u2014 so no member is written down by hand and a system role that
   rides along inside a composite (`\"funcionario\"`) never reads as a
   capability.

   Pure. Data in, a capability set out.")

(defn capability-name
  "The bare name of capability `c`, which a projection may spell as the string
   `\"WRITE_REFERENCE\"` or as the keyword `:perm/WRITE_REFERENCE`. Comparing
   names is what lets both spellings denote the same authority instead of
   silently denoting nothing."
  [c]
  (when (some? c) (name c)))

(defn capabilities-of
  "The capabilities `persona` holds in `contract`, or nil when the projection
   has no such persona.

   The composite is authoritative; the atomic set bounds it. Intersecting the
   two is exactly 'what this persona may do', and it is why a role name in the
   composite cannot leak into a capability check."
  [contract persona]
  (when (and contract persona)
    (let [atoms     (into #{} (map capability-name) (:atomic-capabilities contract))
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
    {:authority/id      :authz/contract
     :authority/version (:registry-version contract)
     :authority/schema  (:schema-version contract)}))

(defn defect
  "Why the authority cannot discharge a declared requirement, or nil when it
   can. Each reason is distinguishable, because 'no projection' and 'not
   granted' are different repairs."
  [contract {:authority/keys [persona capability]}]
  (cond
    (nil? contract)              {:reason :no-authority-anchor
                                  :want {:persona persona :capability (capability-name capability)}}
    (not (projected? contract))  {:reason :no-authority-projection
                                  :want {:persona persona :capability (capability-name capability)}
                                  :pinned (:contract/version contract)}
    (nil? (capabilities-of contract persona))
    {:reason :unknown-persona
     :want {:persona persona :capability (capability-name capability)}
     :known (vec (sort (map str (keys (:composites contract)))))}
    (not (granted? contract persona capability))
    {:reason :not-granted
     :want {:persona persona :capability (capability-name capability)}
     :held (vec (sort (capabilities-of contract persona)))}))
