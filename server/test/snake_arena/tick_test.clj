(ns snake-arena.tick-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [snake-arena.broadcast :as broadcast]
            [snake-arena.state :as state]
            [snake-arena.tick :as tick]))

(def unix 1800000000000)
(defn- snake [body direction] {:body body :dir direction :queue [] :growth 0})
(def straight (snake [[5 5] [4 5] [3 5]] :right))

(defn- world-with [snakes]
  (-> (state/initial-world)
      (assoc-in [:config :min-food] 0)
      (assoc :round {:number 1 :phase :playing :deadline-ms 181000}
             :snakes snakes
             :players (into {} (for [id (keys snakes)]
                                 [id {:name (get {"p1" "Alice" "p2" "Bob"} id "Other")
                                      :kind :human :score 0 :has-spawned? true}]))
             :connections (into {} (for [id (keys snakes)]
                                     [(str "c" (subs id 1)) {:player-id id :join-retry-at-ms nil}])))))

(defn- step [world] (tick/step world 1150 (+ unix 150)))
(defn- reasons [out] (into {} (map (juxt :player :reason))
                          (filter #(= "death" (:kind %)) (:events out))))

(use-fixtures :each
  (fn [run-test]
    (with-redefs-fn {#'state/world (ref (assoc-in (world-with {"p1" straight}) [:config :width] 1000))}
      run-test)))

(deftest one-cell-and-one-queued-turn-per-tick
  (let [world (world-with {"p1" (assoc straight :queue [:up :left])})
        first-step (step world)
        second-step (step (:world first-step))
        third-step (step (:world second-step))]
    (is (true? (:stepped? first-step)))
    (is (= [[5 4] [5 5] [4 5]] (get-in first-step [:world :snakes "p1" :body])))
    (is (= :up (get-in first-step [:world :snakes "p1" :dir])))
    (is (= [:left] (get-in first-step [:world :snakes "p1" :queue])))
    (is (= [[4 4] [5 4] [5 5]] (get-in second-step [:world :snakes "p1" :body])))
    (is (= :left (get-in second-step [:world :snakes "p1" :dir])))
    (is (= [] (get-in second-step [:world :snakes "p1" :queue])))
    (is (= [3 4] (get-in third-step [:world :snakes "p1" :body 0])))
    (is (= [1 2 3] (mapv #(get-in % [:world :tick]) [first-step second-step third-step])))
    (is (= [:up :left] (get-in world [:snakes "p1" :queue])) "Исходный снимок неизменен")))

(deftest waiting-intermission-and-round-boundaries-do-not-move
  (let [world (world-with {"p1" straight})]
    (doseq [round [{:number 1 :phase :waiting :deadline-ms nil}
                  {:number 1 :phase :intermission :deadline-ms 2000}]]
      (let [before (assoc world :round round) out (step before)]
        (is (false? (:stepped? out)))
        (is (= before (:world out)))))
    (let [ended (step (assoc-in world [:round :deadline-ms] 1150))
          restarted (tick/step (:world ended) 6150 (+ unix 6150))]
      (is (false? (:stepped? ended)))
      (is (= :intermission (get-in ended [:world :round :phase])))
      (is (= "round_result" (get-in ended [:round-results 0 :type])))
      (is (false? (:stepped? restarted)))
      (is (= 0 (get-in ended [:world :tick]) (get-in restarted [:world :tick])))
      (is (= (:body straight) (get-in restarted [:world :snakes "p1" :body])))
      (is (= :playing (get-in restarted [:world :round :phase]))))))

(deftest food-scores-immediately-but-growth-is-at-most-one-cell
  (let [world (assoc (world-with {"p1" (assoc straight :growth 2)}) :food #{[6 5] [7 5]})
        a (:world (step world)) b (:world (step a)) c (:world (step b))]
    (is (= [4 5 6] (mapv #(count (get-in % [:snakes "p1" :body])) [a b c])))
    (is (= [2 2 1] (mapv #(get-in % [:snakes "p1" :growth]) [a b c])))
    (is (= [1 2 2] (mapv #(get-in % [:players "p1" :score]) [a b c])))
    (is (empty? (:food b)))
    (is (= 3 (count (:body straight))))))

(deftest wall-death-publishes-no-out-of-bounds-snake-or-food
  (let [world (-> (world-with {"p1" (snake [[39 5] [38 5] [37 5]] :right)})
                  (assoc-in [:players "p1" :score] 9))
        out (step world)
        message (broadcast/world->state-update (:world out) "c1" 1150 (+ unix 150))]
    (is (= {"p1" "wall"} (reasons out)))
    (is (empty? (get-in out [:world :snakes])))
    (is (= #{[39 5] [38 5]} (get-in out [:world :food])))
    (is (= [] (:snakes message)))
    (is (= "dead" (get-in message [:players 0 :status])))
    (is (= {"p1" 9} (:scores message)))
    (is (= "p1" (get-in message [:self :player])))
    (is (= :playing (get-in out [:world :round :phase])))
    (is (= 1 (:tick message)))))

(deftest head-to-head-and-head-swap-kill-both-before-body-reasons
  (doseq [[snakes reason food]
          [[{"p1" straight "p2" (snake [[7 5] [8 5] [9 5]] :left)} "head_to_head" #{[6 5]}]
           [{"p1" (snake [[3 3] [2 3] [1 3]] :right)
             "p2" (snake [[4 3] [5 3] [6 3]] :left)} "head_swap" #{}]]]
    (let [world (-> (world-with snakes) (assoc :food food)
                    (assoc-in [:players "p1" :score] 8))
          out (step world)]
      (is (= {"p1" reason "p2" reason} (reasons out)))
      (is (= ["p1" "p2"] (mapv :player (:events out))))
      (is (empty? (get-in out [:world :snakes])))
      (is (= 8 (get-in out [:world :players "p1" :score])))
      (is (= 0 (get-in out [:world :players "p2" :score]))))))

(deftest own-tail-is-free-only-when-it-vacates
  (let [s (assoc (snake [[3 3] [2 3] [2 4] [3 4]] :right) :queue [:down])
        safe (step (world-with {"p1" s}))
        blocked (step (world-with {"p1" (assoc s :growth 1)}))]
    (is (empty? (:events safe)))
    (is (= [[3 4] [3 3] [2 3] [2 4]] (get-in safe [:world :snakes "p1" :body])))
    (is (= {"p1" "self_body"} (reasons blocked)))))

(deftest another-tail-is-free-only-when-it-vacates
  (let [a (snake [[3 4] [3 5] [3 6]] :up)
        b (snake [[5 3] [4 3] [3 3]] :right)
        safe (step (world-with {"p1" a "p2" b}))
        blocked (step (world-with {"p1" a "p2" (assoc b :growth 1)}))]
    (is (empty? (:events safe)))
    (is (= 2 (count (get-in safe [:world :snakes]))))
    (is (= {"p1" "other_body"} (reasons blocked)))))

(deftest corpses-on-survivor-body-are-eaten-with-growth-starting-next-tick
  (let [a (snake [[4 4] [4 5] [4 6]] :up)
        b (snake [[5 3] [4 3] [3 3]] :right)
        out (step (world-with {"p1" a "p2" b}))
        next-world (:world (step (:world out)))]
    (is (= {"p1" "other_body"} (reasons out)))
    (is (= 3 (count (get-in out [:world :snakes "p2" :body]))))
    (is (= 1 (get-in out [:world :players "p2" :score])
               (get-in out [:world :snakes "p2" :growth])))
    (is (= #{[4 4] [4 5]} (get-in out [:world :food])))
    (is (= 4 (count (get-in next-world [:snakes "p2" :body]))))
    (is (= 0 (get-in next-world [:snakes "p2" :growth])))))

(deftest dying-snakes-still-block-others-in-the-same-step
  (let [out (step (world-with {"p1" (snake [[39 5] [38 5] [37 5]] :right)
                               "p2" (snake [[39 6] [39 7] [39 8]] :up)}))]
    (is (= {"p1" "wall" "p2" "other_body"} (reasons out)))
    (is (empty? (get-in out [:world :snakes])))
    (is (every? (fn [[x y]] (and (< x 40) (< y 30) (<= 0 x) (<= 0 y)))
                (get-in out [:world :food])))))

(defn- pending-world [deadline]
  (-> (world-with {"p1" (snake [[4 2] [3 2] [2 2]] :right)})
      (assoc-in [:config :width] 5)
      (assoc-in [:config :height] 5)
      (assoc-in [:players "p2"] {:name "Bob" :kind :bot :score 8 :has-spawned? false})
      (assoc-in [:connections "c2"] {:player-id "p2" :join-retry-at-ms nil})
      (assoc-in [:entries "p2"] {:stage :spawning :order 1 :received-at-ms 1000
                                 :received-second (quot unix 1000) :deadline-ms deadline})
      (assoc :next-entry-order 2)))

(deftest freed-area-spawns-pending-player-after-movement-but-not-at-timeout
  (let [spawned (step (pending-world 1151))
        expired (step (pending-world 1150))]
    (is (= [3 2] (get-in spawned [:world :snakes "p2" :body 0])) "Новая змейка не двигалась задним числом")
    (is (= 3 (count (get-in spawned [:world :snakes "p2" :body]))))
    (is (= 1 (get-in spawned [:world :players "p2" :score])))
    (is (= #{["p1" "death"] ["p2" "spawn"]} (set (map (juxt :player :kind) (:events spawned)))))
    (is (= "spawn_timeout" (get-in expired [:messages 0 :message :code])))
    (is (= ["c2"] (:close expired)))
    (is (not (contains? (get-in expired [:world :players]) "p2"))))
  (let [out (step (-> (pending-world 1150) (assoc-in [:round :deadline-ms] 1150)))]
    (is (= "spawn_cancelled" (get-in out [:messages 0 :message :code])))
    (is (false? (:stepped? out)))
    (is (empty? (:close out)))))

(deftest food-is-replenished-and-movement-is-independent-of-map-order
  (let [a straight b (snake [[8 8] [8 9] [8 10]] :up)
        world (assoc-in (world-with (array-map "p1" a "p2" b)) [:config :min-food] 5)
        out (step world)]
    (is (= out (step (assoc world :snakes (array-map "p2" b "p1" a)))))
    (is (= 5 (count (get-in out [:world :food]))))
    (is (not-any? (get-in out [:world :food]) (mapcat :body (vals (get-in out [:world :snakes])))))))

(deftest concurrent-transactions-do-not-lose-game-steps
  (let [start (promise)
        workers (mapv (fn [_] (future @start (state/advance-world! 1150 (+ unix 150)))) (range 20))]
    (try
      (deliver start true)
      (let [outs (mapv #(deref % 5000 ::timeout) workers)]
        (is (not-any? #{::timeout} outs))
        (is (= 20 (:tick (state/snapshot))))
        (is (= [25 5] (get-in (state/snapshot) [:snakes "p1" :body 0])))
        (is (= (set (range 1 21)) (set (map #(get-in % [:world :tick]) outs)))))
      (finally (doseq [worker workers] (future-cancel worker))))))
