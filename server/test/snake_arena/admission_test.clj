(ns snake-arena.admission-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [snake-arena.admission :as admission]
            [snake-arena.rules :as rules]
            [snake-arena.state :as state]))

(def unix 1800000000000)

(defn- empty-lobby []
  (assoc (state/initial-world) :next-connection-id 11
         :connections (into {} (for [n (range 1 11)]
                                  [(str "c" n) {:player-id nil :join-retry-at-ms nil}]))))

(defn- join
  ([world id player-name] (join world id player-name 1000 unix))
  ([world id player-name now unix-ms]
   (admission/join-player world id {:name player-name :kind "human"} false now unix-ms)))

(defn- codes [out] (mapv #(get-in % [:message :code]) (filter #(= "error" (get-in % [:message :type])) (:messages out))))

(defn- tiny-lobby []
  (-> (empty-lobby) (assoc-in [:config :width] 5) (assoc-in [:config :height] 5)))

(defn- pending-lobby []
  (let [world (:world (join (tiny-lobby) "c1" "Alice"))]
    (:world (join world "c2" "Bob" 1100 (+ unix 1000)))))

(use-fixtures :each
  (fn [run-test] (with-redefs-fn {#'state/world (ref (empty-lobby))} run-test)))

(deftest first-admission-starts-round-and-spawns
  (let [out (admission/join-player (empty-lobby) "c1" {:name "SnakeBot" :kind "bot"} false 1000 unix)
        world (:world out) snake (get-in world [:snakes "p1"])]
    (is (= {:number 1 :phase :playing :deadline-ms 181000} (:round world)))
    (is (= {:name "SnakeBot" :kind :bot :score 0 :has-spawned? true} (get-in world [:players "p1"])))
    (is (= {:player-id "p1" :join-retry-at-ms nil} (get-in world [:connections "c1"])))
    (is (= ["welcome" "entry_result"] (mapv #(get-in % [:message :type]) (:messages out))))
    (is (= {:type "entry_result" :player "p1" :status "alive" :spawn_remaining_ms nil}
           (get-in out [:messages 1 :message])))
    (is (= ["join" "spawn"] (mapv :kind (:events out))))
    (is (= 3 (count (:body snake))))
    (is (= :right (:dir snake) (rules/body-direction snake)))
    (is (= [] (:queue snake)))
    (is (= 0 (:growth snake) (:tick world)))
    (is (empty? (:entries world)))
    (is (= 5 (count (:food world))))
    (is (not-any? (:food world) (:body snake)))
    (is (= 2 (:next-player-id world) (:next-entry-order world)))
    (is (= {1 {:player-id "p1" :received-second (quot unix 1000)}} (:spawn-claims world)))))

(deftest later-admission-preserves-timer-and-earlier-player
  (let [first-world (-> (:world (join (empty-lobby) "c1" "Alice"))
                        (assoc-in [:players "p1" :score] 9))
        second-world (:world (join first-world "c2" "alice" 2000 (+ unix 1000)))]
    (is (= (:round first-world) (:round second-world)))
    (is (= (get-in first-world [:players "p1"]) (get-in second-world [:players "p1"])))
    (is (= 2 (count (:players second-world)) (count (:snakes second-world))))
    (is (= 6 (count (rules/occupied-cells second-world))))))

(deftest validation-does-not-reserve-name-place-or-identifiers
  (doseq [player-name [nil "" "A1" "Алиса" "Alice Smith" "Alice_" "abcdefghijklmnopq" 12]]
    (let [out (admission/join-player (empty-lobby) "c1" {:name player-name :kind "bot"} false 1000 unix)]
      (is (= ["invalid_name"] (codes out)))
      (is (= (empty-lobby) (assoc-in (:world out) [:connections "c1" :join-retry-at-ms] nil)))
      (is (= 5000 (get-in out [:messages 0 :message :retry_after_ms])))))
  (doseq [kind [nil "robot" "BOT" :bot 1]]
    (is (= ["invalid_kind"]
           (codes (admission/join-player (empty-lobby) "c1" {:name "Bot" :kind kind} false 1000 unix)))))
  (is (empty? (codes (join (empty-lobby) "c1" "abcdefghijklmnop")))))

(deftest cooldown-is-not-extended-and-boundary-is-allowed
  (let [failed (:world (join (empty-lobby) "c1" "bad1"))
        early (join failed "c1" "Alice" 5999 (+ unix 4999))
        allowed (join (:world early) "c1" "Alice" 6000 (+ unix 5000))]
    (is (= ["join_cooldown"] (codes early)))
    (is (= 1 (get-in early [:messages 0 :message :retry_after_ms])))
    (is (= failed (:world early)))
    (is (empty? (codes allowed)))
    (is (= "p1" (get-in allowed [:world :connections "c1" :player-id])))
    (is (nil? (get-in allowed [:world :connections "c1" :join-retry-at-ms])))))

(deftest duplicate-and-identity-checks-preserve-participation
  (let [world (-> (:world (join (empty-lobby) "c1" "Alice"))
                  (assoc-in [:players "p1" :score] 8))]
    (doseq [[message code] [[{:name "bad1" :kind "bad"} "invalid_name"]
                            [{:name "Alice" :kind "bad"} "invalid_kind"]
                            [{:name "Bob" :kind "human"} "identity_mismatch"]
                            [{:name "Alice" :kind "bot"} "identity_mismatch"]
                            [{:name "Alice" :kind "human"} "already_alive"]]]
      (let [out (admission/join-player world "c1" message false 1000 unix)]
        (is (= [code] (codes out)))
        (is (= world (assoc-in (:world out) [:connections "c1" :join-retry-at-ms] nil)))))
    (is (= ["name_taken"] (codes (join world "c2" "Alice"))))))

(deftest pending-entry-retains-order-deadline-and-score
  (let [world (assoc-in (pending-lobby) [:players "p2" :score] 9)
        out (join world "c2" "Bob" 1200 (+ unix 1100))]
    (is (= ["already_pending"] (codes out)))
    (is (= (get-in world [:entries "p2"]) (get-in out [:world :entries "p2"])))
    (is (= 9 (get-in out [:world :players "p2" :score])))
    (is (= 2 (count (:players (:world out)))))
    (is (= :spawning (get-in out [:world :entries "p2" :stage])))))

(deftest successful-spawn-eats-under-entire-body-and-resets-at-spawn
  (let [world (-> (:world (join (empty-lobby) "c1" "Alice"))
                  (assoc :snakes {} :food #{[1 2] [2 2] [3 2] [9 9]})
                  (assoc-in [:config :min-food] 0)
                  (assoc-in [:players "p1" :score] 50))
        out (admission/join-player world "c1" nil true 2000 (+ unix 1000))]
    (is (= 3 (get-in out [:world :players "p1" :score])
               (get-in out [:world :snakes "p1" :growth])))
    (is (= #{[9 9]} (get-in out [:world :food])))
    (is (= ["respawn"] (mapv :kind (:events out))))
    (is (= ["entry_result"] (mapv #(get-in % [:message :type]) (:messages out))))
    (is (= 2 (get-in out [:world :next-player-id])))))

(deftest same-second-conflict-requires-an-actual-competing-body
  (let [first-world (:world (join (tiny-lobby) "c1" "Alice"))
        conflict (join first-world "c2" "Bob" 1001 (+ unix 1))]
    (is (= ["spawn_conflict"] (codes conflict)))
    (is (= ["c2"] (:close conflict)))
    (is (= #{"p1"} (set (keys (get-in conflict [:world :players])))))
    (is (= (get-in first-world [:snakes "p1"]) (get-in conflict [:world :snakes "p1"])))
    (is (not (contains? (get-in conflict [:world :connections]) "c2"))))
  (let [small (-> (tiny-lobby) (assoc-in [:config :width] 4))
        world (:world (join small "c1" "Alice"))
        second (join world "c2" "Bob")]
    (is (empty? (codes second)))
    (is (= 2 (count (get-in second [:world :entries])))))
  (is (= 2 (count (:snakes (:world (join (:world (join (empty-lobby) "c1" "Alice")) "c2" "Bob")))))))

(deftest queued-spawn-uses-freed-space-but-never-at-timeout
  (let [world (pending-lobby)
        freed (:world (admission/disconnect world "c1"))
        spawned (admission/advance-time freed 6099 (+ unix 5099))
        timed-out (admission/advance-time freed 6100 (+ unix 5100))]
    (is (= "Bob" (get-in spawned [:world :players "p2" :name])))
    (is (contains? (get-in spawned [:world :snakes]) "p2"))
    (is (empty? (get-in spawned [:world :entries])))
    (is (= ["spawn_timeout"] (codes timed-out)))
    (is (= ["c2"] (:close timed-out)))
    (is (empty? (get-in timed-out [:world :players])))
    (is (= :waiting (get-in timed-out [:world :round :phase])))
    (is (= 3 (get-in timed-out [:world :next-player-id])))))

(deftest round-end-precedes-spawn-timeout-and-freezes-result
  (let [world (-> (pending-lobby)
                  (assoc-in [:round :deadline-ms] 6100)
                  (assoc-in [:players "p1" :score] 7)
                  (assoc-in [:players "p2" :score] 7))
        out (admission/advance-time world 6100 (+ unix 5100))
        rating (get-in out [:world :last-result])]
    (is (= ["spawn_cancelled"] (codes out)))
    (is (empty? (:close out)))
    (is (= :intermission (get-in out [:world :round :phase])))
    (is (= 11100 (get-in out [:world :round :deadline-ms])))
    (is (empty? (get-in out [:world :entries])))
    (is (= ["p1" "p2"] (:winners rating)))
    (is (= [1 1] (mapv :rank (:ranking rating))))
    (is (= 0 (get-in out [:world :tick])))
    (is (= (get-in world [:snakes "p1"]) (get-in out [:world :snakes "p1"])))
    (is (= rating (get-in (admission/disconnect (:world out) "c1") [:world :last-result])))))

(deftest ready-entry-and-live-snake-carry-over-correctly
  (let [world (-> (empty-lobby)
                  (assoc :round {:number 2 :phase :intermission :deadline-ms 5000}
                         :players {"p1" {:name "Alice" :kind :human :score 9 :has-spawned? true}}
                         :snakes {"p1" {:body [[7 5] [6 5] [5 5]] :dir :up :queue [:left] :growth 3}}
                         :last-result {:completed-at-ms unix :ranking [] :winners []}
                         :next-player-id 2)
                  (assoc-in [:connections "c1" :player-id] "p1"))
        ready (join world "c2" "Bob" 4000 unix)
        repeated (join (:world ready) "c2" "Bob" 4001 unix)
        started (admission/advance-time (:world ready) 5000 (+ unix 1000))]
    (is (= "ready" (get-in ready [:messages 1 :message :status])))
    (is (nil? (get-in ready [:world :entries "p2" :deadline-ms])))
    (is (= ["already_pending"] (codes repeated)))
    (is (= 9 (get-in ready [:world :players "p1" :score])))
    (is (= {:number 3 :phase :playing :deadline-ms 185000} (get-in started [:world :round])))
    (is (= :right (get-in started [:world :snakes "p1" :dir])))
    (is (= [] (get-in started [:world :snakes "p1" :queue])))
    (is (= 3 (get-in started [:world :snakes "p1" :growth])))
    (is (= 0 (get-in started [:world :players "p1" :score])))
    (is (= ["spawn"] (mapv :kind (:events started))))
    (is (= (:last-result world) (get-in started [:world :last-result])))))

(deftest join-at-phase-boundary-is-not-admitted-retroactively
  (let [world (:world (join (empty-lobby) "c1" "Alice"))
        at-end (join world "c2" "Bob" 181000 (+ unix 180000))]
    (is (= ["phase_expired"] (codes at-end)))
    (is (= 1 (count (get-in at-end [:world :players]))))
    (is (nil? (get-in at-end [:world :connections "c2" :join-retry-at-ms]))))
  (let [world (assoc (empty-lobby) :round {:number 1 :phase :intermission :deadline-ms 5000})
        out (join world "c1" "Alice" 5000 unix)]
    (is (= ["phase_expired"] (codes out)))
    (is (= :waiting (get-in out [:world :round :phase])))
    (is (empty? (get-in out [:world :players])))))

(deftest unconfirmed-dead-player-is-evicted-at-end-of-intermission
  (let [world (-> (:world (join (empty-lobby) "c1" "Alice"))
                  (assoc :snakes {} :round {:number 1 :phase :intermission :deadline-ms 5000}))
        out (admission/join-player world "c1" nil true 5000 unix)]
    (is (= ["not_ready"] (codes out)))
    (is (= ["c1"] (:close out)))
    (is (empty? (get-in out [:world :players])))
    (is (= :waiting (get-in out [:world :round :phase])))))

(deftest respawn-before-admission-has-cooldown
  (let [out (admission/join-player (empty-lobby) "c1" nil true 1000 unix)]
    (is (= ["not_joined"] (codes out)))
    (is (= 6000 (get-in out [:world :connections "c1" :join-retry-at-ms])))
    (is (empty? (get-in out [:world :players])))))

(deftest concurrent-admissions-reserve-one-name-or-last-slot-atomically
  (doseq [same-name? [true false]]
    (with-redefs-fn {#'state/world (ref (cond-> (empty-lobby)
                                        (not same-name?) (assoc-in [:config :max-players] 1)))}
      (fn []
        (let [start (promise)
              workers [(future @start (state/join-player! "c1" {:name "Alice" :kind "human"} 1000 unix))
                       (future @start (state/join-player! "c2" {:name (if same-name? "Alice" "Bob") :kind "bot"} 1000 unix))]]
          (try
            (deliver start true)
            (let [outs (mapv #(deref % 5000 ::timeout) workers)]
              (is (not-any? #{::timeout} outs))
              (is (= [(if same-name? "name_taken" "arena_full")] (vec (mapcat codes outs))))
              (is (= 1 (count (:players (state/snapshot))) (count (:snakes (state/snapshot)))))
              (is (= 2 (:next-player-id (state/snapshot)) (:next-entry-order (state/snapshot)))))
            (finally (doseq [worker workers] (future-cancel worker)))))))))
