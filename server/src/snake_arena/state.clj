(ns snake-arena.state
  "Общее состояние мира в STM. Только здесь живёт ref и dosync."
  (:require [snake-arena.config :as config]))

(defn initial-world
  "Начальное состояние по docs/state-model.md. Еда появится при старте раунда."
  []
  {:config {:width config/width
            :height config/height
            :tick-ms config/tick-ms
            :round-ms config/round-ms
            :intermission-ms config/intermission-ms
            :spawn-wait-ms config/spawn-wait-ms
            :join-cooldown-ms config/join-cooldown-ms
            :max-players config/max-players
            :max-name-length config/max-name-length
            :min-food config/min-food
            :max-queued-turns config/max-queued-turns}
   :tick 0
   :next-connection-id 1
   :next-player-id 1
   :next-entry-order 1
   :round {:number 0 :phase :waiting :deadline-ms nil}
   :connections {}
   :players {}
   :snakes {}
   :entries {}
   :spawn-claims {}
   :food #{}
   :last-result nil})

(defonce ^:private world (ref (initial-world)))

(defn snapshot
  "Один согласованный неизменяемый снимок внутреннего мира, не JSON протокола.
  Последующие транзакции не меняют уже полученное значение."
  []
  @world)

(defn transact!
  "Атомарно применяет чистый переход (transition world & args).
  Переход возвращает map с новым миром в :world и описанием результата
  в остальных полях (ответы, события, закрытия). Возвращается вся эта map,
  включая снимок именно этой операции, а не более позднего изменения.

  STM может повторно вызвать переход: часы, случайность и IO внутри него
  запрещены. Фиксированное время и выбор передаются через args. Переход
  отвечает за игровые инварианты и сохранение конфигурации. Отправка результата
  выполняется снаружи после завершения транзакции в порядке изменений мира;
  сама эта функция не является диспетчером отправок."
  [transition & args]
  (dosync
    (let [result (apply transition @world args)]
      (when-not (and (map? result) (map? (:world result)))
        (throw (ex-info "Переход должен вернуть map с миром в :world"
                        {:type :invalid-transition-result})))
      (ref-set world (:world result))
      result)))

;; TODO(У1): (defn join-player! [id name kind] (dosync ...))
;; TODO(У1): (defn leave-player! [id] (dosync ...))
;; TODO(У1): (defn apply-command! [id command] (dosync ...))
;; TODO(У1): (defn advance-world! [] (dosync ...))
