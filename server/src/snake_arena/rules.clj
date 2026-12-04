(ns snake-arena.rules
  "Чистые функции правил игры. Никаких ref/IO. См. docs/game-rules.md"
  (:require [clojure.set :as set]))

(defn occupied-cells [world]
  (into #{} (mapcat :body) (vals (:snakes world))))

(defn spawn-position
  "Первый свободный квадрат 5×5 в порядке (x,y). Еда не мешает спавну.
  Детерминированный выбор воспроизводится при повторе STM-транзакции."
  [world]
  (let [{:keys [width height]} (:config world)
        occupied (occupied-cells world)]
    (first
      (for [x (range (max 0 (- width 4)))
            y (range (max 0 (- height 4)))
            :when (not-any? occupied (for [dx (range 5) dy (range 5)]
                                      [(+ x dx) (+ y dy)]))]
        {:body [[(+ x 3) (+ y 2)] [(+ x 2) (+ y 2)] [(inc x) (+ y 2)]]
         :dir :right :queue [] :growth 0}))))

(defn replenish-food
  "Дополняет еду до min-food свободными клетками в порядке (x,y)."
  [world]
  (let [{:keys [width height min-food]} (:config world)
        blocked (set/union (occupied-cells world) (:food world))
        needed (max 0 (- min-food (count (:food world))))]
    (update world :food into
            (take needed (for [x (range width) y (range height)
                               :when (not (blocked [x y]))] [x y])))))

(defn body-direction
  "Направление от шеи к голове для сохранённого прямого сегмента."
  [{[[hx hy] [nx ny]] :body}]
  (get {[0 -1] :up [0 1] :down [-1 0] :left [1 0] :right}
       [(- hx nx) (- hy ny)]))

;; TODO(У1): (defn opposite? [d1 d2])
;; TODO(У1): (defn enqueue-turn [snake dir])     ; очередь до 2, без разворота на 180°
;; TODO(У1): (defn next-head [head dir])
;; TODO(У1): (defn move-snake [snake ate?])
;; TODO(У1): (defn detect-collisions [world])    ; стены, тела, лоб в лоб
