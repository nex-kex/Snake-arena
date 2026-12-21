(ns snake-arena.rules-test
  (:require [clojure.test :refer [deftest is]]
            [snake-arena.rules :as rules]
            [snake-arena.state :as state]))

(deftest spawn-needs-entire-free-five-by-five-area
  (let [world (-> (state/initial-world)
                  (assoc-in [:config :width] 5)
                  (assoc-in [:config :height] 5))]
    (is (some? (rules/spawn-position (assoc world :food #{[1 2] [2 2] [3 2]}))))
    ;; Тело лежит вне будущего тела новичка, но внутри области 5×5.
    (is (nil? (rules/spawn-position
                (assoc world :snakes {"p1" {:body [[0 0] [0 1] [0 2]]}}))))
    (is (nil? (rules/spawn-position (assoc-in world [:config :width] 4))))
    (is (nil? (rules/spawn-position (assoc-in world [:config :height] 4))))))

(deftest food-is-unique-in-bounds-and-outside-bodies-even-on-full-board
  (let [world (-> (state/initial-world)
                  (assoc :snakes {"p1" {:body [[2 0] [1 0] [0 0]]}} :food #{[4 4]})
                  (assoc-in [:config :width] 5)
                  (assoc-in [:config :height] 5)
                  (assoc-in [:config :min-food] 100))
        food (:food (rules/replenish-food world))]
    (is (= 22 (count food)))
    (is (every? (fn [[x y]] (and (<= 0 x 4) (<= 0 y 4))) food))
    (is (not-any? food (rules/occupied-cells world)))
    (is (contains? food [4 4]))
    (is (= food (:food (rules/replenish-food (assoc world :food food)))))))

(deftest food-sampling-reproduces-retries-and-advances-between-refills
  (let [world (state/initial-world)
        first-fill (rules/replenish-food world)
        second-fill (rules/replenish-food (assoc first-fill :food #{}))]
    (is (= first-fill (rules/replenish-food world)))
    (is (= first-fill (rules/replenish-food first-fill)))
    (is (= 5 (count (:food first-fill)) (count (:food second-fill))))
    (is (not= (:food first-fill) (:food second-fill)))
    (is (not= (:food first-fill)
              (:food (rules/replenish-food (assoc world :food-seed 1)))))))

(deftest direction-pairs-and-relative-turns
  (let [opposites {:up :down :right :left :down :up :left :right}]
    (doseq [a [:up :right :down :left] b [:up :right :down :left]]
      (is (= (= b (opposites a)) (rules/opposite? a b)))))
  (is (false? (rules/opposite? nil nil)))
  (doseq [[base left right] [[:up :left :right] [:right :up :down]
                            [:down :right :left] [:left :down :up]]]
    (is (= left (rules/relative-direction base :left)))
    (is (= right (rules/relative-direction base :right)))))
