(ns snake-arena.broadcast-delivery-test
  "Проверки отказов транспорта без зависимости от поведения сетевого буфера ОС."
  (:require [clojure.data.json :as json]
            [clojure.test :refer [deftest is use-fixtures]]
            [snake-arena.net :as net]
            [snake-arena.state :as state])
  (:import [java.io IOException]))

(use-fixtures :each
  (fn [run-test] (with-redefs-fn {#'state/world (ref (state/initial-world))} run-test)))

(defn- transport [mode close-fails?]
  (let [messages (atom []) closed (atom 0)]
    {:messages messages :closed closed
     :transport {:send! (fn [text]
                          (case @mode
                            :throw (throw (IOException. "send failed"))
                            :false false
                            (do (swap! messages conj (json/read-str text :key-fn keyword)) true)))
                 :close! (fn [& _]
                           (swap! closed inc)
                           (when close-fails? (throw (IOException. "close failed"))))}}))

(defn- with-transports [test-fn]
  (let [callbacks (atom nil)
        clock (atom 1000)
        start (fn [port handlers]
                (reset! callbacks handlers)
                {:port port :stop! (fn [] nil)})]
    (with-redefs-fn {#'state/world (ref (state/initial-world))}
      (fn []
        (with-redefs [net/start-tcp-server start net/start-ws-server start]
          (let [server (net/start-server! {:ws-port 0 :tcp-port 0 :timer-ms nil
                                           :monotonic-ms #(deref clock) :unix-ms (constantly 1800000000000)})]
            (try (test-fn server @callbacks clock)
                 (finally ((:stop! server))))))))))

(deftest failed-recipient-does-not-interrupt-batch-or-reorder-newer-state
  (doseq [failure [:throw :false]]
    (with-transports
      (fn [server callbacks clock]
        (let [mode (atom nil)
              bad (transport mode true)
              good (transport (atom nil) false)
              c1 ((:open! callbacks) (:transport bad))
              c2 ((:open! callbacks) (:transport good))]
          ((:receive! callbacks) c1 "{\"type\":\"join\",\"name\":\"Alice\",\"kind\":\"human\"}")
          (reset! (:messages good) [])
          (reset! mode failure)
          (reset! clock 1150)
          ((:run-tick! server))
          (let [messages @(:messages good)]
            ;; Сначала завершён старый пакет, затем leave и снимок нового мира.
            (is (= ["state_update" "event" "state_update"] (mapv :type messages)))
            (is (= [1 1] (mapv :tick (filter #(= "state_update" (:type %)) messages))))
            (is (= "Alice" (get-in messages [0 :players 0 :name])))
            (is (= {:type "event" :kind "leave" :player "p1" :reason nil} (second messages)))
            (is (= [] (:players (last messages)) (:snakes (last messages))))
            (is (= "waiting" (get-in (last messages) [:round :phase]))))
          (is (= #{c2} (set (keys (:connections (state/snapshot))))))
          (is (pos? @(:closed bad)))
          ;; Запоздалый callback закрытия не порождает повторный leave.
          (let [before @(:messages good)]
            ((:close! callbacks) c1)
            (is (= before @(:messages good)))))))))

(deftest direct-reply-failure-also-cleans-connection-without-hurting-others
  (with-transports
    (fn [server callbacks _]
      (let [mode (atom nil) bad (transport mode true) good (transport (atom nil) false)
            c1 ((:open! callbacks) (:transport bad))
            c2 ((:open! callbacks) (:transport good))]
        (reset! mode :throw)
        ((:receive! callbacks) c1 "{\"type\":\"command\",\"text\":\"help\"}")
        (is (= #{c2} (set (keys (:connections (state/snapshot))))))
        (is (nil? ((:send! server) c1 {:type "help"})))
        ((:receive! callbacks) c2 "{\"type\":\"command\",\"text\":\"help\"}")
        (is (= "help" (:type (last @(:messages good)))))
        (is (= 3 (count @(:messages good))))))))
