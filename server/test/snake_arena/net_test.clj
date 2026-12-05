(ns snake-arena.net-test
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is use-fixtures]]
            [snake-arena.net :as net]
            [snake-arena.state :as state])
  (:import [java.io BufferedReader InputStreamReader OutputStreamWriter]
           [java.net Socket ServerSocket URI]
           [java.net.http HttpClient HttpRequest HttpResponse$BodyHandlers WebSocket WebSocket$Listener]
           [java.nio ByteBuffer]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(use-fixtures :each
  (fn [run-test]
    (with-redefs-fn {#'state/world (ref (state/initial-world))} run-test)))

(defmacro with-server [[binding options] & body]
  `(let [~binding (net/start-server! (merge {:ws-port 0 :tcp-port 0 :timer-ms nil} ~options))]
     (try ~@body (finally ((:stop! ~binding))))))

(defn- tcp-client [port]
  (let [socket (doto (Socket. "127.0.0.1" (int port)) (.setSoTimeout 3000))]
    {:socket socket
     :reader (BufferedReader. (InputStreamReader. (.getInputStream socket) StandardCharsets/UTF_8))
     :writer (OutputStreamWriter. (.getOutputStream socket) StandardCharsets/UTF_8)}))

(defn- write-tcp! [client text]
  (doto ^OutputStreamWriter (:writer client) (.write ^String text) (.flush)))

(defn- read-tcp [client]
  (when-let [line (.readLine ^BufferedReader (:reader client))]
    (json/read-str line :key-fn keyword)))

(defn- ws-client [port]
  (let [messages (LinkedBlockingQueue.)
        closed (promise)
        buffer (StringBuilder.)
        listener (reify WebSocket$Listener
                   (onOpen [_ ws] (.request ws 1))
                   (onText [_ ws data last?]
                     (.append buffer ^CharSequence data)
                     (when last?
                       (.offer messages (str buffer))
                       (.setLength buffer 0))
                     (.request ws 1)
                     nil)
                   (onClose [_ _ code _] (deliver closed code) nil)
                   (onError [_ _ error] (deliver closed error)))
        socket (-> (HttpClient/newHttpClient) .newWebSocketBuilder
                   (.buildAsync (URI. (str "ws://127.0.0.1:" port "/")) listener)
                   (.get 3 TimeUnit/SECONDS))]
    {:socket socket :messages messages :closed closed}))

(defn- read-ws [client]
  (if-let [text (.poll ^LinkedBlockingQueue (:messages client) 3 TimeUnit/SECONDS)]
    (json/read-str text :key-fn keyword)
    (throw (ex-info "WebSocket message timed out" {}))))

(defn- await-connections [n]
  (let [deadline (+ (System/nanoTime) 3000000000)]
    (loop []
      (cond
        (= n (count (:connections (state/snapshot)))) true
        (> (System/nanoTime) deadline) false
        :else (do (Thread/sleep 5) (recur))))))

(defn- check-handshake
  ([read-message] (check-handshake read-message 150))
  ([read-message expected-tick-ms]
  (let [hello (read-message) state (read-message)]
    (is (= "hello" (:type hello)))
    (is (= 1 (:protocol_version hello)))
    (is (= expected-tick-ms (get-in hello [:config :tick_ms])))
    (is (= "state_update" (:type state)))
    (is (= {:phase "waiting" :remaining_ms nil} (:round state)))
    (is (= {:player nil :join_retry_after_ms 0} (:self state)))
    (is (= [] (:food state)))
    (is (= [] (:players state))))))

(deftest validates-json-and-envelope
  (doseq [text ["" "{" "{broken}" "{}{}" "null garbage"]]
    (is (= {:error "bad_json"} (net/decode-message text)) text))
  (doseq [text ["[]" "null" "12" "true" "{}" "{\"type\":1}"
               "{\"type\":\"command\"}" "{\"type\":\"command\",\"text\":1}"
               "{\"type\":\"command\",\"text\":\"help\",\"reason\":null}"]]
    (is (= {:error "bad_message"} (net/decode-message text)) text))
  (is (= {:error "bad_message"} (net/decode-message (byte-array 2))))
  (is (= {:error "unknown_type"} (net/decode-message "{\"type\":\"other\"}")))
  (is (= {:message {:type "join" :name "SnakeBot" :kind "bot" :extra 1}}
         (net/decode-message "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\",\"extra\":1} \t"))))

(deftest tcp-framing-json-errors-and-reconnect
  (let [received (LinkedBlockingQueue.)]
    (with-server [server {:on-message (fn [id message] (.offer received [id message]))}]
      (let [client (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-tcp client))
          ;; Запрос разбит на записи, несколько следующих строк — в одной записи.
          (write-tcp! client "{\"type\":\"com")
          (is (nil? (.poll received 50 TimeUnit/MILLISECONDS)))
          (write-tcp! client "mand\",\"text\":\"иди вверх\"}\n{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\r\n")
          (is (= ["c1" {:type "command" :text "иди вверх"}]
                 (.poll received 3 TimeUnit/SECONDS)))
          (is (= ["c1" {:type "join" :name "SnakeBot" :kind "bot"}]
                 (.poll received 3 TimeUnit/SECONDS)))
          (doseq [[text code] [["\n" "bad_json"] ["{}{}\n" "bad_json"]
                               ["[]\n" "bad_message"] ["{\"type\":\"xyz\"}\n" "unknown_type"]
                               ["{\"type\":\"command\",\"text\":false}\n" "bad_message"]]]
            (write-tcp! client text)
            (let [reply (read-tcp client)]
              (is (= {:type "error" :code code :message code :retry_after_ms 0 :disconnect false}
                     reply))))
          (is (= 1 (count (:connections (state/snapshot)))))
          (is (empty? (:players (state/snapshot))))
          (write-tcp! client "{\"type\":\"leave\"}\n")
          (is (nil? (read-tcp client)))
          (is (await-connections 0))
          (finally (.close ^Socket (:socket client)))))
      (let [client (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-tcp client))
          (is (= #{"c2"} (set (keys (:connections (state/snapshot))))))
          ;; EOF с незавершённой строкой не передаёт команду обработчику.
          (write-tcp! client "{\"type\":\"command\",\"text\":\"help\"}")
          (.shutdownOutput ^Socket (:socket client))
          (is (nil? (read-tcp client)))
          (is (nil? (.poll received 50 TimeUnit/MILLISECONDS)))
          (is (await-connections 0))
          (finally (.close ^Socket (:socket client))))))))

(deftest websocket-text-fragments-binary-and-normal-leave
  (let [received (LinkedBlockingQueue.)]
    (with-server [server {:on-message (fn [id message] (.offer received [id message]))}]
      (let [client (ws-client (:ws-port server))
            ^WebSocket ws (:socket client)]
        (try
          (check-handshake #(read-ws client))
          (.join (.sendText ws "{\"type\":\"command\"," false))
          (.join (.sendText ws "\"text\":\"поверни налево\"}" true))
          (is (= ["c1" {:type "command" :text "поверни налево"}]
                 (.poll received 3 TimeUnit/SECONDS)))
          (.join (.sendText ws "{" true))
          (is (= "bad_json" (:code (read-ws client))))
          (.join (.sendBinary ws (ByteBuffer/wrap (.getBytes "{}" StandardCharsets/UTF_8)) true))
          (is (= "bad_message" (:code (read-ws client))))
          (.join (.sendText ws "{\"type\":\"command\",\"text\":\"help\"}" true))
          (is (= ["c1" {:type "command" :text "help"}]
                 (.poll received 3 TimeUnit/SECONDS)))
          (.join (.sendText ws "{\"type\":\"leave\"}" true))
          (is (= 1000 (deref (:closed client) 3000 ::timeout)))
          (is (await-connections 0))
          (finally (.abort ws)))))))

(deftest shutdown-cleans-both-transports-and-releases-ports
  (let [server (net/start-server! {:ws-port 0 :tcp-port 0})
        tcp (tcp-client (:tcp-port server))
        ws (ws-client (:ws-port server))]
    (try
      (check-handshake #(read-tcp tcp))
      (check-handshake #(read-ws ws))
      (is (await-connections 2))
      ((:send! server) "c1" {:type "test" :value "UTF-8: змейка"})
      (is (= "UTF-8: змейка" (:value (read-tcp tcp))))
      ((:stop! server))
      ((:stop! server))
      (is (await-connections 0))
      (is (nil? (read-tcp tcp)))
      (is (= 1000 (deref (:closed ws) 3000 ::timeout)))
      (with-open [tcp-port (ServerSocket. (:tcp-port server))
                  ws-port (ServerSocket. (:ws-port server))]
        (is (pos? (.getLocalPort tcp-port)))
        (is (pos? (.getLocalPort ws-port))))
      (finally
        ((:stop! server))
        (.close ^Socket (:socket tcp))
        (.abort ^WebSocket (:socket ws))))))

(deftest websocket-rejects-http-and-other-paths
  (with-server [server {}]
    (let [client (HttpClient/newHttpClient)]
      (doseq [[path expected] [["/" 426] ["/api" 404]]]
        (let [request (-> (HttpRequest/newBuilder
                            (URI. (str "http://127.0.0.1:" (:ws-port server) path))) .GET .build)
              response (.send client request (HttpResponse$BodyHandlers/ofString))]
          (is (= expected (.statusCode response)))))
      (is (empty? (:connections (state/snapshot)))))))

(deftest abrupt-disconnect-cleans-player-and-publishes-to-other-transport
  (with-server [server {}]
    (let [tcp (tcp-client (:tcp-port server))
          ws (ws-client (:ws-port server))
          last-result {:completed-at-ms 1000 :ranking [] :winners []}]
      (try
        (check-handshake #(read-tcp tcp))
        (check-handshake #(read-ws ws))
        ;; Только фикстура мира: сам join относится к следующему этапу.
        (state/transact!
          (fn [world]
            {:world (-> world
                        (assoc-in [:connections "c1" :player-id] "p1")
                        (assoc :next-player-id 2 :next-entry-order 2
                               :players {"p1" {:name "SnakeBot" :kind :bot :score 2 :has-spawned? true}}
                               :snakes {"p1" {:body [[2 0] [1 0] [0 0]] :dir :right :queue [] :growth 0}}
                               :spawn-claims {1 {:player-id "p1" :received-second 1}}
                               :food #{[10 10]} :last-result last-result
                               :round {:number 1 :phase :playing
                                       :deadline-ms (+ (quot (System/nanoTime) 1000000) 180000)}))}))
        (.close ^Socket (:socket tcp))
        (is (= {:type "event" :kind "leave" :player "p1" :reason nil} (read-ws ws)))
        (let [message (read-ws ws)]
          (is (= "state_update" (:type message)))
          (is (= {:phase "waiting" :remaining_ms nil} (:round message)))
          (is (= [] (:players message) (:snakes message))))
        (is (await-connections 1))
        (is (every? empty? (map (state/snapshot) [:players :snakes :entries :spawn-claims])))
        (is (= #{[10 10]} (:food (state/snapshot))))
        (is (= last-result (:last-result (state/snapshot))))
        (.abort ^WebSocket (:socket ws))
        (is (await-connections 0))
        (finally
          (.close ^Socket (:socket tcp))
          (.abort ^WebSocket (:socket ws)))))))

(deftest both-transports-share-a-serial-handler-and-preserve-stream-order
  (let [received (LinkedBlockingQueue.) active (atom 0) peak (atom 0)]
    (with-server [server {:on-message (fn [id message]
                                       (swap! peak max (swap! active inc))
                                       (try
                                         (Thread/sleep 1)
                                         (.offer received [id (:n message)])
                                         (finally (swap! active dec))))}]
      (let [tcp (tcp-client (:tcp-port server))
            ws (ws-client (:ws-port server))]
        (try
          (check-handshake #(read-tcp tcp))
          (check-handshake #(read-ws ws))
          (write-tcp! tcp (apply str (for [n (range 20)]
                                      (str (json/write-str {:type "command" :text "help" :n n}) "\n"))))
          (doseq [n (range 20)]
            (.join (.sendText ^WebSocket (:socket ws)
                             (json/write-str {:type "command" :text "help" :n n}) true)))
          (let [messages (repeatedly 40 #(.poll received 3 TimeUnit/SECONDS))
                by-connection (group-by first messages)]
            (is (= 1 @peak))
            (is (= #{"c1" "c2"} (set (keys by-connection))))
            (doseq [id ["c1" "c2"]]
              (is (= (range 20) (map second (get by-connection id))))))
          (finally
            (.close ^Socket (:socket tcp))
            (.abort ^WebSocket (:socket ws))))))))

(deftest failed-start-releases-already-started-tcp-listener
  (with-open [busy-ws (ServerSocket. 0)]
    (let [tcp-port (with-open [available (ServerSocket. 0)] (.getLocalPort available))]
      (is (thrown? java.net.BindException
                   (net/start-server! {:ws-port (.getLocalPort busy-ws) :tcp-port tcp-port})))
      (with-open [rebound (ServerSocket. tcp-port)]
        (is (= tcp-port (.getLocalPort rebound))))
      (is (empty? (:connections (state/snapshot)))))))

(defn- read-admission [read-message player-id]
  (let [messages (vec (repeatedly 5 read-message))]
    (is (= ["welcome" "entry_result" "event" "event" "state_update"] (mapv :type messages)))
    (is (= player-id (:you (first messages))))
    (is (= "alive" (:status (second messages))))
    (is (= ["join" "spawn"] (mapv :kind (subvec messages 2 4))))
    (is (= player-id (get-in (last messages) [:self :player])))
    (last messages)))

(deftest human-and-bot-join-the-same-round-over-different-transports
  (let [clock (atom 1000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)}]
      (let [ws (ws-client (:ws-port server)) tcp (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-ws ws))
          (check-handshake #(read-tcp tcp))
          (.join (.sendText ^WebSocket (:socket ws)
                           (json/write-str {:type "join" :name "Alice" :kind "human"}) true))
          (let [human-state (read-admission #(read-ws ws) "p1")
                bot-view (vec (repeatedly 3 #(read-tcp tcp)))]
            (is (= ["join" "spawn"] (mapv :kind (take 2 bot-view))))
            (is (= (dissoc human-state :self) (dissoc (last bot-view) :self)))
            (is (nil? (get-in (last bot-view) [:self :player]))))
          (reset! clock 2000)
          (write-tcp! tcp (str (json/write-str {:type "join" :name "SnakeBot" :kind "bot"}) "\n"))
          (let [bot-state (read-admission #(read-tcp tcp) "p2")
                human-view (vec (repeatedly 3 #(read-ws ws)))]
            (is (= 179000 (get-in bot-state [:round :remaining_ms])))
            (is (= ["human" "bot"] (mapv :kind (:players bot-state))))
            (is (= 2 (count (:snakes bot-state))))
            (is (= (dissoc bot-state :self) (dissoc (last human-view) :self))))
          (write-tcp! tcp (str (json/write-str {:type "join" :name "SnakeBot" :kind "bot"}) "\n"))
          (is (= "already_alive" (:code (read-tcp tcp))))
          (is (= "state_update" (:type (read-tcp tcp))))
          (is (= "state_update" (:type (read-ws ws))))
          (is (= 2 (count (:players (state/snapshot)))))
          (finally
            (.close ^Socket (:socket tcp))
            (.abort ^WebSocket (:socket ws))))))))

(deftest rejected-entry-can-retry-after-exact-cooldown
  (let [clock (atom 1000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)}]
      (let [tcp (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-tcp tcp))
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"Bad1\",\"kind\":\"bot\"}\n")
          (is (= "invalid_name" (:code (read-tcp tcp))))
          (let [snapshot (read-tcp tcp)]
            (is (= {:player nil :join_retry_after_ms 5000} (:self snapshot)))
            (is (= [] (:players snapshot))))
          (reset! clock 2000)
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
          (let [reply (read-tcp tcp)]
            (is (= "join_cooldown" (:code reply)))
            (is (= 4000 (:retry_after_ms reply))))
          (is (= 4000 (get-in (read-tcp tcp) [:self :join_retry_after_ms])))
          (reset! clock 6000)
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
          (read-admission #(read-tcp tcp) "p1")
          (finally (.close ^Socket (:socket tcp))))))))

(deftest pending-spawn-times-out-with-error-before-websocket-close
  (state/transact! (fn [world] {:world (-> world (assoc-in [:config :width] 5)
                                         (assoc-in [:config :height] 5))}))
  (let [clock (atom 1000) calendar (atom 1800000000000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms #(deref calendar)}]
      (let [tcp (tcp-client (:tcp-port server)) ws (ws-client (:ws-port server))]
        (try
          (check-handshake #(read-tcp tcp))
          (check-handshake #(read-ws ws))
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"Alice\",\"kind\":\"human\"}\n")
          (read-admission #(read-tcp tcp) "p1")
          (dotimes [_ 3] (read-ws ws))
          (reset! clock 2000)
          (swap! calendar + 1000)
          (.join (.sendText ^WebSocket (:socket ws)
                           "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}" true))
          (let [messages (vec (repeatedly 4 #(read-ws ws)))]
            (is (= ["welcome" "entry_result" "event" "state_update"] (mapv :type messages)))
            (is (= "spawning" (:status (second messages))))
            (is (= 5000 (:spawn_remaining_ms (second messages)))))
          (dotimes [_ 2] (read-tcp tcp))
          (reset! clock 7000)
          (swap! calendar + 5000)
          ((:process-time! server))
          (let [error (read-ws ws)]
            (is (= "spawn_timeout" (:code error)))
            (is (true? (:disconnect error))))
          (is (= 1008 (deref (:closed ws) 3000 ::timeout)))
          (is (= "leave" (:kind (read-tcp tcp))))
          (is (= "state_update" (:type (read-tcp tcp))))
          (is (= #{"p1"} (set (keys (:players (state/snapshot))))))
          (finally
            (.close ^Socket (:socket tcp))
            (.abort ^WebSocket (:socket ws))))))))

(deftest background-timer-finishes-and-restarts-round-without-moving-snakes
  (let [clock (atom 1000)]
    (with-server [server {:timer-ms 5 :monotonic-ms #(deref clock)
                         :unix-ms #(+ 1800000000000 @clock)}]
      (let [tcp (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-tcp tcp))
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
          (let [initial (read-admission #(read-tcp tcp) "p1")]
            (reset! clock 181000)
            (is (= "round_result" (:type (read-tcp tcp))))
            (let [intermission (read-tcp tcp)]
              (is (= {:phase "intermission" :remaining_ms 5000} (:round intermission)))
              (is (= (:snakes initial) (:snakes intermission)))
              (is (= 0 (:tick intermission))))
            (reset! clock 186000)
            (let [next-round (read-tcp tcp)]
              (is (= {:phase "playing" :remaining_ms 180000} (:round next-round)))
              (is (= (:snakes initial) (:snakes next-round)))
              (is (= 0 (:tick next-round)))))
          (finally (.close ^Socket (:socket tcp))))))))

(deftest commands-from-human-and-bot-queue-turns-without-ack-or-broadcast-loop
  (with-server [server {:monotonic-ms (constantly 1000) :unix-ms (constantly 1800000000000)}]
    (let [ws (ws-client (:ws-port server)) tcp (tcp-client (:tcp-port server))]
      (try
        (check-handshake #(read-ws ws))
        (check-handshake #(read-tcp tcp))
        (.join (.sendText ^WebSocket (:socket ws)
                         "{\"type\":\"join\",\"name\":\"Alice\",\"kind\":\"human\"}" true))
        (read-admission #(read-ws ws) "p1")
        (dotimes [_ 3] (read-tcp tcp))
        (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
        (read-admission #(read-tcp tcp) "p2")
        (dotimes [_ 3] (read-ws ws))
        (let [before (state/snapshot)]
          (doseq [text ["  TURN\t LEFT " "поверни налево" "turn left" "help"]]
            (write-tcp! tcp (str (json/write-str {:type "command" :text text
                                                 :reason "bot: choose a safe neighbor"}) "\n")))
          ;; help — барьер на том же соединении: ни один поворот не породил ACK/снимок.
          (is (= "help" (:type (read-tcp tcp))))
          (doseq [text ["go up" "go down" "иди влево" "go down" "помощь"]]
            (.join (.sendText ^WebSocket (:socket ws)
                             (json/write-str {:type "command" :text text}) true)))
          (is (= "help" (:type (read-ws ws))))
          (is (= [:up :left] (get-in (state/snapshot) [:snakes "p1" :queue])))
          (is (= [:up :left] (get-in (state/snapshot) [:snakes "p2" :queue])))
          (is (= before (-> (state/snapshot)
                            (assoc-in [:snakes "p1" :queue] [])
                            (assoc-in [:snakes "p2" :queue] [])))))
        (.join (.sendText ^WebSocket (:socket ws)
                         "{\"type\":\"command\",\"text\":\"go north\"}" true))
        (is (= "unknown_command" (:code (read-ws ws))))
        (write-tcp! tcp "{\"type\":\"command\",\"text\":\"scores\"}\n")
        (is (= "scores" (:type (read-tcp tcp))))
        ;; Ответы scores и unknown_command не ушли второму клиенту.
        (.join (.sendText ^WebSocket (:socket ws)
                         "{\"type\":\"command\",\"text\":\"players\"}" true))
        (let [reply (read-ws ws)]
          (is (= "players" (:type reply)))
          (is (= ["alive" "alive"] (mapv :status (:players reply)))))
        (write-tcp! tcp "{\"type\":\"command\",\"text\":\"go up\",\"reason\":false}\n")
        (is (= "bad_message" (:code (read-tcp tcp))))
        (is (= 0 (:tick (state/snapshot))))
        (finally
          (.close ^Socket (:socket tcp))
          (.abort ^WebSocket (:socket ws)))))))

(deftest commands-before-admission-and-during-cooldown
  (with-server [server {:monotonic-ms (constantly 1000) :unix-ms (constantly 1800000000000)}]
    (let [tcp (tcp-client (:tcp-port server))]
      (try
        (check-handshake #(read-tcp tcp))
        (write-tcp! tcp "{\"type\":\"command\",\"text\":\"go up\"}\n")
        (is (= "not_joined" (:code (read-tcp tcp))))
        (write-tcp! tcp "{\"type\":\"command\",\"text\":\"кто играет\"}\n")
        (is (= {:type "players" :players []} (read-tcp tcp)))
        (write-tcp! tcp "{\"type\":\"command\",\"text\":\" ВОЗРОДИТЬСЯ \"}\n")
        (let [error (read-tcp tcp)]
          (is (= "not_joined" (:code error)))
          (is (= 5000 (:retry_after_ms error))))
        (is (= 5000 (get-in (read-tcp tcp) [:self :join_retry_after_ms])))
        (write-tcp! tcp "{\"type\":\"command\",\"text\":\"HELP\"}\n")
        (is (= "help" (:type (read-tcp tcp))))
        (is (= 6000 (get-in (state/snapshot) [:connections "c1" :join-retry-at-ms])))
        (finally (.close ^Socket (:socket tcp)))))))

(deftest game-ticks-share-snapshots-and-respect-round-boundaries
  (let [clock (atom 1000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)}]
      (let [ws (ws-client (:ws-port server)) tcp (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-ws ws))
          (check-handshake #(read-tcp tcp))
          (.join (.sendText ^WebSocket (:socket ws)
                           "{\"type\":\"join\",\"name\":\"Alice\",\"kind\":\"human\"}" true))
          (read-admission #(read-ws ws) "p1")
          (dotimes [_ 3] (read-tcp tcp))
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
          (read-admission #(read-tcp tcp) "p2")
          (dotimes [_ 3] (read-ws ws))
          (doseq [text ["go up" "go left" "help"]]
            (.join (.sendText ^WebSocket (:socket ws) (json/write-str {:type "command" :text text}) true)))
          (is (= "help" (:type (read-ws ws))))
          (reset! clock 1149)
          (is (nil? ((:run-tick! server))))
          (is (= 0 (:tick (state/snapshot))))
          (reset! clock 1150)
          (is (true? (:stepped? ((:run-tick! server)))))
          (let [human (read-ws ws) bot (read-tcp tcp)]
            (is (= 1 (:tick human) (:tick bot)))
            (is (= (dissoc human :self) (dissoc bot :self)))
            (is (= "p1" (get-in human [:self :player])))
            (is (= "p2" (get-in bot [:self :player])))
            (is (= [3 1] (get-in human [:snakes 0 :body 0])))
            (is (= "up" (get-in human [:snakes 0 :dir])))
            (is (= #{:id :name :body :dir :alive} (set (keys (first (:snakes human))))))
            (is (every? true? (map :alive (:snakes human)))))
          (is (nil? ((:run-tick! server))) "Повторная проверка не исполняет второй тик")
          (reset! clock 1300)
          ((:run-tick! server))
          (let [a (read-ws ws) b (read-tcp tcp)]
            (is (= 2 (:tick a) (:tick b)))
            (is (= [2 1] (get-in a [:snakes 0 :body 0])))
            (is (= "left" (get-in a [:snakes 0 :dir]))))
          ;; Совпадение срока раунда и следующего тика: сначала round_result.
          (state/transact! #(hash-map :world (assoc-in % [:round :deadline-ms] 1450)))
          (reset! clock 1450)
          ((:run-tick! server))
          (doseq [read-message [#(read-ws ws) #(read-tcp tcp)]]
            (is (= "round_result" (:type (read-message))))
            (let [message (read-message)]
              (is (= {:phase "intermission" :remaining_ms 5000} (:round message)))
              (is (= 2 (:tick message)))
              (is (= [2 1] (get-in message [:snakes 0 :body 0])))))
          (reset! clock 1600)
          ((:run-tick! server))
          (is (= 2 (:tick (read-ws ws)) (:tick (read-tcp tcp))))
          (reset! clock 6450)
          ((:run-tick! server))
          (is (= 2 (:tick (read-ws ws)) (:tick (read-tcp tcp))))
          (reset! clock 6599)
          (is (nil? ((:run-tick! server))))
          (reset! clock 6600)
          ((:run-tick! server))
          (is (= 3 (:tick (read-ws ws)) (:tick (read-tcp tcp))))
          (finally
            (.close ^Socket (:socket tcp))
            (.abort ^WebSocket (:socket ws))))))))

(deftest configured-period-and-background-loop-drive-real-movement
  (state/transact! #(hash-map :world (assoc-in % [:config :tick-ms] 50)))
  (with-server [server {:timer-ms 5}]
    (let [tcp (tcp-client (:tcp-port server))]
      (try
        (check-handshake #(read-tcp tcp) 50)
        (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
        (read-admission #(read-tcp tcp) "p1")
        (doseq [n [1 2 3]]
          (let [message (read-tcp tcp)]
            (is (= "state_update" (:type message)))
            (is (= n (:tick message)))
            (is (= [(+ 3 n) 2] (get-in message [:snakes 0 :body 0])))))
        (finally (.close ^Socket (:socket tcp)))))))

(deftest configured-period-has-no-early-duplicate-or-burst-ticks
  (state/transact! #(hash-map :world (assoc-in % [:config :tick-ms] 30)))
  (let [clock (atom 1000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)}]
      (let [tcp (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-tcp tcp) 30)
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
          (read-admission #(read-tcp tcp) "p1")
          (reset! clock 1029)
          (is (nil? ((:run-tick! server))))
          (reset! clock 1030)
          ((:run-tick! server))
          (is (= 1 (:tick (read-tcp tcp))))
          (is (nil? ((:run-tick! server))))
          (reset! clock 5000)
          ((:run-tick! server))
          (is (= 2 (:tick (read-tcp tcp))))
          (is (nil? ((:run-tick! server))))
          (finally (.close ^Socket (:socket tcp))))))))

(deftest death-event-precedes-dead-snapshot-and-respawn-keeps-identity
  (let [clock (atom 1000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)}]
      (let [tcp (tcp-client (:tcp-port server)) ws (ws-client (:ws-port server))]
        (try
          (check-handshake #(read-tcp tcp))
          (check-handshake #(read-ws ws))
          (write-tcp! tcp "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
          (read-admission #(read-tcp tcp) "p1")
          (dotimes [_ 3] (read-ws ws))
          (state/transact!
            (fn [world]
              {:world (-> world
                          (assoc-in [:snakes "p1"] {:body [[39 5] [38 5] [37 5]]
                                                    :dir :right :queue [] :growth 0})
                          (assoc-in [:players "p1" :score] 7))}))
          (reset! clock 1150)
          ((:run-tick! server))
          (doseq [read-message [#(read-tcp tcp) #(read-ws ws)]]
            (is (= {:type "event" :kind "death" :player "p1" :reason "wall"} (read-message)))
            (let [message (read-message)]
              (is (= "dead" (get-in message [:players 0 :status])))
              (is (= [] (:snakes message)))
              (is (= 7 (get-in message [:scores :p1])))
              (is (= 1 (:tick message)))
              (is (every? (fn [[x y]] (and (<= 0 x 39) (<= 0 y 29))) (:food message)))))
          (write-tcp! tcp "{\"type\":\"command\",\"text\":\"respawn\"}\n")
          (is (= "entry_result" (:type (read-tcp tcp))))
          (is (= "respawn" (:kind (read-tcp tcp)) (:kind (read-ws ws))))
          (let [message (read-tcp tcp)]
            (is (= "p1" (get-in message [:self :player])))
            (is (= 0 (get-in message [:scores :p1])))
            (is (= 1 (:tick message))))
          (is (= "state_update" (:type (read-ws ws))))
          (finally
            (.close ^Socket (:socket tcp))
            (.abort ^WebSocket (:socket ws))))))))

(deftest waiting-countdown-updates-every-configured-tick-without-game-steps
  (let [clock (atom 1000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)}]
      (let [tcp (tcp-client (:tcp-port server))]
        (try
          (check-handshake #(read-tcp tcp))
          (reset! clock 1149)
          ((:process-time! server))
          (write-tcp! tcp "{\"type\":\"command\",\"text\":\"help\"}\n")
          (is (= "help" (:type (read-tcp tcp))))
          (reset! clock 1150)
          ((:process-time! server))
          (let [message (read-tcp tcp)]
            (is (= "state_update" (:type message)))
            (is (= 0 (:tick message)))
            (is (= {:phase "waiting" :remaining_ms nil} (:round message))))
          (is (= 0 (:tick (state/snapshot))))
          (finally (.close ^Socket (:socket tcp))))))))

(deftest full-session-late-join-control-leave-and-reconnect
  (let [clock (atom 1000)]
    (with-server [server {:monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)}]
      (let [bot (tcp-client (:tcp-port server)) human (atom nil) returned (atom nil)]
        (try
          (check-handshake #(read-tcp bot))
          (write-tcp! bot "{\"type\":\"join\",\"name\":\"SnakeBot\",\"kind\":\"bot\"}\n")
          (read-admission #(read-tcp bot) "p1")
          (doseq [[now n] [[1150 1] [1300 2]]]
            (reset! clock now)
            ((:run-tick! server))
            (is (= n (:tick (read-tcp bot)))))
          ;; Позднее подключение сразу получает актуальный мир без истории.
          (reset! human (ws-client (:ws-port server)))
          (is (= "hello" (:type (read-ws @human))))
          (let [message (read-ws @human)]
            (is (= 2 (:tick message)))
            (is (= {:phase "playing" :remaining_ms 179700} (:round message)))
            (is (= [5 2] (get-in message [:snakes 0 :body 0])))
            (is (= {:player nil :join_retry_after_ms 0} (:self message))))
          (.join (.sendText ^WebSocket (:socket @human)
                           "{\"type\":\"join\",\"name\":\"Alice\",\"kind\":\"human\"}" true))
          (let [self (read-admission #(read-ws @human) "p2")
                observed (vec (repeatedly 3 #(read-tcp bot)))]
            (is (= ["join" "spawn" "state_update"] (mapv #(or (:kind %) (:type %)) observed)))
            (is (= (dissoc self :self) (dissoc (last observed) :self)))
            (is (= 179700 (get-in self [:round :remaining_ms]))))
          (doseq [text ["go up" "go right" "help"]]
            (.join (.sendText ^WebSocket (:socket @human) (json/write-str {:type "command" :text text}) true)))
          (is (= "help" (:type (read-ws @human))))
          (write-tcp! bot "{\"type\":\"command\",\"text\":\"go up\",\"reason\":\"safe neighbor\"}\n{\"type\":\"command\",\"text\":\"help\"}\n")
          (is (= "help" (:type (read-tcp bot))))
          (doseq [[now n head direction] [[1450 3 [3 4] "up"] [1600 4 [4 4] "right"]]]
            (reset! clock now)
            ((:run-tick! server))
            (let [a (read-ws @human) b (read-tcp bot)]
              (is (= n (:tick a) (:tick b)))
              (is (= (dissoc a :self) (dissoc b :self)))
              (is (= head (get-in a [:snakes 1 :body 0])))
              (is (= direction (get-in a [:snakes 1 :dir])))))
          (.join (.sendText ^WebSocket (:socket @human) "{\"type\":\"leave\"}" true))
          (is (= 1000 (deref (:closed @human) 3000 ::timeout)))
          (is (= {:type "event" :kind "leave" :player "p2" :reason nil} (read-tcp bot)))
          (let [message (read-tcp bot)]
            (is (= ["p1"] (mapv :id (:players message)) (mapv :id (:snakes message))))
            (is (= 4 (:tick message))))
          ;; Имя освобождено; новое соединение не наследует ID и состояние p2.
          (reset! returned (ws-client (:ws-port server)))
          (is (= "hello" (:type (read-ws @returned))))
          (let [message (read-ws @returned)]
            (is (= 4 (:tick message)))
            (is (nil? (get-in message [:self :player])))
            (is (= ["p1"] (mapv :id (:players message)))))
          (.join (.sendText ^WebSocket (:socket @returned)
                           "{\"type\":\"join\",\"name\":\"Alice\",\"kind\":\"human\"}" true))
          (let [message (read-admission #(read-ws @returned) "p3")]
            (is (= ["p1" "p3"] (mapv :id (:players message)))))
          (dotimes [_ 3] (read-tcp bot))
          (write-tcp! bot "{\"type\":\"command\",\"text\":\"turn right\"}\n{\"type\":\"command\",\"text\":\"help\"}\n")
          (is (= "help" (:type (read-tcp bot))))
          (doseq [text ["go down" "help"]]
            (.join (.sendText ^WebSocket (:socket @returned) (json/write-str {:type "command" :text text}) true)))
          (is (= "help" (:type (read-ws @returned))))
          (reset! clock 1750)
          ((:run-tick! server))
          (let [a (read-ws @returned) b (read-tcp bot)]
            (is (= 5 (:tick a) (:tick b)))
            (is (= (dissoc a :self) (dissoc b :self)))
            (is (= "p3" (get-in a [:self :player])))
            (is (= "p1" (get-in b [:self :player])))
            (is (= [[6 0] [3 3]] (mapv #(first (:body %)) (:snakes a))))
            (is (every? #(= #{:id :name :body :dir :alive} (set (keys %))) (:snakes a))))
          (finally
            (.close ^Socket (:socket bot))
            (doseq [client [@human @returned]]
              (when client (.abort ^WebSocket (:socket client))))))))))
