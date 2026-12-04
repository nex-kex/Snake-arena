(ns snake-arena.commands
  "Единый парсер и чистая обработка команд человека, клавиатуры и бота."
  (:require [clojure.string :as str]
            [snake-arena.admission :as admission]
            [snake-arena.broadcast :as broadcast]
            [snake-arena.rules :as rules])
  (:import [java.util Locale]))

(def ^:private phrases
  {"go up" {:cmd :go :dir :up} "иди вверх" {:cmd :go :dir :up}
   "go down" {:cmd :go :dir :down} "иди вниз" {:cmd :go :dir :down}
   "go left" {:cmd :go :dir :left} "иди влево" {:cmd :go :dir :left}
   "go right" {:cmd :go :dir :right} "иди вправо" {:cmd :go :dir :right}
   "turn left" {:cmd :turn :side :left} "поверни налево" {:cmd :turn :side :left}
   "turn right" {:cmd :turn :side :right} "поверни направо" {:cmd :turn :side :right}
   "respawn" {:cmd :respawn} "возродиться" {:cmd :respawn}
   "score" {:cmd :scores} "scores" {:cmd :scores}
   "покажи счёт" {:cmd :scores} "покажи счет" {:cmd :scores}
   "players" {:cmd :players} "кто играет" {:cmd :players}
   "help" {:cmd :help} "помощь" {:cmd :help}})

(defn parse
  "Точные фразы v1 после нормализации регистра и пробельных символов."
  [text]
  (if (string? text)
    (let [normalized (-> text (str/replace #"(?U)\s+" " ") str/trim
                         (.toLowerCase Locale/ROOT))]
      (get phrases normalized {:error :unknown_command}))
    {:error :unknown_command}))

(def ^:private help-message
  {:type "help"
   :commands [{:command "go up|down|left|right" :description "Абсолютное направление"}
              {:command "turn left|right" :description "Относительный поворот"}
              {:command "respawn" :description "Повторный вход в раунд"}
              {:command "scores" :description "Текущий счёт"}
              {:command "players" :description "Список участников"}
              {:command "help" :description "Справка"}]})

(defn- valid-message? [message]
  (and (map? message) (= "command" (:type message)) (string? (:text message))
       (or (not (contains? message :reason)) (string? (:reason message)))))

(defn- reply [out connection-id message]
  (update out :messages conj {:to connection-id :message message}))

(defn- reject [out connection-id code now-ms]
  (let [retry-at (get-in out [:world :connections connection-id :join-retry-at-ms])]
    (reply out connection-id {:type "error" :code code :message code :disconnect false
                              :retry_after_ms (if retry-at (max 0 (- retry-at now-ms)) 0)})))

(defn apply-command
  "Применяет packet command, возвращая мир и описания отправок после STM.
  Поворот только заполняет очередь: не двигает тело, не меняет :dir и :tick.
  :publish? false запрещает ACK/снимок в ответ на поворот и рассылку справки
  другим клиентам. Изменения фаз и спавна по времени публикуются как обычно."
  [world connection-id message now-ms unix-ms]
  (let [valid? (valid-message? message)
        command (when valid? (parse (:text message)))]
    (if (= :respawn (:cmd command))
      ;; Один переход допуска с прежним порядком проверки таймеров и кулдауна.
      (admission/join-player world connection-id nil true now-ms unix-ms)
      (let [advanced (admission/advance-time world now-ms unix-ms)
            current (:world advanced)
            lifecycle-changed? (or (not= (dissoc world :spawn-claims) (dissoc current :spawn-claims))
                                   (seq (:messages advanced)) (seq (:events advanced))
                                   (seq (:round-results advanced)) (seq (:close advanced)))
            out (assoc advanced :publish? (boolean lifecycle-changed?))
            player-id (get-in current [:connections connection-id :player-id])]
        (cond
          (not (contains? (:connections current) connection-id)) out
          (:phase-expired? out) (reject out connection-id "phase_expired" now-ms)
          (not valid?) (reject out connection-id "bad_message" now-ms)
          (:error command) (reject out connection-id "unknown_command" now-ms)
          (= :help (:cmd command)) (reply out connection-id help-message)
          (= :scores (:cmd command)) (reply out connection-id (broadcast/scores current))
          (= :players (:cmd command))
          (reply out connection-id
                 {:type "players" :players (:players (broadcast/world->state-update
                                                      current connection-id now-ms unix-ms))})
          (nil? player-id) (reject out connection-id "not_joined" now-ms)
          (not= :playing (get-in current [:round :phase])) (reject out connection-id "not_playing" now-ms)
          (not (contains? (:snakes current) player-id)) (reject out connection-id "not_alive" now-ms)
          :else
          (let [snake (get-in current [:snakes player-id])
                base (or (peek (:queue snake)) (:dir snake))
                direction (if (= :go (:cmd command)) (:dir command)
                              (rules/relative-direction base (:side command)))]
            (assoc-in out [:world :snakes player-id]
                      (rules/enqueue-turn snake direction
                                          (get-in current [:config :max-queued-turns])))))))))
