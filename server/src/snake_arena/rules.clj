(ns snake-arena.rules
  "Чистые функции правил игры. Никаких ref/IO. См. docs/game-rules.md"
  (:require [clojure.set :as set]
            [snake-arena.config :as config]))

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

(def ^:private opposites {:up :down :down :up :left :right :right :left})

(defn opposite? [d1 d2]
  (and (contains? opposites d1) (= (opposites d1) d2)))

(defn relative-direction
  "Поворот на 90° от базового абсолютного направления."
  [base side]
  (get-in {:up {:left :left :right :right}
           :right {:left :up :right :down}
           :down {:left :right :right :left}
           :left {:left :down :right :up}}
          [base side]))

(defn enqueue-turn
  "Добавляет абсолютное направление относительно конца очереди (или курса).
  Повтор, разворот и переполнение не изменяют змейку. Курс и тело не меняются."
  ([snake direction] (enqueue-turn snake direction config/max-queued-turns))
  ([snake direction limit]
   (let [base (or (peek (:queue snake)) (:dir snake))]
     (if (and (contains? opposites direction)
              (< (count (:queue snake)) limit)
              (not= base direction)
              (not (opposite? base direction)))
       (update snake :queue conj direction)
       snake))))

;; TODO(У1): (defn next-head [head dir])
;; TODO(У1): (defn move-snake [snake ate?])
;; TODO(У1): (defn detect-collisions [world])    ; стены, тела, лоб в лоб
