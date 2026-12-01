(ns autonomous.acceptance.plan-artifact-test
  "The REAL released artifacts, read as data and held to their pins.

   This namespace is JVM-only (`:require` of a `.clj`, and java.io behind it),
   because it is the intake boundary: it reads the actual generated
   `reference.cljc` and the actual authz-contract projection off disk and
   projects them through the same compiler the portable suite exercises.

   Paths come in as INPUTS, never baked in:

     - `ReferenceArtifact`   the generated DomainSpec at
                             \u2026/funeraria-domain-spec/modules/reference/
                             src-generated/funeraria/domain/generated/reference.cljc
     - `AuthzArtifact`       the authz-contract projection at
                             \u2026/auth-contract/resources/authz_contract/contract.edn

   Nothing here asserts that a handler mutates anything: authorization on the
   backend is a different proof, and this slice claims only what the wire
   DECLARES."
  (:require [autonomous.acceptance.artifact :as artifact]
            [autonomous.acceptance.authority :as authority]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.planos-fixture :as fx]
            [autonomous.acceptance.wire :as wire]
            [autonomous.domain.answer :as answer]
            [clojure.test :refer [deftest is testing]]))

(def wire-path
  (or (System/getenv "PLANOS_REFERENCE_DOMAIN_SPEC")
      (str (System/getProperty "user.home")
           "/PP/funeraria/libs/funeraria-domain-spec/modules/reference/src-generated/funeraria/domain/generated/reference.cljc")))

(def authz-path
  (or (System/getenv "PLANOS_AUTHZ_CONTRACT")
      (str (System/getProperty "user.home")
           "/PP/hive/planos-proof-1017/libs/auth-contract/resources/authz_contract/contract.edn")))

(defn- read-wire
  "The real spec, or a refusal. Verified against the fixture's pin."
  []
  (answer/bind (artifact/read-spec wire-path)
               #(artifact/verify wire-path fx/wire-pin % artifact/domain-id-of)))

(defn read-authz
  []
  (answer/bind (artifact/read-edn authz-path)
               #(artifact/verify authz-path
                                 {:artifact/sha256 (:artifact/sha256 fx/authz-pin)
                                  :artifact/wire-version (:artifact/registry-version fx/authz-pin)}
                                 % artifact/contract-id-of)))

;; -----------------------------------------------------------------------------
;; Intake: the real file is readable as DATA

(deftest the-real-generated-artifact-reads-as-data
  (let [a (read-wire)]
    (is (answer/ok? a) (str "intake refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [spec (:ok a)]
        (testing "identity is what the pin says, read from the file not the pin"
          (is (= :reference/v1 (:domain/id spec)))
          (is (= "0.1.0" (:domain/version spec))))
        (testing "the projection is a data map with no functions in it"
          (is (map? (:types spec)))
          (is (map? (:operations spec)))
          (is (every? keyword? (wire/operations-of spec))))
        (testing "provenance comes from the artifact's own metadata"
          (is (= :protobuf (get-in spec [:metadata :source])))
          (is (= ["reference/v1/reference.proto"
                  "reference/v1/reference_service.proto"]
                 (vec (get-in spec [:metadata :proto/files])))))))))

(deftest a-drifted-digest-is-a-named-refusal
  (testing "the wrong artifact is a different contract, not a new normal"
    (let [a (artifact/verify "target/no-such-artifact.cljc" {:artifact/sha256 "00ff"} {}
                             artifact/domain-id-of)]
      (is (= :artifact/drift (answer/outcome a)))
      (is (nil? (get-in a [:error :data :artifact/sha256 :got]))
          "a file that is not there has no digest, and that is not the pinned one"))
    (let [a (artifact/verify wire-path (assoc fx/wire-pin :artifact/sha256 (apply str (repeat 64 "0")))
                             (:ok (read-wire)) artifact/domain-id-of)]
      (is (= :artifact/drift (answer/outcome a)))
      (is (= (apply str (repeat 64 "0")) (get-in a [:error :data :artifact/sha256 :want])))
      (is (= "e083babd8f3490bd20a7c2bf8dcf1e8b57cbc65a3cbb755888476ae95d2ef8dd"
             (get-in a [:error :data :artifact/sha256 :got]))))))

(deftest a-wrong-wire-version-is-a-named-refusal
  (let [a (artifact/verify wire-path (assoc fx/wire-pin :artifact/wire-version "0.9.9")
                           (:ok (read-wire)) artifact/domain-id-of)]
    (is (= :artifact/drift (answer/outcome a)))
    (is (= "0.1.0" (get-in a [:error :data :artifact/wire-version :got])))))

;; -----------------------------------------------------------------------------
;; Projection: what the real artifact declares

(deftest the-real-wire-declares-the-group-reads-and-no-group-mutation
  (let [inv (wire/inventory (:ok (read-wire)))]
    (testing "the two group operations the domain actually exports"
      (is (wire/declared? inv :reference.v1/get-group))
      (is (wire/declared? inv :reference.v1/list-groups)))
    (testing "and no group mutation at all \u2014 this is the gap, measured"
      (is (not (wire/declared? inv :reference.v1/create-group)))
      (is (not (wire/declared? inv :reference.v1/update-group)))
      (is (not (wire/declared? inv :reference.v1/delete-group))))
    (testing "the inventory carries the artifact's identity independently"
      (is (= :reference/v1 (:wire/id inv)))
      (is (= "0.1.0" (:wire/version inv)))
      (is (= :domain-spec/edn (:wire/format inv)))
      (is (<= 20 (count (:wire/operations inv)))))))

;; -----------------------------------------------------------------------------
;; The compiler, driven by the REAL artifact

(deftest the-real-artifact-refuses-the-create-the-fixture-declares
  (let [inv (:ok (read-wire))
        w   (wire/inventory inv)
        authz (:ok (read-authz))
        a   (plan/generate (update fx/writer-workflow :workflow/context
                                   assoc :wire w :authority authz))]
    (is (= :wire-operation-undeclared (answer/outcome a))
        (str "expected the compiler's own wire refusal, got: "
             (pr-str (or (:ok a) (:error a)))))
    (is (= :reference.v1/create-group (get-in a [:error :data :want])))
    (testing "the refusal is the compiler's, and names the artifact it read"
      (is (= :reference/v1 (get-in a [:error :data :wire :wire/id])))
      (is (= "0.1.0" (get-in a [:error :data :wire :wire/version]))))
    (testing "the declared set it reports is the artifact's, not a fixture's copy"
      (is (= (wire/readable-set w) (get-in a [:error :data :declared]))))))

(deftest the-real-artifact-plans-the-read-it-does-export
  (let [w     (wire/inventory (:ok (read-wire)))
        authz (:ok (read-authz))
        a     (plan/generate (update fx/read-workflow :workflow/context
                                     assoc :wire w :authority authz))]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (let [p (:ok a)
          [select] (:case/steps (first (:plan/cases p)))]
      (is (= :reference.v1/get-group (get-in select [:op/contract :contract/operation])))
      (is (= :get (get-in select [:op/route :route/method])))
      (testing "the plan names both anchors, and they are not the same revision"
        (is (= :reference/v1 (get-in p [:plan/anchors :wire :wire/id])))
        (is (= "0.1.0" (get-in p [:plan/anchors :wire :wire/version])))
        (is (= "1.27.0" (get-in p [:plan/anchors :authority :authority/version])))
        (is (not= (get-in p [:plan/anchors :wire :wire/version])
                  (get-in p [:plan/anchors :authority :authority/version])))))))

;; -----------------------------------------------------------------------------
;; The AUTHORITY, read from the real projection

(deftest the-real-authority-grants-the-office-and-not-the-agent
  (let [a (read-authz)]
    (is (answer/ok? a) (str "intake refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [c (:ok a)]
        (testing "the projection is at the pinned registry edition"
          (is (= "1.27.0" (:registry-version c)))
          (is (= "1.0" (:schema-version c))))
        (testing "escritorio holds WRITE_REFERENCE; agentes does not"
          (is (authority/granted? c :escritorio :perm/WRITE_REFERENCE))
          (is (authority/granted? c :escritorio :perm/READ_REFERENCE))
          (is (not (authority/granted? c :agentes :perm/WRITE_REFERENCE)))
          (is (not (authority/granted? c :agentes :perm/READ_REFERENCE))))
        (testing "the capability set is derived, so a system role does not leak in"
          (is (not (contains? (authority/capabilities-of c :escritorio) "funcionario")))
          (is (every? #(contains? (:atomic-capabilities c) %)
                      (authority/capabilities-of c :escritorio))))))))

(deftest the-real-authority-refuses-the-denied-persona-through-the-compiler
  (let [w     (wire/inventory (:ok (read-wire)))
        authz (:ok (read-authz))
        a     (plan/generate (update fx/read-workflow :workflow/context
                                     assoc :wire w :authority authz))]
    (testing "escritorio is granted, so the declared case plans"
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))))
  (testing "the same case, declared for agentes, is refused by the authority"
    (let [wf (-> fx/read-workflow
                 (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding :binding/authority]
                           {:authority/persona :agentes
                            :authority/capability :perm/READ_REFERENCE}))
          a  (plan/generate (update wf :workflow/context
                                    assoc :wire (wire/inventory (:ok (read-wire)))
                                    :authority (:ok (read-authz))))]
      (is (= :authority-refused (answer/outcome a)))
      (is (= :not-granted (get-in a [:error :data :reason]))))))

(deftest the-registry-edition-moved-past-the-pin-and-that-is-visible
  (testing "the pin records 1.27.0 as the edition this slice was written against"
    (is (= "1.27.0" (:artifact/registry-version fx/authz-pin)))
    (is (= "b37504f" (:artifact/commit fx/authz-pin))))
  (testing "and it records that the checkout has since moved, rather than hiding it"
    (is (= "1.28.0" (:artifact/current-version fx/authz-pin)))
    (is (not= (:artifact/registry-version fx/authz-pin)
              (:artifact/current-version fx/authz-pin)))))
