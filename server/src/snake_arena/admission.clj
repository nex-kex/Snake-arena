(ns snake-arena.admission
  "Чистые переходы входа, спавна и фаз раунда. Часы передаются аргументами.
  Результат содержит мир и описания отправок; IO выполняет net после commit."
  (:require [snake-arena.broadcast :as broadcast]
            [snake-arena.rules :as rules]))

(defn- result [world]
  {:world world :messages [] :events [] :round-results [] :close []})

(defn- combine [before after]
  (-> after
      (assoc :phase-expired? (or (:phase-expired? before) (:phase-expired? after)))
      (update :messages #(into (:messages before) %))
      (update :events #(into (:events before) %))
      (update :round-results #(into (:round-results before) %))
      (update :close #(into (:close before) %))))

(defn- event [kind player]
  {:type "event" :kind kind :player player :reason nil})

(defn disconnect
  "Удаление без еды и без изменения сохранённого рейтинга. Идемпотентно."
  [world connection-id]
  (if-not (contains? (:connections world) connection-id)
    (result world)
    (let [player-id (get-in world [:connections connection-id :player-id])
          updated (cond-> (update world :connections dissoc connection-id)
                    player-id
                    (-> (update :players dissoc player-id)
                        (update :snakes dissoc player-id)
                        (update :entries dissoc player-id)
                        (update :spawn-claims
                                #(into {} (remove (fn [[_ claim]]
                                                    (= player-id (:player-id claim)))) %))))
          updated (if (and (= :playing (get-in updated [:round :phase]))
                           (empty? (:players updated)))
                    (update updated :round assoc :phase :waiting :deadline-ms nil)
                    updated)]
      (assoc (result updated) :connection-id connection-id
             :events (if player-id [(event "leave" player-id)] [])))))

(defn- connection-for [world player-id]
  (some (fn [[id connection]] (when (= player-id (:player-id connection)) id))
        (:connections world)))

(defn- error [out connection-id code now-ms cooldown? disconnect?]
  (let [world (:world out)
        world (if cooldown?
                (assoc-in world [:connections connection-id :join-retry-at-ms]
                          (+ now-ms (get-in world [:config :join-cooldown-ms])))
                world)
        retry-at (get-in world [:connections connection-id :join-retry-at-ms])]
    (-> out
        (assoc :world world)
        (update :messages conj
                {:to connection-id
                 :message {:type "error" :code code :message code
                           :retry_after_ms (if (and retry-at (not disconnect?))
                                             (max 0 (- retry-at now-ms)) 0)
                           :disconnect disconnect?}}))))

(defn- evict [out player-id code now-ms]
  (if-let [id (connection-for (:world out) player-id)]
    (let [out (error out id code now-ms false true)]
      (-> (combine out (disconnect (:world out) id))
          (update :close conj id)))
    out))

(defn- prune-claims [world unix-ms]
  (let [seconds (conj (into #{} (map :received-second) (vals (:entries world)))
                      (quot unix-ms 1000))]
    (update world :spawn-claims
            #(into {} (filter (fn [[_ claim]] (seconds (:received-second claim)))) %))))

(defn- spawn-conflict? [world entry]
  ;; Совпадение секунды само по себе не является конфликтом: проверяем,
  ;; что тела успешных запросов этой секунды действительно заняли место.
  (let [competitors (into #{} (keep (fn [[_ claim]]
                                     (when (= (:received-second entry) (:received-second claim))
                                       (:player-id claim))))
                          (:spawn-claims world))]
    (and (seq competitors)
         (rules/spawn-position (update world :snakes #(apply dissoc % competitors))))))

(defn- spawn-one [out player-id entry]
  (let [world (:world out)]
    (if-let [snake (rules/spawn-position world)]
      (let [eaten (count (filter (:food world) (:body snake)))
            kind (if (get-in world [:players player-id :has-spawned?]) "respawn" "spawn")]
        (-> out
            (assoc :world (-> world
                              (update :entries dissoc player-id)
                              (assoc-in [:snakes player-id] (assoc snake :growth eaten))
                              (assoc-in [:players player-id :score] eaten)
                              (assoc-in [:players player-id :has-spawned?] true)
                              (update :food #(apply disj % (:body snake)))
                              (assoc-in [:spawn-claims (:order entry)]
                                        {:player-id player-id :received-second (:received-second entry)})
                              rules/replenish-food))
            (update :events conj (event kind player-id))))
      out)))

(defn- process-spawns [out now-ms unix-ms]
  (let [entries (sort-by (fn [[_ e]] [(:received-at-ms e) (:order e)])
                         (:entries (:world out)))
        out (reduce (fn [out [id entry]]
                      (if (and (= :spawning (:stage entry)) (>= now-ms (:deadline-ms entry)))
                        (evict out id "spawn_timeout" now-ms) out))
                    out entries)]
    (-> (reduce (fn [out [id entry]]
                  (if (and (= :spawning (:stage entry))
                           (contains? (:entries (:world out)) id))
                    (cond
                      (rules/spawn-position (:world out)) (spawn-one out id entry)
                      (spawn-conflict? (:world out) entry) (evict out id "spawn_conflict" now-ms)
                      :else out)
                    out))
                out entries)
        (update :world prune-claims unix-ms))))

(defn- start-round [world now-ms]
  (-> world
      (update :round (fn [round] {:number (inc (:number round)) :phase :playing
                                 :deadline-ms (+ now-ms (get-in world [:config :round-ms]))}))
      (update :players #(into {} (map (fn [[id p]] [id (assoc p :score 0)])) %))
      (update :snakes #(into {} (map (fn [[id s]]
                                      [id (assoc s :queue [] :dir (rules/body-direction s))])) %))
      (update :entries #(into {} (map (fn [[id e]]
                                       [id (assoc e :stage :spawning
                                                  :deadline-ms (+ now-ms (get-in world [:config :spawn-wait-ms])))])) %))
      (assoc :spawn-claims {} :food #{})
      rules/replenish-food))

(defn- ranking [world unix-ms]
  (let [players (sort-by (fn [[id p]] [(- (:score p)) id]) (:players world))
        rows (mapv (fn [[id p]]
                     {:player id :name (:name p) :score (:score p)
                      :rank (inc (count (filter #(> (:score (val %)) (:score p)) players)))}) players)
        best (:score (first rows))]
    {:completed-at-ms unix-ms :ranking rows
     :winners (mapv :player (filter #(= best (:score %)) rows))}))

(defn- end-round [world now-ms unix-ms]
  (let [deadline (get-in world [:round :deadline-ms])
        rating (ranking world (- unix-ms (- now-ms deadline)))
        waiting (keys (:entries world))
        updated (-> world
                    (assoc :last-result rating :entries {} :spawn-claims {})
                    (update :round assoc :phase :intermission
                            :deadline-ms (+ deadline (get-in world [:config :intermission-ms]))))
        out (assoc (result updated) :round-results
                   [{:type "round_result" :result (:last_result
                                                   (broadcast/world->state-update
                                                     updated nil now-ms unix-ms))}])]
    (reduce (fn [out player-id]
              (error out (connection-for world player-id) "spawn_cancelled" now-ms false false))
            out (sort waiting))))

(defn- end-intermission [world now-ms]
  (let [unready (remove #(or (contains? (:snakes world) %)
                            (= :ready (get-in world [:entries % :stage])))
                       (sort (keys (:players world))))
        out (reduce #(evict %1 %2 "not_ready" now-ms) (result world) unready)]
    (update out :world
            #(if (seq (:players %)) (start-round % now-ms)
                 (update % :round assoc :phase :waiting :deadline-ms nil)))))

(defn advance-time
  "Сначала истёкшие фазы, затем таймауты и спавн. Не двигает змейки и tick.
  :phase-expired? позволяет отклонить действие на границе смены фазы."
  [world now-ms unix-ms]
  (loop [out (result world)]
    (let [{:keys [phase deadline-ms]} (:round (:world out))]
      (if (and deadline-ms (>= now-ms deadline-ms))
        (recur (assoc (combine out
                               (case phase
                                 :playing (end-round (:world out) now-ms unix-ms)
                                 :intermission (end-intermission (:world out) now-ms)))
                      :phase-expired? true))
        (process-spawns out now-ms unix-ms)))))

(defn- admission-error [world connection-id message respawn? now-ms]
  (let [player-id (get-in world [:connections connection-id :player-id])
        player (get-in world [:players player-id])
        retry-at (get-in world [:connections connection-id :join-retry-at-ms])
        {:keys [max-players max-name-length]} (:config world)
        player-name (:name message) kind (:kind message)]
    (cond
      (and retry-at (< now-ms retry-at)) "join_cooldown"
      (and respawn? (nil? player-id)) "not_joined"
      (and (not respawn?)
           (not (and (string? player-name) (<= 1 (count player-name) max-name-length)
                     (re-matches #"[A-Za-z]+" player-name)))) "invalid_name"
      (and (not respawn?) (not (contains? #{"human" "bot"} kind))) "invalid_kind"
      (and player-id (not respawn?)
           (not= [(:name player) (name (:kind player))] [player-name kind])) "identity_mismatch"
      (contains? (:snakes world) player-id) "already_alive"
      (contains? (:entries world) player-id) "already_pending"
      (and (not player-id) (some #(= player-name (:name %)) (vals (:players world)))) "name_taken"
      (and (not player-id) (>= (count (:players world)) max-players)) "arena_full")))

(defn join-player
  "join или повторный вход (respawn?). Проверки и резервирование — один переход."
  [world connection-id message respawn? now-ms unix-ms]
  (let [out (advance-time world now-ms unix-ms)
        world (:world out)]
    (cond
      (not (contains? (:connections world) connection-id)) out
      (:phase-expired? out) (error out connection-id "phase_expired" now-ms false false)
      :else
      (if-let [code (admission-error world connection-id message respawn? now-ms)]
        (error out connection-id code now-ms (not= code "join_cooldown") false)
        (let [old-id (get-in world [:connections connection-id :player-id])
              player-id (or old-id (str "p" (:next-player-id world)))
              phase (get-in world [:round :phase])
              stage (if (= phase :intermission) :ready :spawning)
              entry {:stage stage :order (:next-entry-order world)
                     :received-at-ms now-ms :received-second (quot unix-ms 1000)
                     :deadline-ms (when (= stage :spawning)
                                    (+ now-ms (get-in world [:config :spawn-wait-ms])))}
              updated (cond-> (-> world
                                  (assoc-in [:entries player-id] entry)
                                  (update :next-entry-order inc)
                                  (assoc-in [:connections connection-id :join-retry-at-ms] nil))
                        (nil? old-id)
                        (-> (update :next-player-id inc)
                            (assoc-in [:connections connection-id :player-id] player-id)
                            (assoc-in [:players player-id]
                                      {:name (:name message) :kind (keyword (:kind message))
                                       :score 0 :has-spawned? false})))
              updated (if (= phase :waiting) (start-round updated now-ms) updated)
              spawned (process-spawns (result updated) now-ms unix-ms)
              final-world (:world spawned)
              status (cond (contains? (:snakes final-world) player-id) "alive"
                           (= stage :ready) "ready" :else "spawning")
              replies (cond-> []
                        (nil? old-id) (conj {:to connection-id
                                            :message {:type "welcome" :protocol_version 1 :you player-id
                                                      :config (:config (broadcast/hello updated))}})
                        true (conj {:to connection-id
                                    :message {:type "entry_result" :player player-id :status status
                                              :spawn_remaining_ms (when (= status "spawning")
                                                                    (max 0 (- (:deadline-ms entry) now-ms)))}}))]
          (combine out
                   (-> spawned
                       (update :messages #(into replies %))
                       (update :events #(into (if old-id [] [(event "join" player-id)]) %)))))))))
