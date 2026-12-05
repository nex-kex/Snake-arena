(ns snake-arena.broadcast
  "Чистые проекции снимка мира в сообщения протокола v1."
  (:require [clojure.string :as str]))

(defn- wire-value [value]
  (cond
    (map? value) (into {} (map (fn [[k v]]
                               [(if (keyword? k)
                                  (keyword (str/replace (name k) "-" "_")) k)
                                (wire-value v)])) value)
    (keyword? value) (name value)
    (sequential? value) (mapv wire-value value)
    :else value))

(defn hello [world]
  {:type "hello" :protocol_version 1 :config (wire-value (:config world))})

(defn- remaining [deadline now-ms]
  (when deadline (max 0 (- deadline now-ms))))

(defn scores
  "Текущий счёт и рейтинг: очки по убыванию, ID лексикографически; места 1,1,3."
  [world]
  (let [players (sort-by (fn [[id player]] [(- (:score player)) id]) (:players world))]
    {:type "scores"
     :scores (into {} (map (fn [[id player]] [id (:score player)])) players)
     :ranking (mapv (fn [[id player]]
                      {:player id :name (:name player) :score (:score player)
                       :rank (inc (count (filter #(> (:score (val %)) (:score player)) players)))})
                    players)}))

(defn world->state-update
  "Общая часть полного снимка из одного мира и фиксированных часов.
  Арность с connection-id сохраняет персональный формат протокола v1.
  Внутренние сроки, очереди, рост и номер раунда не публикуются."
  ([world now-ms unix-ms]
   (let [phase (get-in world [:round :phase])]
     {:type "state_update"
      :server_time_ms unix-ms
      :tick (:tick world)
      :round {:phase (name phase)
              :remaining_ms (remaining (get-in world [:round :deadline-ms]) now-ms)}
      :players (mapv (fn [[id player]]
                       (let [snake (get-in world [:snakes id])
                             entry (get-in world [:entries id])
                             stage (:stage entry)]
                         {:id id :name (:name player) :kind (name (:kind player))
                          :status (cond snake "alive" stage (name stage) :else "dead")
                          :ready (boolean (and (= phase :intermission)
                                               (or snake (= stage :ready))))
                          :spawn_remaining_ms (when (= stage :spawning)
                                                (remaining (:deadline-ms entry) now-ms))}))
                     (sort-by key (:players world)))
      :snakes (mapv (fn [[id snake]]
                      {:id id :name (get-in world [:players id :name])
                       :body (:body snake) :dir (name (:dir snake)) :alive true})
                    (sort-by key (:snakes world)))
      :food (vec (sort (:food world)))
      :scores (into {} (map (fn [[id player]] [id (:score player)])) (:players world))
      :last_result (wire-value (:last-result world))}))
  ([world connection-id now-ms unix-ms]
   (let [common (world->state-update world now-ms unix-ms)
         connection (get-in world [:connections connection-id])]
     (assoc common :self
            {:player (:player-id connection)
             :join_retry_after_ms (or (remaining (:join-retry-at-ms connection) now-ms) 0)}))))

(defn state-updates
  "Пакет персональных снимков всех открытых соединений.
  Общие поля собираются один раз до отправок; добавляется только self.
  Пакет остаётся снимком переданного мира, даже если позже мир изменится."
  [world now-ms unix-ms]
  (if (empty? (:connections world))
    []
    (let [common (world->state-update world now-ms unix-ms)]
      (mapv (fn [[id connection]]
              {:to id
               :message (assoc common :self
                               {:player (:player-id connection)
                                :join_retry_after_ms (or (remaining (:join-retry-at-ms connection) now-ms) 0)})})
            (sort-by key (:connections world))))))
