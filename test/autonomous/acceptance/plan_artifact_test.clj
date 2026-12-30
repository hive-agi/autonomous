(ns autonomous.acceptance.plan-artifact-test
  "The two EDN artifacts, read from disk as data and held to their pins.

   This namespace is JVM-only (`:require` of a `.clj`, and java.io behind it),
   because it is the intake boundary: it reads the DomainSpec file and the
   authority projection of test/fixtures/acceptance and projects them through
   the same compiler the portable suite exercises.

   Nothing here asserts that a handler mutates anything: authorization on the
   backend is a different proof, and this slice claims only what the wire
   DECLARES."
  (:require [autonomous.acceptance.artifact :as artifact]
            [autonomous.acceptance.authority :as authority]
            [autonomous.acceptance.plan :as plan]
            [autonomous.acceptance.shelf-fixture :as fx]
            [autonomous.acceptance.wire :as wire]
            [autonomous.domain.answer :as answer]
            [clojure.test :refer [deftest is testing]]))

(def wire-path "test/fixtures/acceptance/catalog_spec.edn")

(def authz-path "test/fixtures/acceptance/authority.edn")

(def next-authz-path
  "The edition after the pinned one."
  "test/fixtures/acceptance/authority-next.edn")

(defn- read-wire
  "The spec, or a refusal. Verified against the fixture's pin."
  []
  (answer/bind (artifact/read-spec wire-path)
               #(artifact/verify wire-path fx/wire-pin % artifact/domain-id-of)))

(defn- pinned-authz
  "The authority projection at `path`, or a refusal when it is not the pinned one."
  [path]
  (answer/bind (artifact/read-edn path)
               #(artifact/verify path
                                 {:artifact/sha256 (:artifact/sha256 fx/authz-pin)
                                  :artifact/wire-version (:artifact/registry-version fx/authz-pin)}
                                 % artifact/contract-id-of)))

(defn read-authz
  []
  (pinned-authz authz-path))

;; -----------------------------------------------------------------------------
;; Intake: the file is readable as DATA

(deftest the-generated-artifact-reads-as-data
  (let [a (read-wire)]
    (is (answer/ok? a) (str "intake refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [spec (:ok a)]
        (testing "identity is what the pin says, read from the file not the pin"
          (is (= :catalog/v1 (:domain/id spec)))
          (is (= "0.1.0" (:domain/version spec))))
        (testing "the projection is a data map with no functions in it"
          (is (map? (:types spec)))
          (is (map? (:operations spec)))
          (is (every? keyword? (wire/operations-of spec))))
        (testing "provenance comes from the artifact's own metadata"
          (is (= :protobuf (get-in spec [:metadata :source])))
          (is (= ["catalog/v1/catalog.proto"
                  "catalog/v1/catalog_service.proto"]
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
      (is (= "7d0354f7160a9d502237743720f7a514fce2dc1e39b6bfadf93f1ed241d1abd7"
             (get-in a [:error :data :artifact/sha256 :got]))))))

(deftest a-wrong-wire-version-is-a-named-refusal
  (let [a (artifact/verify wire-path (assoc fx/wire-pin :artifact/wire-version "0.9.9")
                           (:ok (read-wire)) artifact/domain-id-of)]
    (is (= :artifact/drift (answer/outcome a)))
    (is (= "0.1.0" (get-in a [:error :data :artifact/wire-version :got])))))

;; -----------------------------------------------------------------------------
;; Projection: what the artifact declares

(deftest the-wire-declares-the-shelf-reads-and-no-shelf-mutation
  (let [inv (wire/inventory (:ok (read-wire)))]
    (testing "the two shelf operations the domain actually exports"
      (is (wire/declared? inv :catalog.v1/get-shelf))
      (is (wire/declared? inv :catalog.v1/list-shelves)))
    (testing "and no shelf mutation at all \u2014 this is the gap, measured"
      (is (not (wire/declared? inv :catalog.v1/create-shelf)))
      (is (not (wire/declared? inv :catalog.v1/update-shelf)))
      (is (not (wire/declared? inv :catalog.v1/delete-shelf))))
    (testing "the inventory carries the artifact's identity independently"
      (is (= :catalog/v1 (:wire/id inv)))
      (is (= "0.1.0" (:wire/version inv)))
      (is (= :domain-spec/edn (:wire/format inv)))
      (is (<= 20 (count (:wire/operations inv)))))))

;; -----------------------------------------------------------------------------
;; The compiler, driven by the artifact on disk

(deftest the-artifact-refuses-the-create-the-fixture-declares
  (let [inv (:ok (read-wire))
        w   (wire/inventory inv)
        authz (:ok (read-authz))
        a   (plan/generate (update fx/writer-workflow :workflow/context
                                   assoc :wire w :authority authz))]
    (is (= :wire-operation-undeclared (answer/outcome a))
        (str "expected the compiler's own wire refusal, got: "
             (pr-str (or (:ok a) (:error a)))))
    (is (= :catalog.v1/create-shelf (get-in a [:error :data :want])))
    (testing "the refusal is the compiler's, and names the artifact it read"
      (is (= :catalog/v1 (get-in a [:error :data :wire :wire/id])))
      (is (= "0.1.0" (get-in a [:error :data :wire :wire/version]))))
    (testing "the declared set it reports is the artifact's, not a fixture's copy"
      (is (= (wire/readable-set w) (get-in a [:error :data :declared]))))))

(deftest the-artifact-plans-the-read-it-does-export
  (let [w     (wire/inventory (:ok (read-wire)))
        authz (:ok (read-authz))
        a     (plan/generate (update fx/read-workflow :workflow/context
                                     assoc :wire w :authority authz))]
    (is (answer/ok? a) (str "refused: " (pr-str (:error a))))
    (let [p (:ok a)
          [select] (:case/steps (first (:plan/cases p)))]
      (is (= :catalog.v1/get-shelf (get-in select [:op/contract :contract/operation])))
      (is (= :get (get-in select [:op/route :route/method])))
      (testing "the plan names both anchors, and they are not the same revision"
        (is (= :catalog/v1 (get-in p [:plan/anchors :wire :wire/id])))
        (is (= "0.1.0" (get-in p [:plan/anchors :wire :wire/version])))
        (is (= "2.4.0" (get-in p [:plan/anchors :authority :authority/version])))
        (is (not= (get-in p [:plan/anchors :wire :wire/version])
                  (get-in p [:plan/anchors :authority :authority/version])))))))

;; -----------------------------------------------------------------------------
;; The AUTHORITY, read from the projection

(deftest the-authority-grants-the-librarian-and-not-the-volunteer
  (let [a (read-authz)]
    (is (answer/ok? a) (str "intake refused: " (pr-str (:error a))))
    (when (answer/ok? a)
      (let [c (:ok a)]
        (testing "the projection is at the pinned registry edition"
          (is (= "2.4.0" (:registry-version c)))
          (is (= "1.0" (:schema-version c))))
        (testing "librarian holds WRITE_CATALOG; volunteer does not"
          (is (authority/granted? c :librarian :perm/WRITE_CATALOG))
          (is (authority/granted? c :librarian :perm/READ_CATALOG))
          (is (not (authority/granted? c :volunteer :perm/WRITE_CATALOG)))
          (is (not (authority/granted? c :volunteer :perm/READ_CATALOG))))
        (testing "the capability set is derived, so a system role does not leak in"
          (is (not (contains? (authority/capabilities-of c :librarian) "staff")))
          (is (every? #(contains? (:atomic-capabilities c) %)
                      (authority/capabilities-of c :librarian))))))))

(deftest the-authority-refuses-the-denied-persona-through-the-compiler
  (let [w     (wire/inventory (:ok (read-wire)))
        authz (:ok (read-authz))
        a     (plan/generate (update fx/read-workflow :workflow/context
                                     assoc :wire w :authority authz))]
    (testing "librarian is granted, so the declared case plans"
      (is (answer/ok? a) (str "refused: " (pr-str (:error a))))))
  (testing "the same case, declared for volunteer, is refused by the authority"
    (let [wf (-> fx/read-workflow
                 (assoc-in [:workflow/cases 0 :case/steps 0 :step/binding :binding/authority]
                           {:authority/persona :volunteer
                            :authority/capability :perm/READ_CATALOG}))
          a  (plan/generate (update wf :workflow/context
                                    assoc :wire (wire/inventory (:ok (read-wire)))
                                    :authority (:ok (read-authz))))]
      (is (= :authority-refused (answer/outcome a)))
      (is (= :not-granted (get-in a [:error :data :reason]))))))

(deftest the-registry-edition-moved-past-the-pin-and-that-is-visible
  (testing "the pin records 2.4.0 as the edition this slice was written against"
    (is (= "2.4.0" (:artifact/registry-version fx/authz-pin))))
  (testing "and it records that a later edition exists, rather than hiding it"
    (is (= "2.5.0" (:artifact/current-version fx/authz-pin)))
    (is (not= (:artifact/registry-version fx/authz-pin)
              (:artifact/current-version fx/authz-pin))))
  (testing "the later edition is on disk, and the pin refuses it by name"
    (is (= (:artifact/current-version fx/authz-pin)
           (:registry-version (:ok (artifact/read-edn next-authz-path)))))
    (let [a (pinned-authz next-authz-path)]
      (is (= :artifact/drift (answer/outcome a)))
      (is (= (:artifact/sha256 fx/authz-pin)
             (get-in a [:error :data :artifact/sha256 :want]))))))
