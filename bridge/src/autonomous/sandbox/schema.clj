(ns autonomous.sandbox.schema
  "L0: value objects of the sandbox, where an agent's program runs apart
   (doc/sandbox.md).

   Program      Clojure text an agent sends to be run.
   Budget       what a program can run out of. A closed set.
   Limits       one number per Budget.
   Partition    what one program has to itself: an id, its actor, its Limits.
   CallFrame    a guest's request to call tools of the app, one of the Frames
                it can end a step with.
   GuestExit    how one run of the guest ended, as its host saw it.
   Ending       why a program is over, and who says so.
   RunResult    what the agent is told.
   Programs     how many programs may run at once.
   SandboxConfig  what the operator sets; without it there is no sandbox."
  (:require [autonomous.domain.schema :as ds]))

(def max-program-chars 65536)

(def Program [:string {:min 1 :max max-program-chars}])

(def Budget [:enum :fuel :memory :time :output :calls])

(def Fuel
  "Units of the Wasm engine: function entries and loop iterations. The guest
   itself needs between one and three million to start."
  [:int {:min 3000000 :max 1000000000000}])

(def Memory
  "Wasm pages of 64 KiB. The guest does not start with fewer than 448."
  [:int {:min 448 :max 65536}])

(def Time "Milliseconds of wall clock, calls included." [:int {:min 1 :max 3600000}])

(def Output "Bytes the program may print." [:int {:min 0 :max 16777216}])

(def max-calls "The most tool calls any program may make." 1000)

(def Calls "Tool calls the program may make." [:int {:min 0 :max max-calls}])

(def Limits
  [:map {:closed true}
   [:fuel Fuel] [:memory Memory] [:time Time] [:output Output] [:calls Calls]])

(def LimitsRequest
  "The Limits someone names: any part of them."
  [:map {:closed true}
   [:fuel {:optional true} Fuel]
   [:memory {:optional true} Memory]
   [:time {:optional true} Time]
   [:output {:optional true} Output]
   [:calls {:optional true} Calls]])

(def default-limits
  "The operator's maximum when the configuration names none."
  {:fuel 1000000000 :memory 1024 :time 30000 :output 65536 :calls 50})

(def Tools
  "The app tools a program is narrowed to; nil leaves the agent's grant."
  [:maybe [:sequential [:string {:min 1 :max 128}]]])

(def Partition
  [:map {:closed true} [:id :string] [:actor ds/Actor] [:limits Limits]])

;; =============================================================================
;; What a guest writes
;; =============================================================================

(def Call
  "One call a program asks for. It names no actor and no scopes: a key for
   either makes the frame malformed."
  [:map {:closed true} [:tool [:string {:min 1 :max 128}]] [:args [:maybe map?]]])

(def max-batch
  "Most calls one Frame asks for. The guest's `calls` refuses more with the
   same number (autonomous.sandbox.guest)."
  1000)

(def CallFrame
  [:map {:closed true} [:frame [:= :call]] [:calls [:vector {:min 1 :max max-batch} Call]]])

(def Frame
  "How a guest ends a step: it asks for calls, or the program is over. The
   program's own data travels as printed text."
  [:multi {:dispatch :frame}
   [:call CallFrame]
   [:value [:map {:closed true} [:frame [:= :value]] [:value :string]]]
   [:threw [:map {:closed true} [:frame [:= :threw]] [:message :string] [:data :string]]]
   [:diverged [:map {:closed true} [:frame [:= :diverged]] [:at [:int {:min 0 :max max-calls}]]]]])

(def Record
  "The calls a program made so far and their Answers, in order."
  [:vector [:map {:closed true} [:call Call] [:answer ds/Answer]]])

(def Step
  "One run of a guest: the program, what it already asked, the mark its Frame
   must carry, and the Limits left for it."
  [:map {:closed true}
   [:id :string] [:mark :string] [:program Program] [:record Record] [:limits Limits]])

(def GuestExit
  "`:trap` is the budget the engine stopped the guest for, :unknown for a
   trap of another kind, absent when the guest ended by itself. `:full?` is
   true when a stream of the guest reached its cap."
  [:map {:closed true}
   [:exit :int]
   [:out :string]
   [:err :string]
   [:full? :boolean]
   [:trap {:optional true} [:enum :fuel :time :unknown]]])

;; =============================================================================
;; What the agent is told
;; =============================================================================

(def Evidence
  "Who says which budget ended a program: the :host that ran the guest, the
   :bridge that counted, or the :guest itself, whose word is not proof."
  [:enum :host :bridge :guest])

(def Outcome [:enum :returned :threw :ended :diverged :died])

(def Ending
  [:map {:closed true}
   [:outcome Outcome]
   [:value {:optional true} :any]
   [:error {:optional true} [:map [:message :string] [:data {:optional true} :any]]]
   [:budget {:optional true} Budget]
   [:evidence {:optional true} Evidence]
   [:reason {:optional true} :string]])

(def CallRow
  [:map {:closed true}
   [:tool :string] [:outcome :keyword] [:pending {:optional true} :string]])

(def RunResult
  (into Ending
        [[:output :string]
         [:output-cut? :boolean]
         [:calls [:vector CallRow]]
         [:steps [:int {:min 0}]]
         [:limits Limits]]))

;; =============================================================================
;; What the operator sets
;; =============================================================================

(def Programs
  "Programs at once. A running program holds a request thread of the HTTP
   server, which has 16, so the total stays well below that."
  [:map {:closed true}
   [:per-actor {:optional true} [:int {:min 1 :max 8}]]
   [:total {:optional true} [:int {:min 1 :max 8}]]])

(def default-programs {:per-actor 1 :total 4})

(def SandboxConfig
  [:map {:closed true}
   [:guest [:string {:min 1}]]
   [:cljw {:optional true} [:string {:min 1}]]
   [:limits {:optional true} LimitsRequest]
   [:programs {:optional true} Programs]])
