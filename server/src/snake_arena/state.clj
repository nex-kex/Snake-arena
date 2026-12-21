(ns snake-arena.state
  "Общее состояние мира в STM. Только здесь живёт ref и dosync."
  (:require [snake-arena.config :as config]
            [snake-arena.admission :as admission]
            [snake-arena.commands :as commands]
            [snake-arena.tick :as tick])
  (:import [java.util Random]))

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
   :food-seed 0
   :last-result nil})

(defonce ^:private world
  (ref (assoc (initial-world) :food-seed (.nextLong (Random.)))))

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

(defn- open-connection [world]
  (let [id (str "c" (:next-connection-id world))]
    {:world (-> world
                (update :next-connection-id inc)
                (assoc-in [:connections id]
                          {:player-id nil :join-retry-at-ms nil}))
     :connection-id id}))

(defn open-connection!
  "Регистрирует только транспорт, без допуска игрока и запуска раунда."
  []
  (transact! open-connection))

(defn close-connection!
  "Удаляет соединение, участника, змейку, запрос и следы спавна без образования еды.
  Повторное закрытие безопасно. Отправка событий выполняется вне STM."
  [connection-id]
  (transact! admission/disconnect connection-id))

(defn join-player!
  "Атомарный вход через join. now-ms — монотонное время, unix-ms — календарное."
  [connection-id message now-ms unix-ms]
  (transact! admission/join-player connection-id message false now-ms unix-ms))

(defn respawn-player!
  "Повторный вход под прежней идентичностью и с теми же проверками, что join."
  [connection-id now-ms unix-ms]
  (transact! admission/join-player connection-id nil true now-ms unix-ms))

(defn process-time!
  "Фазы и ожидание спавна без движения; часы читаются вызывающей стороной."
  [now-ms unix-ms]
  (transact! admission/advance-time now-ms unix-ms))

(defn apply-command!
  "Обработка command и добавление поворота — одна STM-транзакция."
  [connection-id message now-ms unix-ms]
  (transact! commands/apply-command connection-id message now-ms unix-ms))

(defn advance-world!
  "Атомарный тик с обработкой сроков. Часы и IO остаются вне STM."
  [now-ms unix-ms]
  (transact! tick/step now-ms unix-ms))
