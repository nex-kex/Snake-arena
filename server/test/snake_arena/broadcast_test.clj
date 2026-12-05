(ns snake-arena.broadcast-test
  (:require [clojure.test :refer [deftest is]]
            [snake-arena.broadcast :as broadcast]
            [snake-arena.state :as state]))

(deftest initial-handshake-matches-bot-contract
  (let [world (state/initial-world)]
    (is (= {:type "hello" :protocol_version 1
            :config {:width 40 :height 30 :tick_ms 150 :round_ms 180000
                     :intermission_ms 5000 :spawn_wait_ms 5000 :join_cooldown_ms 5000
                     :max_players 7 :max_name_length 16 :min_food 5 :max_queued_turns 2}}
           (broadcast/hello world)))
    (is (= {:type "state_update" :server_time_ms 1800000000000 :tick 0
            :round {:phase "waiting" :remaining_ms nil}
            :players [] :snakes [] :food [] :scores {}
            :self {:player nil :join_retry_after_ms 0} :last_result nil}
           (broadcast/world->state-update world "c1" 1000 1800000000000)))))

(deftest personalized-projection-hides-internals-and-computes-statuses
  (let [world (-> (state/initial-world)
                  (assoc :round {:number 5 :phase :playing :deadline-ms 2000}
                         :connections {"c1" {:player-id "p2" :join-retry-at-ms 1300}}
                         :players {"p2" {:name "Bot" :kind :bot :score 4 :has-spawned? true}
                                   "p1" {:name "Alice" :kind :human :score 3 :has-spawned? false}}
                         :snakes {"p2" {:body [[2 0] [1 0] [0 0]] :dir :right
                                        :queue [:down] :growth 2}}
                         :entries {"p1" {:stage :spawning :deadline-ms 1500}}
                         :food #{[4 3] [1 2] [4 1]}
                         :last-result {:completed-at-ms 100 :ranking [] :winners []}))
        message (broadcast/world->state-update world "c1" 1000 1800000000000)]
    (is (= {:phase "playing" :remaining_ms 1000} (:round message)))
    (is (= {:player "p2" :join_retry_after_ms 300} (:self message)))
    (is (= [{:id "p1" :name "Alice" :kind "human" :status "spawning"
             :ready false :spawn_remaining_ms 500}
            {:id "p2" :name "Bot" :kind "bot" :status "alive"
             :ready false :spawn_remaining_ms nil}] (:players message)))
    (is (= [{:id "p2" :name "Bot" :body [[2 0] [1 0] [0 0]]
             :dir "right" :alive true}] (:snakes message)))
    (is (= [[1 2] [4 1] [4 3]] (:food message)))
    (is (= {"p1" 3 "p2" 4} (:scores message)))
    (is (= {:completed_at_ms 100 :ranking [] :winners []} (:last_result message)))
    (is (= #{:type :server_time_ms :tick :round :players :snakes :food :scores :self :last_result}
           (set (keys message))))
    (is (= 0 (get-in (broadcast/world->state-update world "c1" 3000 1800000000000)
                    [:self :join_retry_after_ms])))
    (let [intermission (-> world
                           (assoc-in [:round :phase] :intermission)
                           (assoc-in [:entries "p1"] {:stage :ready :deadline-ms nil}))
          players (:players (broadcast/world->state-update intermission "c1" 1000 1000))]
      (is (= ["ready" "alive"] (mapv :status players)))
      (is (every? :ready players)))))

(deftest batch-has-one-common-state-and-only-personalizes-self
  (let [world (-> (state/initial-world)
                  (assoc :tick 12 :round {:number 4 :phase :playing :deadline-ms 2000}
                         :connections {"c2" {:player-id "p2" :join-retry-at-ms 900}
                                       "c10" {:player-id nil :join-retry-at-ms 1200}
                                       "c1" {:player-id "p1" :join-retry-at-ms 1300}}
                         :players {"p1" {:name "Alice" :kind :human :score 4 :has-spawned? true}
                                   "p2" {:name "SnakeBot" :kind :bot :score 0 :has-spawned? false}}
                         :snakes {"p1" {:body [[5 5] [4 5] [3 5]] :dir :right :queue [:up] :growth 2}}
                         :entries {"p2" {:stage :spawning :deadline-ms 1600}}
                         :food #{[9 9] [1 2]}))
        batch (broadcast/state-updates world 1000 1800000000000)
        messages (mapv :message batch)]
    (is (= ["c1" "c10" "c2"] (mapv :to batch)))
    (is (apply = (map #(dissoc % :self) messages)))
    (is (= [{:player "p1" :join_retry_after_ms 300}
            {:player nil :join_retry_after_ms 200}
            {:player "p2" :join_retry_after_ms 0}] (mapv :self messages)))
    (is (= ["alive" "spawning"] (mapv :status (:players (first messages)))))
    (is (= [[1 2] [9 9]] (:food (first messages))))
    (is (= #{:type :server_time_ms :tick :round :players :snakes :food :scores :self :last_result}
           (set (keys (first messages)))))
    (is (= #{:id :name :body :dir :alive} (set (keys (first (:snakes (first messages)))))))
    (doseq [{:keys [to message]} batch]
      (is (= message (broadcast/world->state-update world to 1000 1800000000000))))
    (let [later (broadcast/state-updates (-> world (assoc :tick 13)
                                             (assoc-in [:players "p1" :score] 10)) 1100 1800000000100)]
      (is (= 12 (:tick (first messages))))
      (is (= 4 (get-in (first messages) [:scores "p1"])))
      (is (= 13 (get-in later [0 :message :tick])))))
  (is (= [] (broadcast/state-updates (state/initial-world) 1000 1800000000000))))
