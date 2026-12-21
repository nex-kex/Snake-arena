(ns snake-arena.rules
  "Чистые функции правил игры. Никаких ref/IO. См. docs/game-rules.md"
  (:require [clojure.set :as set]
            [snake-arena.config :as config])
  (:import [java.util ArrayList Collections Random]))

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
  "Дополняет еду до min-food случайными свободными клетками.
  Выбор из одного и того же мира воспроизводится при повторе транзакции."
  [world]
  (let [{:keys [width height min-food]} (:config world)
        needed (- min-food (count (:food world)))]
    (if (pos? needed)
      (let [blocked (set/union (occupied-cells world) (:food world))
            free-cells (ArrayList. (vec (for [x (range width) y (range height)
                                             :when (not (blocked [x y]))]
                                         [x y])))]
        (if (.isEmpty free-cells)
          world
          (let [random (Random. (long (get world :food-seed 0)))]
            (Collections/shuffle free-cells random)
            (-> world
                (update :food into (take needed free-cells))
                (assoc :food-seed (.nextLong random))))))
      world)))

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

(defn next-head [[x y] direction]
  (let [[dx dy] (get {:up [0 -1] :down [0 1] :left [-1 0] :right [1 0]} direction)]
    [(+ x dx) (+ y dy)]))

(defn in-bounds? [world [x y]]
  (and (<= 0 x) (< x (get-in world [:config :width]))
       (<= 0 y) (< y (get-in world [:config :height]))))

(defn move-snake
  "Один поворот и один шаг. Геометрия учитывает еду в следующей клетке;
  начисление очков выполняется только после определения выживших."
  [snake food]
  (let [direction (or (first (:queue snake)) (:dir snake))
        head (next-head (first (:body snake)) direction)
        growth (+ (:growth snake) (if (contains? food head) 1 0))]
    (assoc snake
           :dir direction
           :queue (if (seq (:queue snake)) (subvec (:queue snake) 1) [])
           :body (into [head] (if (pos? growth) (:body snake) (pop (:body snake))))
           :growth (max 0 (dec growth)))))

(defn detect-collisions
  "Причины смерти по приоритету v1; все головы уже сдвинуты одновременно.
  Тела погибающих также участвуют в проверке. Освобождённые хвосты уже удалены."
  [world previous moved]
  (let [heads (frequencies (map (comp first :body val) moved))]
    (into {}
          (keep
            (fn [[id snake]]
              (let [head (first (:body snake))
                    others (dissoc moved id)
                    reason (cond
                             (not (in-bounds? world head)) "wall"
                             (> (get heads head 0) 1) "head_to_head"
                             (some (fn [[other-id other]]
                                     (and (= head (first (:body (get previous other-id))))
                                          (= (first (:body other)) (first (:body (get previous id))))))
                                   others) "head_swap"
                             (some #{head} (rest (:body snake))) "self_body"
                             (some (fn [[_ other]] (some #{head} (rest (:body other)))) others) "other_body")]
                (when reason [id reason]))))
          moved)))
