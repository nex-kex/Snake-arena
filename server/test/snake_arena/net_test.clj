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
  `(let [~binding (net/start-server! (merge {:ws-port 0 :tcp-port 0} ~options))]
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

(defn- check-handshake [read-message]
  (let [hello (read-message) state (read-message)]
    (is (= "hello" (:type hello)))
    (is (= 1 (:protocol_version hello)))
    (is (= 150 (get-in hello [:config :tick_ms])))
    (is (= "state_update" (:type state)))
    (is (= {:phase "waiting" :remaining_ms nil} (:round state)))
    (is (= {:player nil :join_retry_after_ms 0} (:self state)))
    (is (= [] (:food state)))
    (is (= [] (:players state)))))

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
