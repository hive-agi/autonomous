(ns autonomous.sandbox.port
  "The port of the sandbox. The pipeline (autonomous.sandbox.run) depends on
   this protocol only; its adapters depend on nothing above them.")

(defprotocol IGuestRunner
  "Runs an untrusted guest under Limits."
  (-run-step [runner step]
    "Ok of the GuestExit of `step` (autonomous.sandbox.schema/Step), or a
     :sandbox/* refusal when the guest could not be run. Never throws.

     A Step says everything there is to know, so an adapter may run the
     program from its start each time, or keep a guest per step :id and hand
     it only the answers it has not seen."))
