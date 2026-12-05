(ns snake-arena.net
  "WebSocket и построчный TCP с общим последовательным обработчиком."
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [org.httpkit.server :as http]
            [snake-arena.broadcast :as broadcast]
            [snake-arena.config :as config]
            [snake-arena.state :as state])
  (:import [java.io BufferedReader BufferedWriter InputStreamReader OutputStreamWriter]
           [java.net InetSocketAddress ServerSocket Socket SocketException]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent Executors ThreadFactory TimeUnit]))

(defn decode-message
  "Проверяет JSON и оболочку сообщения. Поля join проверит логика допуска.
  Неизвестные дополнительные поля сохраняются для обработчика."
  [data]
  (if-not (string? data)
    {:error "bad_message"}
    (let [parsed (try
                   ;; data.json проверяет также остаток; допустим только JSON whitespace.
                   (json/read-str data :key-fn keyword
                                  :extra-data-fn
                                  (fn [value reader]
                                    (if (re-matches #"[\x20\t\r\n]*" (slurp reader))
                                      value
                                      (throw (ex-info "Extra JSON data" {})))))
                   (catch Exception _ ::bad-json))]
      (cond
        (= parsed ::bad-json) {:error "bad_json"}
        (not (and (map? parsed) (string? (:type parsed)))) {:error "bad_message"}
        (and (= "command" (:type parsed))
             (not (and (string? (:text parsed))
                       (or (not (contains? parsed :reason)) (string? (:reason parsed))))))
        {:error "bad_message"}
        (not (contains? #{"join" "command" "leave"} (:type parsed))) {:error "unknown_type"}
        :else {:message parsed}))))

(defn- daemon-thread [thread-name task]
  (doto (Thread. ^Runnable task thread-name)
    (.setDaemon true)
    (.start)))

(defn- log-error [error]
  (binding [*out* *err*] (println "snake-arena transport:" (.getMessage ^Exception error))))

(defn- read-frame [^BufferedReader reader]
  ;; EOF не превращает незавершённое сообщение в строку протокола.
  (let [buffer (StringBuilder.)]
    (loop []
      (let [c (.read reader)]
        (cond
          (= c -1) nil
          (= c 10) (str/replace (str buffer) #"\r$" "")
          :else (do (.append buffer (char c)) (recur)))))))

(defn start-tcp-server
  "Одна UTF-8 строка = одно сообщение. callbacks: :open!, :receive!, :close!.
  Возвращает :port (в том числе для port=0) и идемпотентную :stop!."
  [port {:keys [open! receive! close!]}]
  (let [listener (ServerSocket.)
        gate (Object.)
        stopped? (atom false)
        clients (atom {})]
    (try
      (.setReuseAddress listener true)
      (.bind listener (InetSocketAddress. (int port)))
      (let [acceptor
            (daemon-thread
              "snake-arena-tcp-accept"
              (fn []
                (try
                  (while (not @stopped?)
                    (let [socket (.accept listener)]
                      (locking gate
                        (if @stopped?
                          (.close socket)
                          (let [worker
                                (Thread.
                                  ^Runnable
                                  (fn []
                                    (let [id (atom nil)]
                                      (try
                                        (with-open [socket socket
                                                    reader (BufferedReader.
                                                             (InputStreamReader. (.getInputStream socket)
                                                                                 StandardCharsets/UTF_8))
                                                    writer (BufferedWriter.
                                                             (OutputStreamWriter. (.getOutputStream socket)
                                                                                  StandardCharsets/UTF_8))]
                                          (.setTcpNoDelay socket true)
                                          (reset! id (open! {:send! (fn [text]
                                                                    (.write writer ^String text)
                                                                    (.write writer "\n")
                                                                    (.flush writer)
                                                                    true)
                                                            :close! (fn [& _] (.close socket))}))
                                          (when @id
                                            (loop []
                                              (when-let [line (read-frame reader)]
                                                (receive! @id line)
                                                (when-not (.isClosed socket) (recur))))))
                                        (catch SocketException _)
                                        (catch Exception e (log-error e))
                                        (finally
                                          (try
                                            (when @id (close! @id))
                                            (finally (swap! clients dissoc socket)))))))
                                  "snake-arena-tcp-client")]
                            (.setDaemon worker true)
                            (swap! clients assoc socket worker)
                            (.start worker))))))
                  (catch SocketException e (when-not @stopped? (log-error e)))
                  (catch Exception e (log-error e)))))]
        {:port (.getLocalPort listener)
         :stop! (fn []
                  (let [workers (locking gate
                                  (reset! stopped? true)
                                  (.close listener)
                                  (doseq [^Socket socket (keys @clients)] (.close socket))
                                  (vals @clients))]
                    (.join acceptor 2000)
                    (doseq [^Thread worker workers] (.join worker 2000))))})
      (catch Exception e
        (.close listener)
        (throw e)))))

(defn start-ws-server
  "Только WebSocket на /. Обычный HTTP не является игровым API."
  [port {:keys [open! receive! close!]}]
  (let [server
        (http/run-server
          (fn [request]
            (cond
              (not= "/" (:uri request)) {:status 404 :body "Not found"}
              (not (:websocket? request)) {:status 426 :headers {"Upgrade" "websocket"}
                                          :body "WebSocket required"}
              :else
              (let [gate (Object.) id (atom nil)]
                (http/as-channel request
                  {:on-open (fn [channel]
                              (locking gate
                                (reset! id (open! {:send! #(http/send! channel %)
                                                  :close! (fn [& [code]]
                                                            (.serverClose ^org.httpkit.server.AsyncChannel
                                                                          channel (int (or code 1000))))}))))
                   :on-receive (fn [_ data]
                                 (locking gate (when @id (receive! @id data))))
                   :on-close (fn [_ _]
                               (locking gate (when @id (close! @id))))}))))
          {:port port :legacy-return-value? false})]
    {:port (http/server-port server)
     :stop! (fn [] (when-let [stopped (http/server-stop! server {:timeout 100})]
                    (deref stopped 3000 false)))}))

(defn start-server!
  "Запускает транспорты, обработку join/command и игровой цикл.
  Все изменения и отправки сериализованы одним gate вне STM.
  :on-message заменяет игровую обработку (для тестов/интеграции).
  :timer-ms nil отключает фоновый цикл. :process-time! проверяет только сроки,
  :run-tick! дополнительно исполняет один наступивший тик. Период берётся из мира.
  Источники :monotonic-ms и :unix-ms читаются до входа в транзакцию."
  ([] (start-server! {}))
  ([{:keys [ws-port tcp-port on-message timer-ms monotonic-ms unix-ms]
     :or {ws-port config/ws-port tcp-port config/tcp-port timer-ms 25
          monotonic-ms #(quot (System/nanoTime) 1000000)
          unix-ms #(System/currentTimeMillis)}}]
   (let [gate (Object.)
         transports (atom {})
         stopped? (atom false)
         failed-transports (atom #{})
         last-publish (atom (monotonic-ms))
         next-tick (atom nil)]
     (letfn [(align-tick! [world]
               (let [{:keys [number phase deadline-ms]} (:round world)]
                 (if (= phase :playing)
                   (when (not= number (:round @next-tick))
                     (reset! next-tick
                             {:round number :at (+ (- deadline-ms (get-in world [:config :round-ms]))
                                                   (get-in world [:config :tick-ms]))}))
                   (reset! next-tick nil))))
             (fail-send! [id transport]
               (swap! failed-transports conj id)
               (try ((:close! transport)) (catch Exception _))
               false)
             (send! [id message]
               (when-let [transport (get @transports id)]
                 (try
                   (let [sent? ((:send! transport) (json/write-str message))]
                     (if sent? true (fail-send! id transport)))
                   (catch Exception _ (fail-send! id transport)))))
             (drain-failures! []
               ;; Удаление и новый снимок идут только после текущего пакета:
               ;; иначе более старый снимок мог бы обогнать leave/новый мир.
               (let [failed @failed-transports]
                 (reset! failed-transports #{})
                 (doseq [id (sort failed)] (close! id))))
             (publish! [world events now unix]
               (align-tick! world)
               (reset! last-publish now)
               (let [order {"join" 0 "spawn" 1 "respawn" 1 "death" 2 "leave" 3}
                     events (sort-by (juxt :player #(order (:kind %))) events)
                     updates (broadcast/state-updates world now unix)]
                 (doseq [{id :to message :message} updates
                         :when (contains? @transports id)]
                   (doseq [event events] (send! id event))
                   (send! id message)))
               (drain-failures!))
             (dispatch-result! [out now unix]
               (align-tick! (:world out))
               ;; Дескриптор ещё существует после удаления логических данных:
               ;; терминальная ошибка должна уйти до закрытия транспорта.
               (doseq [message (:round-results out) id (sort (keys @transports))]
                 (send! id message))
               (doseq [{:keys [to message]} (:messages out)] (send! to message))
               (doseq [id (:close out)]
                 (when-let [transport (get @transports id)]
                   (swap! transports dissoc id)
                   (try ((:close! transport) 1008) (catch Exception _))))
               (when (not= false (:publish? out))
                 (publish! (:world out) (:events out) now unix))
               (drain-failures!))
             (process-time! []
               (locking gate
                 (when-not @stopped?
                   (let [now (monotonic-ms) unix (unix-ms)
                         before (state/snapshot)
                         out (state/process-time! now unix)
                         world (:world out)
                         countdown? (or (contains? #{:waiting :intermission}
                                                    (get-in world [:round :phase]))
                                        (seq (:entries world)))]
                     (align-tick! world)
                     ;; Очистка служебных следов спавна не меняет снимок протокола.
                     (when (or (not= (dissoc before :spawn-claims) (dissoc world :spawn-claims))
                               (seq (:messages out))
                               (and countdown? (>= (- now @last-publish) (get-in world [:config :tick-ms]))))
                       (dispatch-result! out now unix))
                     out))))
             (run-tick! []
               (locking gate
                 (when-not @stopped?
                   ;; Срок фазы важнее уже наступившего игрового шага.
                   (process-time!)
                   (let [now (monotonic-ms) unix (unix-ms)]
                     (when (and @next-tick (>= now (:at @next-tick)))
                       (let [out (state/advance-world! now unix)]
                         (when (:stepped? out)
                           ;; После задержки цикла выполняется один шаг без серии
                           ;; мгновенных движений за пропущенное время.
                           (reset! next-tick {:round (get-in out [:world :round :number])
                                              :at (+ now (get-in out [:world :config :tick-ms]))}))
                         (dispatch-result! out now unix)
                         out))))))
             (close! [id]
               (locking gate
                 (when (and (not on-message) (not @stopped?)) (process-time!))
                 (when-let [transport (get @transports id)]
                   (swap! transports dissoc id)
                   (let [{:keys [world events]} (state/close-connection! id)]
                     (try ((:close! transport)) (catch Exception _))
                     (when (seq events) (publish! world events (monotonic-ms) (unix-ms)))
                     ;; Освободившаяся область доступна ожидающим сразу.
                     (when (and (not on-message) (not @stopped?)) (process-time!))))))
             (open! [transport]
               (locking gate
                 (if @stopped?
                   (do ((:close! transport)) nil)
                   (do
                     (when-not on-message (process-time!))
                     (let [{:keys [connection-id world]} (state/open-connection!)]
                       (swap! transports assoc connection-id transport)
                       (send! connection-id (broadcast/hello world))
                       (send! connection-id
                              (broadcast/world->state-update world connection-id
                                                             (monotonic-ms) (unix-ms)))
                       (drain-failures!)
                       connection-id)))))
             (receive! [id data]
               (locking gate
                 (when (contains? @transports id)
                   (try
                     (let [{:keys [message error]} (decode-message data)]
                       (cond
                         error
                         (do
                           (when-not on-message (process-time!))
                           (when (contains? @transports id)
                             (let [deadline (get-in (state/snapshot)
                                                    [:connections id :join-retry-at-ms])]
                               (send! id {:type "error" :code error :message error
                                          :retry_after_ms (if deadline (max 0 (- deadline (monotonic-ms))) 0)
                                          :disconnect false})))
                           (drain-failures!))
                         (= "leave" (:type message))
                         (do (when-not on-message (process-time!)) (close! id))
                         on-message (on-message id message)
                         (= "join" (:type message))
                         (let [now (monotonic-ms) unix (unix-ms)]
                           (dispatch-result! (state/join-player! id message now unix) now unix))
                         (= "command" (:type message))
                         (let [now (monotonic-ms) unix (unix-ms)]
                           (dispatch-result! (state/apply-command! id message now unix) now unix))
                         :else (process-time!)))
                     (catch Exception e (log-error e) (close! id))))))]
       (let [callbacks {:open! open! :receive! receive! :close! close!}
             tcp (start-tcp-server tcp-port callbacks)]
         (try
           (let [ws (start-ws-server ws-port callbacks)
                 timer (when (and timer-ms (not on-message))
                         (Executors/newSingleThreadScheduledExecutor
                           (reify ThreadFactory
                             (newThread [_ task]
                               (doto (Thread. task "snake-arena-phase-timer") (.setDaemon true))))))]
             (when timer
               (let [period (long (min timer-ms (get-in (state/snapshot) [:config :tick-ms])))]
                 (.scheduleAtFixedRate timer
                                       ^Runnable (fn [] (try (run-tick!) (catch Exception e (log-error e))))
                                       period period TimeUnit/MILLISECONDS)))
             {:ws-port (:port ws) :tcp-port (:port tcp)
              :send! (fn [id message]
                       (locking gate
                         (let [sent? (send! id message)] (drain-failures!) sent?)))
              :process-time! process-time!
              :run-tick! run-tick!
              :stop! (fn []
                       (when timer (.shutdownNow timer))
                       (locking gate
                         (reset! stopped? true)
                         (doseq [id (keys @transports)] (close! id)))
                       ((:stop! tcp))
                       ((:stop! ws)))})
           (catch Exception e
             (locking gate
               (reset! stopped? true)
               (doseq [id (keys @transports)] (close! id)))
             ((:stop! tcp))
             (throw e))))))))

