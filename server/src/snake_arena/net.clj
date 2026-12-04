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
           [java.nio.charset StandardCharsets]))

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
                                                            :close! (fn [] (.close socket))}))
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
                                                  :close! #(http/close channel)}))))
                   :on-receive (fn [_ data]
                                 (locking gate (when @id (receive! @id data))))
                   :on-close (fn [_ _]
                               (locking gate (when @id (close! @id))))}))))
          {:port port :legacy-return-value? false})]
    {:port (http/server-port server)
     :stop! (fn [] (when-let [stopped (http/server-stop! server {:timeout 100})]
                    (deref stopped 3000 false)))}))

(defn start-server!
  "Запускает оба транспорта. :on-message получает [connection-id message]
  для валидных join/command; их игровая обработка — следующий этап.
  Callback выполняется последовательно вне STM. :send! отправляет map JSON.
  Реестр сокетов локален этому запуску и не входит в мир."
  ([] (start-server! {}))
  ([{:keys [ws-port tcp-port on-message]
     :or {ws-port config/ws-port tcp-port config/tcp-port
          on-message (fn [_ _] nil)}}]
   (let [gate (Object.)
         transports (atom {})
         stopped? (atom false)]
     (letfn [(send! [id message]
               (when-let [transport (get @transports id)]
                 (try
                   (let [sent? ((:send! transport) (json/write-str message))]
                     (when-not sent? ((:close! transport)))
                     sent?)
                   (catch Exception _ ((:close! transport)) false))))
             (publish! [world events]
               (let [now-ms (quot (System/nanoTime) 1000000)
                     unix-ms (System/currentTimeMillis)]
                 (doseq [id (sort (keys @transports))]
                   (doseq [event events] (send! id event))
                   (send! id (broadcast/world->state-update world id now-ms unix-ms)))))
             (close! [id]
               (locking gate
                 (when-let [transport (get @transports id)]
                   (swap! transports dissoc id)
                   (let [{:keys [world events]} (state/close-connection! id)]
                     (try ((:close! transport)) (catch Exception _))
                     (when (seq events) (publish! world events))))))
             (open! [transport]
               (locking gate
                 (if @stopped?
                   (do ((:close! transport)) nil)
                   (let [{:keys [connection-id world]} (state/open-connection!)]
                     (swap! transports assoc connection-id transport)
                     (send! connection-id (broadcast/hello world))
                     (send! connection-id
                            (broadcast/world->state-update
                              world connection-id (quot (System/nanoTime) 1000000)
                              (System/currentTimeMillis)))
                     connection-id))))
             (receive! [id data]
               (locking gate
                 (when (contains? @transports id)
                   (try
                     (let [{:keys [message error]} (decode-message data)]
                       (cond
                         error
                         (let [deadline (get-in (state/snapshot)
                                                [:connections id :join-retry-at-ms])
                               retry-ms (if deadline
                                          (max 0 (- deadline (quot (System/nanoTime) 1000000))) 0)]
                           (send! id {:type "error" :code error :message error
                                      :retry_after_ms retry-ms :disconnect false}))
                         (= "leave" (:type message)) (close! id)
                         :else (on-message id message)))
                     (catch Exception e (log-error e) (close! id))))))]
       (let [callbacks {:open! open! :receive! receive! :close! close!}
             tcp (start-tcp-server tcp-port callbacks)]
         (try
           (let [ws (start-ws-server ws-port callbacks)]
             {:ws-port (:port ws) :tcp-port (:port tcp)
              :send! (fn [id message] (locking gate (send! id message)))
              :stop! (fn []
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
