(ns snake-arena.commands-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [snake-arena.commands :as commands]
            [snake-arena.admission :as admission]
            [snake-arena.state :as state]))

(def unix 1800000000000)

(defn- playing-world []
  (:world (admission/join-player
            (assoc (state/initial-world) :connections {"c1" {:player-id nil :join-retry-at-ms nil}}
                   :next-connection-id 2)
            "c1" {:name "Alice" :kind "human"} false 1000 unix)))

(defn- execute
  ([world text] (execute world "c1" text))
  ([world id text]
   (commands/apply-command world id {:type "command" :text text} 1001 (inc unix))))

(defn- code [out] (get-in out [:messages 0 :message :code]))

(use-fixtures :each
  (fn [run-test] (with-redefs-fn {#'state/world (ref (playing-world))} run-test)))

(deftest parses-all-protocol-phrases
  (doseq [[phrases expected]
          [[["go up" "иди вверх"] {:cmd :go :dir :up}]
           [["go down" "иди вниз"] {:cmd :go :dir :down}]
           [["go left" "иди влево"] {:cmd :go :dir :left}]
           [["go right" "иди вправо"] {:cmd :go :dir :right}]
           [["turn left" "поверни налево"] {:cmd :turn :side :left}]
           [["turn right" "поверни направо"] {:cmd :turn :side :right}]
           [["respawn" "возродиться"] {:cmd :respawn}]
           [["score" "scores" "покажи счёт" "покажи счет"] {:cmd :scores}]
           [["players" "кто играет"] {:cmd :players}]
           [["help" "помощь"] {:cmd :help}]]
          phrase phrases]
    (is (= expected (commands/parse phrase)) phrase)))

(deftest normalizes-case-and-whitespace-without-accepting-other-phrases
  (is (= {:cmd :go :dir :up} (commands/parse " \tGO\n\r UP  ")))
  (is (= {:cmd :turn :side :left} (commands/parse "\u00a0ПОВЕРНИ\u2003НАЛЕВО\u00a0")))
  (is (= {:cmd :scores} (commands/parse "  ПОКАЖИ\t СЧЁТ  ")))
  (doseq [text [nil 1 {} "" "  " "up" "go north" "go up now" "turn around" "покажи очки"]]
    (is (= {:error :unknown_command} (commands/parse text)) (pr-str text))))

(deftest absolute-turns-change-only-queue-and-have-no-ack
  (let [world (playing-world)
        up (execute world "go up")
        left (execute (:world up) "иди влево")
        full (execute (:world left) "go down")]
    (is (= [:up] (get-in up [:world :snakes "p1" :queue])))
    ;; Влево допустимо относительно очереди :up, хотя обратно текущему :right.
    (is (= [:up :left] (get-in left [:world :snakes "p1" :queue])))
    (is (= (:world left) (:world full)))
    (doseq [out [up left full]]
      (is (empty? (:messages out)))
      (is (empty? (:events out)))
      (is (false? (:publish? out)))
      (is (= world (assoc-in (:world out) [:snakes "p1" :queue] []))))))

(deftest relative-turns-use-queued-base
  (let [world (playing-world)
        first-left (:world (execute world "turn left"))
        second-left (:world (execute first-left "поверни налево"))
        first-right (:world (execute world "turn right"))
        second-right (:world (execute first-right "поверни направо"))]
    (is (= [:up :left] (get-in second-left [:snakes "p1" :queue])))
    (is (= [:down :left] (get-in second-right [:snakes "p1" :queue])))))

(deftest duplicates-reversals-and-overflow-are-silent
  (let [world (playing-world)
        queued (:world (execute world "go up"))]
    (doseq [[base text] [[world "go right"] [world "go left"]
                         [queued "go up"] [queued "go down"]]]
      (let [out (execute base text)]
        (is (= base (:world out)))
        (is (empty? (:messages out)))
        (is (false? (:publish? out)))))
    (let [full (:world (execute queued "go right"))]
      (is (= [:up :right] (get-in full [:snakes "p1" :queue])))
      (is (= full (:world (execute full "turn left"))))))
  (let [world (assoc-in (playing-world) [:config :max-queued-turns] 1)
        queued (:world (execute world "go up"))]
    (is (= queued (:world (execute queued "go left"))))))

(deftest errors-have-protocol-priority-and-do-not-start-cooldown
  (let [world (playing-world)
        unjoined (-> (state/initial-world)
                     (assoc :connections {"c1" {:player-id nil :join-retry-at-ms nil}}))
        dead (assoc world :snakes {})
        spawning (-> dead (assoc-in [:config :width] 4)
                     (assoc-in [:entries "p1"] {:stage :spawning :order 2
                                                :received-at-ms 1000 :received-second (quot unix 1000)
                                                :deadline-ms 6000}))
        intermission (assoc world :round {:number 1 :phase :intermission :deadline-ms 6000})]
    (doseq [[world text expected] [[unjoined "go up" "not_joined"]
                                   [unjoined "unknown" "unknown_command"]
                                   [dead "go up" "not_alive"]
                                   [spawning "turn left" "not_alive"]
                                   [intermission "go up" "not_playing"]
                                   [(assoc intermission :snakes {}) "go up" "not_playing"]]]
      (let [out (execute world text)]
        (is (= expected (code out)))
        (is (= world (:world out)))
        (is (false? (:publish? out)))
        (is (= {:type "error" :code expected :message expected :disconnect false :retry_after_ms 0}
               (get-in out [:messages 0 :message])))))
    (let [cooldown (assoc-in world [:connections "c1" :join-retry-at-ms] 6000)
          out (execute cooldown "go up")]
      (is (empty? (:messages out)))
      (is (= [:up] (get-in out [:world :snakes "p1" :queue])))
      (is (= 6000 (get-in out [:world :connections "c1" :join-retry-at-ms])))
      (is (= 4999 (get-in (execute cooldown "unknown") [:messages 0 :message :retry_after_ms]))))))

(deftest malformed-command-and-reason-are-rejected-before-turn-or-respawn
  (let [world (playing-world)]
    (doseq [message [nil {} {:type "command" :text 1}
                     {:type "command" :text "go up" :reason nil}
                     {:type "command" :text "respawn" :reason 1}]]
      (let [out (commands/apply-command world "c1" message 1001 (inc unix))]
        (is (= "bad_message" (code out)))
        (is (= world (:world out)))))
    (let [message {:type "command" :text "go up" :reason "bot diagnostic" :extra 1}
          out (commands/apply-command world "c1" message 1001 (inc unix))]
      (is (= (:world (execute world "go up")) (:world out)))
      (is (empty? (:messages out))))))

(deftest informational-commands-are-personal-and-available-before-admission
  (let [world (assoc (state/initial-world) :connections {"c1" {:player-id nil :join-retry-at-ms 6000}})]
    (doseq [text ["help" "players" "scores"]]
      (let [out (execute world text)]
        (is (= world (:world out)))
        (is (false? (:publish? out)))
        (is (= ["c1"] (mapv :to (:messages out))))
        (is (= text (get-in out [:messages 0 :message :type])))))
    (is (= ["go up|down|left|right" "turn left|right" "respawn" "scores" "players" "help"]
           (mapv :command (get-in (execute world "помощь") [:messages 0 :message :commands])))))
  (let [world (-> (playing-world)
                  (assoc-in [:players "p1" :score] 2)
                  (assoc-in [:players "p2"] {:name "Bob" :kind :human :score 5 :has-spawned? true})
                  (assoc-in [:players "p10"] {:name "Bot" :kind :bot :score 5 :has-spawned? true})
                  (assoc-in [:connections "c2"] {:player-id "p2" :join-retry-at-ms nil})
                  (assoc-in [:connections "c10"] {:player-id "p10" :join-retry-at-ms nil}))
        scores (get-in (execute world "покажи счёт") [:messages 0 :message])
        players (get-in (execute world "кто играет") [:messages 0 :message :players])]
    (is (= {"p1" 2 "p2" 5 "p10" 5} (:scores scores)))
    (is (= ["p10" "p2" "p1"] (mapv :player (:ranking scores))))
    (is (= [1 1 3] (mapv :rank (:ranking scores))))
    (is (= ["p1" "p10" "p2"] (mapv :id players)))
    (is (= ["alive" "dead" "dead"] (mapv :status players)))))

(deftest normalized-respawn-shares-admission-checks-and-results
  (let [world (playing-world)
        expected (admission/join-player world "c1" nil true 1001 (inc unix))]
    (doseq [text ["respawn" "  RESPAWN\t" " ВОЗРОДИТЬСЯ "]]
      (is (= expected (execute world text)))))
  (let [world (assoc (playing-world) :snakes {})
        out (execute world "возродиться")]
    (is (= ["respawn"] (mapv :kind (:events out))))
    (is (= "alive" (get-in out [:messages 0 :message :status])))))

(deftest expiration-precedes-command-and-does-not-queue-turn
  (let [world (assoc-in (playing-world) [:round :deadline-ms] 1001)
        out (execute world "go up")]
    (is (= "phase_expired" (code out)))
    (is (= :intermission (get-in out [:world :round :phase])))
    (is (= [] (get-in out [:world :snakes "p1" :queue])))
    (is (true? (:publish? out)))
    (is (= "round_result" (get-in out [:round-results 0 :type])))
    (is (= 0 (get-in out [:world :tick])))))

(deftest concurrent-commands-cannot-exceed-queue-capacity
  (let [before (state/snapshot)
        start (promise)
        workers (mapv (fn [_]
                        (future @start
                                (state/apply-command! "c1" {:type "command" :text "turn left"} 1001 (inc unix))))
                      (range 32))]
    (try
      (deliver start true)
      (let [results (mapv #(deref % 5000 ::timeout) workers)
            world (state/snapshot)]
        (is (not-any? #{::timeout} results))
        (is (= [:up :left] (get-in world [:snakes "p1" :queue])))
        (is (= before (assoc-in world [:snakes "p1" :queue] [])))
        (is (every? #(<= (count (get-in % [:world :snakes "p1" :queue])) 2) results)))
      (finally (doseq [worker workers] (future-cancel worker))))))
