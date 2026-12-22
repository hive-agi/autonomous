(ns autonomous.e2e.sdk-runner
  "`bb test-sdk [js|python ..]`: each SDK's own unit tests, then its
   conformance kit judged by `autonomous conformance` over every binding the
   SDK speaks. Exits 0 when all of it passes, else 1.

   A kit program takes a mode: `connect URL` dials a bridge, any other mode
   serves the protocol over HTTP and prints its URL as the first line. The
   token is in KIT_TOKEN."
  (:require [babashka.process :as p]
            [clojure.string :as str])
  (:import (java.net ServerSocket)
           (java.util.concurrent TimeUnit)))

(def ^:private python
  "The Python to run: PYTHON when set. Its websockets package serves `connect`."
  (or (System/getenv "PYTHON") "python3"))

(def sdks
  {"js"     {:dir "sdk/js" :unit ["node" "--test"]
             :kit ["node" "conformance/kit.js"] :modes ["serve" "serve-fetch" "connect"]}
   "python" {:dir "sdk/python" :unit [python "-W" "error" "-m" "unittest" "discover" "-s" "tests"]
             :kit [python "conformance/kit.py"] :modes ["serve" "serve-asgi" "connect"]}})

(def ^:private kit-env
  {"KIT_TOKEN" "conformance-kit-token" "PYTHONDONTWRITEBYTECODE" "1"})

(def ^:private patience-ms 60000)

(defn- free-port [] (with-open [s (ServerSocket. 0)] (.getLocalPort s)))

(defn- bounded-exit
  "The exit code of process `proc`, or 124 once it was killed for taking
   longer than patience-ms."
  [proc]
  (if (.waitFor ^Process (:proc proc) patience-ms TimeUnit/MILLISECONDS)
    (.exitValue ^Process (:proc proc))
    (do (p/destroy-tree proc) 124)))

(defn- run
  "Exit code of `cmd` run in `dir`, its output passed through."
  [dir cmd]
  (bounded-exit (p/process {:cmd cmd :dir dir :extra-env kit-env :out :inherit :err :inherit
                            :shutdown p/destroy-tree})))

(defn- conformance [& args]
  (run "." (into ["bb" "conformance" "--token-env" "KIT_TOKEN"] args)))

(defn- with-kit
  "(f kit-process) while the kit of `sdk` runs with `args`."
  [{:keys [dir kit]} args f]
  (let [proc (p/process {:cmd (into kit args) :dir dir :extra-env kit-env :err :inherit
                         :shutdown p/destroy-tree})]
    (try (f proc) (finally (p/destroy-tree proc)))))

(defn- first-line [proc]
  (deref (future (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))))
         patience-ms nil))

(defn- judge
  "Exit code of the conformance run of `sdk` over binding `mode`."
  [sdk mode]
  (if (= "connect" mode)
    (let [port (str (free-port))]
      (with-kit sdk ["connect" (str "ws://127.0.0.1:" port "/autonomous/ws")]
        (fn [_] (conformance "--ws" port))))
    (with-kit sdk [mode]
      (fn [proc]
        (let [url (first-line proc)]
          (if (str/blank? url) 1 (conformance "--url" url)))))))

(defn check
  "Rows [what exit-code] of every check of SDK `id`."
  [id]
  (let [{:keys [dir unit modes] :as sdk} (sdks id)]
    (into [[(str id " unit tests") (run dir unit)]]
          (map (fn [mode]
                 (println (str "\n== " id " " mode))
                 [(str id " conformance, " mode) (judge sdk mode)]))
          modes)))

(defn -main [& ids]
  (let [ids  (or (seq ids) (sort (keys sdks)))
        rows (into [] (mapcat check) ids)]
    (println)
    (doseq [[what code] rows]
      (println (if (zero? code) "ok     " "FAILED ") what (if (zero? code) "" (str "(exit " code ")"))))
    (shutdown-agents)
    (System/exit (if (every? (comp zero? second) rows) 0 1))))
