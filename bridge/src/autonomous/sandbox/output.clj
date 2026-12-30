(ns autonomous.sandbox.output
  "L1 Promote: sizes of text in UTF-8 bytes, the unit of the output budget,
   counted the same way on every host. Pure.")

(defn- surrogate?
  "L1 Promote: true for code unit `c` of an astral character's pair."
  [c]
  (<= 0xD800 c 0xDFFF))

(defn- char-bytes
  "L1 Promote: UTF-8 bytes of `ch`. Half of a surrogate pair counts as two,
   since the pair takes four; a host whose characters are code points has
   the whole character here."
  [ch]
  (let [c (int ch)]
    (cond (< c 0x80)      1
          (< c 0x800)     2
          (surrogate? c)  2
          (< c 0x10000)   3
          :else           4)))

(defn size
  "L1 Promote: `text` in UTF-8 bytes."
  [text]
  (transduce (map char-bytes) + 0 text))

(defn- fitting
  "L1 Promote: how many characters of `text` fit in `limit` bytes."
  [text limit]
  (count (take-while #(<= % limit) (rest (reductions + 0 (map char-bytes text))))))

(defn- whole
  "L1 Promote: `n`, or one less when a cut after `n` characters of `text`
   would split a surrogate pair."
  [text n]
  (if (and (pos? n) (<= 0xD800 (int (nth text (dec n))) 0xDBFF)) (dec n) n))

(defn cut
  "L1 Promote: {:output :output-cut?} of `text` held to `limit` bytes."
  [text limit]
  (let [n (whole text (fitting text limit))]
    {:output (subs text 0 n) :output-cut? (< n (count text))}))
