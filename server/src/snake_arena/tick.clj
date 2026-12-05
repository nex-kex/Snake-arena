(ns snake-arena.tick
  "Чистый игровой шаг: мир и фиксированное время -> мир и описания событий."
  (:require [clojure.set :as set]
            [snake-arena.admission :as admission]
            [snake-arena.rules :as rules]))

(defn- move-world [world]
  (let [previous (:snakes world)
        moved (into {} (map (fn [[id snake]] [id (rules/move-snake snake (:food world))])) previous)
        deaths (rules/detect-collisions world previous moved)
        survivors (apply dissoc moved (keys deaths))
        eaten (into #{} (keep (fn [[_ snake]]
                               (let [head (first (:body snake))]
                                 (when (contains? (:food world) head) head)))) survivors)
        corpses (into #{} (comp (mapcat #(get-in moved [% :body]))
                               (filter #(rules/in-bounds? world %))) (keys deaths))
        world (reduce (fn [world [id snake]]
                        (if (contains? eaten (first (:body snake)))
                          (update-in world [:players id :score] inc) world))
                      (assoc world :snakes survivors) survivors)
        ;; Обычная еда уже учтена в геометрии шага. Еда от трупа учитывается
        ;; после столкновений и пополнит рост только для следующих тиков.
        food (set/union (set/difference (:food world) eaten) corpses)
        world (reduce (fn [world [id snake]]
                        (let [n (count (set/intersection food (set (:body snake))))]
                          (-> world
                              (update-in [:players id :score] + n)
                              (update-in [:snakes id :growth] + n))))
                      world survivors)
        occupied (rules/occupied-cells world)]
    {:world (-> world
                (assoc :food (set/difference food occupied))
                rules/replenish-food
                (update :tick inc))
     :messages [] :close [] :round-results []
     :events (mapv (fn [[id reason]]
                     {:type "event" :kind "death" :player id :reason reason})
                   (sort-by key deaths))}))

(defn step
  "Один игровой тик в playing. Истёкшие фазы и таймауты имеют приоритет.
  На границе раунда шаг не выполняется даже при запуске следующего раунда.
  После движения повторно проверяется спавн на освободившемся месте."
  [world now-ms unix-ms]
  (let [before (admission/advance-time world now-ms unix-ms)]
    (if (or (:phase-expired? before) (not= :playing (get-in before [:world :round :phase])))
      (assoc before :stepped? false)
      (let [moved (move-world (:world before))
            after (admission/advance-time (:world moved) now-ms unix-ms)]
        (assoc (admission/combine before (admission/combine moved after)) :stepped? true)))))
