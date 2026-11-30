(ns autonomous.re-frame.core
  "A mirror of re-frame.core (re-frame 1.4.7+) in which a registration may
   carry a metadata map, the shape re-frame2's (reg-* id ?metadata handler)
   already has, and a tool declared in it under :autonomous/tool. Adopting
   it is an alias swap, as for re-frame.core-instrumented, which it builds
   on (call-site {:file :line} is kept in DEBUG builds):

       (:require [autonomous.re-frame.core :as rf])

       (rf/reg-event-db :todo/add
         {:autonomous/tool {:description \"Add a todo item\"
                            :input [:map [:text [:string {:min 1}]]]
                            :event-args [:text]
                            :result-sub [:todos/visible]}}
         (fn [db [_ text]] ...))

       (rf/reg-sub :todos/visible
         {:autonomous/tool {:description \"The todos currently visible\"}}
         :<- [:todos/all]
         (fn [todos _] ...))

   then (autonomous.re-frame/install-declared-tools!) registers the tools.

   reg-event-db, reg-event-fx, reg-event-ctx and reg-sub take an optional
   metadata map right after the id, written as a map literal (a literal
   map holding :before or :after is an interceptor, not metadata). It is
   stripped before re-frame sees the registration and kept as metadata on
   the registered handler, where autonomous.re-frame reads it. Without
   one, each expands to exactly the re-frame.core-instrumented
   registration. Every other public var of re-frame.core is re-exported
   unchanged from `passthroughs`; those re-frame.core-instrumented has as
   macros stay macros, so they cannot be used as values (use
   re-frame.core there). `mirrored-names` answers every name the mirror
   covers, so a test can compare it with re-frame.core's public vars."
  #?(:cljs (:require-macros [autonomous.re-frame.core]))
  (:require [autonomous.re-frame.model :as model]
            [re-frame.core-instrumented]
            #?(:cljs [re-frame.tooling :as tooling])))

#?(:clj
   (def passthroughs
     "Every public var of re-frame.core the mirror does not define itself,
      with how it is re-exported: :macro for the call-site macros of
      re-frame.core-instrumented (re-exported as macros that hand on the
      caller's form metadata), :value for the rest."
     '[[dispatch :macro] [dispatch-sync :macro] [dispatch-with :macro]
       [dispatch-sync-with :macro] [dispatch-and-settle :macro] [subscribe :macro]
       [reg-sub-raw :macro] [reg-fx :macro] [reg-cofx :macro]
       [reg-event-error-handler :macro]
       [clear-event :value] [clear-sub :value] [clear-fx :value] [clear-cofx :value]
       [clear-subscription-cache! :value] [clear-global-interceptor :value]
       [query-v-for-reaction :value] [live-query-vs :value]
       [get-coeffect :value] [assoc-coeffect :value] [get-effect :value]
       [assoc-effect :value] [enqueue :value]
       [->interceptor :value] [inject-cofx :value] [path :value] [enrich :value]
       [after :value] [on-changes :value] [debug :value] [unwrap :value] [trim-v :value]
       [reg-global-interceptor :value]
       [set-loggers! :value] [console :value]
       [tag-schema :value] [validate-trace? :value] [set-validate-trace! :value]
       [register-trace-cb :value] [remove-trace-cb :value] [register-epoch-cb :value]
       [remove-epoch-cb :value] [assemble-epochs :value]
       [make-restore-fn :value] [purge-event-queue :value]
       [add-post-event-callback :value] [remove-post-event-callback :value]
       [version :value] [register-handler :value] [register-sub :value]]))

#?(:clj
   (def ^:private registrations
     "The registrations the mirror defines itself, each taking an optional
      metadata map after the id."
     '#{reg-event-db reg-event-fx reg-event-ctx reg-sub}))

#?(:clj
   (defn instrumented-call
     "The call of the re-frame.core-instrumented macro or var named `sym`
      on `args`, carrying the metadata of the caller's `form`, so the
      call-site {:file :line} it captures is the caller's."
     [form sym args]
     (with-meta (list* (symbol "re-frame.core-instrumented" (name sym)) args) (meta form))))

#?(:clj
   (defn registration
     "The expansion of mirrored registration `sym` of `kind` called as
      `form` with `id` and `args`: the re-frame.core-instrumented
      registration, then, when a metadata map came first, one
      `attach-metadata!` call that keeps it on the registered handler."
     [form sym kind id args]
     (let [[m more] (model/split-metadata args)
           call     (instrumented-call form sym (cons id more))]
       (if m
         `(let [r# ~call]
            (attach-metadata! ~kind ~id ~m)
            r#)
         call))))

#?(:cljs
   (defn attach-metadata!
     "L4 Boundary: merge `m` into the metadata of the `kind` handler
      registered under `id` in re-frame's registrar, where
      autonomous.re-frame reads an :autonomous/tool declaration. An event
      chain that is a lazy seq becomes a vector first, as
      re-frame.registrar/-decorate-handler-meta! does, so it can carry
      metadata. Does nothing when no such handler is registered."
     [kind id m]
     (when (get-in @tooling/kind->id->handler [kind id])
       (swap! tooling/kind->id->handler update-in [kind id]
              (fn [h] (vary-meta (if (and (seq? h) (not (vector? h))) (vec h) h) merge m))))
     nil))

#?(:clj
   (defmacro reg-event-db
     "re-frame.core/reg-event-db with an optional metadata map after the
      id: (reg-event-db id ?metadata ?interceptors handler)."
     {:arglists '([id handler] [id interceptors handler] [id metadata handler] [id metadata interceptors handler])}
     [id & args]
     (registration &form 'reg-event-db :event id args)))

#?(:clj
   (defmacro reg-event-fx
     "re-frame.core/reg-event-fx with an optional metadata map after the
      id: (reg-event-fx id ?metadata ?interceptors handler)."
     {:arglists '([id handler] [id interceptors handler] [id metadata handler] [id metadata interceptors handler])}
     [id & args]
     (registration &form 'reg-event-fx :event id args)))

#?(:clj
   (defmacro reg-event-ctx
     "re-frame.core/reg-event-ctx with an optional metadata map after the
      id: (reg-event-ctx id ?metadata ?interceptors handler)."
     {:arglists '([id handler] [id interceptors handler] [id metadata handler] [id metadata interceptors handler])}
     [id & args]
     (registration &form 'reg-event-ctx :event id args)))

#?(:clj
   (defmacro reg-sub
     "re-frame.core/reg-sub with an optional metadata map after the id:
      (reg-sub id ?metadata & args), args as re-frame's (a signal fn, :<-,
      :->, :=> and the computation fn)."
     {:arglists '([query-id & args] [query-id metadata & args])}
     [id & args]
     (registration &form 'reg-sub :sub id args)))

#?(:clj
   (defmacro def-macro-passthroughs
     "One macro per :macro entry of `passthroughs`, expanding to the
      re-frame.core-instrumented macro of that name with the caller's form
      metadata."
     []
     `(do ~@(for [[s how] passthroughs :when (= how :macro)]
              `(defmacro ~s
                 ~(str "re-frame.core-instrumented/" s ", re-exported.")
                 [~'& args#]
                 (instrumented-call ~'&form '~s args#))))))

#?(:clj
   (defmacro def-value-passthroughs
     "One def per :value entry of `passthroughs`, bound to the
      re-frame.core-instrumented var of that name (re-frame.core's value)."
     []
     `(do ~@(for [[s how] passthroughs :when (= how :value)]
              `(def ~s ~(symbol "re-frame.core-instrumented" (name s)))))))

#?(:clj
   (defmacro mirrored-names
     "The set of the names of re-frame.core's public vars this mirror
      covers, as symbols: its own registrations and every passthrough."
     []
     `'~(into registrations (map first) passthroughs)))

#?(:clj
   (defmacro uncovered-names
     "The names of re-frame.core's public vars the mirror does not cover,
      sorted: empty while the mirror is complete. Read at compile time,
      from the ClojureScript analyzer when compiling ClojureScript, so a
      re-frame release that adds a public var makes it non-empty."
     []
     (let [publics (if (:ns &env)
                     ((requiring-resolve 'cljs.analyzer.api/ns-publics) 're-frame.core)
                     (ns-publics 're-frame.core))
           covered (into registrations (map first) passthroughs)]
       `'~(vec (sort (remove covered (keys publics)))))))

#?(:clj (def-macro-passthroughs))

#?(:cljs (autonomous.re-frame.core/def-value-passthroughs))
