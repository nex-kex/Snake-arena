(ns snake-arena.state-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [snake-arena.state :as state]))

;; Каждый тест получает собственный ref без публичной операции сброса ID мира.
(use-fixtures :each
  (fn [run-test]
    (with-redefs-fn {#'state/world (ref (state/initial-world))}
      run-test)))

(deftest initial-world-matches-specification
  (let [expected {:config {:width 40 :height 30 :tick-ms 150
                           :round-ms 180000 :intermission-ms 5000
                           :spawn-wait-ms 5000 :join-cooldown-ms 5000
                           :max-players 7 :max-name-length 16
                           :min-food 5 :max-queued-turns 2}
                  :tick 0
                  :next-connection-id 1
                  :next-player-id 1
                  :next-entry-order 1
                  :round {:number 0 :phase :waiting :deadline-ms nil}
                  :connections {} :players {} :snakes {}
                  :entries {} :spawn-claims {} :food #{} :last-result nil}]
    (is (= expected (state/initial-world)))
    (is (= expected (state/snapshot)))))

;; Тестовый чистый переход: открытие транспорта не создаёт игрока или змейку.
;; Сетевой обработчик и публикация hello/state_update появятся отдельно.
(defn- open-connection [world]
  (let [id (str "c" (:next-connection-id world))]
    {:world (-> world
                (update :next-connection-id inc)
                (assoc-in [:connections id]
                          {:player-id nil :join-retry-at-ms nil}))
     :connection-id id}))

(deftest transaction-returns-its-own-snapshot-and-result
  (let [before (state/snapshot)
        first-result (state/transact! open-connection)
        second-result (state/transact! open-connection)]
    (is (= "c1" (:connection-id first-result)))
    (is (= "c2" (:connection-id second-result)))
    (is (= (state/initial-world) before))
    (is (= {"c1" {:player-id nil :join-retry-at-ms nil}}
           (:connections (:world first-result))))
    (is (= (:world second-result) (state/snapshot)))
    (is (= before
           (assoc (state/snapshot) :connections {} :next-connection-id 1)))))

(deftest transaction-accepts-fixed-input-and-keeps-result
  (state/transact! open-connection)
  (let [result (state/transact!
                (fn [world id now-ms cooldown-ms]
                  {:world (assoc-in world [:connections id :join-retry-at-ms]
                                    (+ now-ms cooldown-ms))
                   :reply {:code :invalid_name :retry-after-ms cooldown-ms}})
                "c1" 123000 5000)]
    (is (= 128000 (get-in (state/snapshot)
                         [:connections "c1" :join-retry-at-ms])))
    (is (= {:code :invalid_name :retry-after-ms 5000} (:reply result)))
    (is (= (:world result) (state/snapshot)))))

(deftest failed-transaction-does-not-change-world
  (let [before (state/snapshot)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed"
          (state/transact! (fn [_] (throw (ex-info "failed" {}))))))
    (is (= before (state/snapshot)))
    (doseq [result [nil {} {:world nil} {:world []}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Переход должен вернуть"
            (state/transact! (constantly result))))
      (is (= before (state/snapshot))))))

(deftest unchanged-world-can-still-return-a-result
  (let [before (state/snapshot)
        result (state/transact! (fn [world] {:world world :reply :ignored}))]
    (is (= {:world before :reply :ignored} result))
    (is (= before (state/snapshot)))))

(deftest concurrent-transactions-do-not-lose-updates
  (let [start (promise)
        n 32
        workers (mapv (fn [_]
                        (future @start (state/transact! open-connection)))
                      (range n))]
    (try
      (deliver start true)
      (let [results (mapv #(deref % 10000 ::timeout) workers)
            world (state/snapshot)]
        (is (not-any? #{::timeout} results) "Все транзакции завершились")
        (is (= (set (map #(str "c" %) (range 1 (inc n))))
               (set (map :connection-id results))
               (set (keys (:connections world)))))
        (is (= (inc n) (:next-connection-id world)))
        ;; Каждый результат содержит ровно свой снимок в порядке commit.
        (is (= (set (range 1 (inc n)))
               (set (map #(count (:connections (:world %))) results)))))
      (finally
        (doseq [worker workers] (future-cancel worker))))))
