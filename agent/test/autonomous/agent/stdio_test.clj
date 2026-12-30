(ns autonomous.agent.stdio-test
  "The stdio entry point's configuration: the API key comes from the
   environment variable --api-key-env names; --api-key is refused."
  (:require [autonomous.agent.stdio :as stdio]
            [clojure.test :refer [deftest is testing]]))

(def ^:private parse @#'autonomous.agent.stdio/parse-args)
(def ^:private api-key-of @#'autonomous.agent.stdio/api-key-of)

(deftest the-api-key-is-an-environment-variable-name-not-a-value
  (testing "--api-key-env names the variable; the value comes from env"
    (let [opts (parse ["--url" "http://127.0.0.1:1/v1" "--model" "m"
                       "--api-key-env" "MY_KEY"])]
      (is (= "MY_KEY" (:api-key-env opts)))
      (is (nil? (:api-key opts)))
      (is (= ["secret" nil] (api-key-of opts {"MY_KEY" "secret"})))))
  (testing "an unset or blank variable is an error"
    (let [opts (parse ["--url" "u" "--model" "m" "--api-key-env" "MISSING"])]
      (is (some? (second (api-key-of opts {}))))
      (is (some? (second (api-key-of opts {"MISSING" "  "}))))))
  (testing "no --api-key-env at all is keyless (nil key, no error)"
    (is (= [nil nil] (api-key-of (parse ["--url" "u" "--model" "m"]) {})))))

(deftest --api-key-is-refused
  (testing "as a flag"
    (let [opts (parse ["--url" "u" "--model" "m" "--api-key" "sk-SECRET"])
          [k err] (api-key-of opts {})]
      (is (some? (:api-key opts)) "the flag is detected")
      (is (nil? k))
      (is (string? err))
      (is (re-find #"--api-key-env" err))))
  (testing "in the --api-key=VALUE form"
    (let [opts (parse ["--url" "u" "--model" "m" "--api-key=sk-SECRET"])
          [k err] (api-key-of opts {})]
      (is (nil? k))
      (is (string? err))))
  (testing "the key value never reaches the parsed options map"
    (let [opts (parse ["--url" "u" "--model" "m" "--api-key" "sk-SECRET"])]
      (is (not (some #(= "sk-SECRET" %) (vals opts)))
          "the secret value is dropped, not kept in the options")))
  (testing "even with a good --api-key-env, :api-key present in the config is refused"
    (let [opts (merge (parse ["--url" "u" "--model" "m" "--api-key-env" "MY_KEY"])
                      {:api-key "sk-LEAKED"})
          [k err] (api-key-of opts {"MY_KEY" "good"})]
      (is (nil? k))
      (is (string? err)))))
