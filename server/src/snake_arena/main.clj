(ns snake-arena.main
  "Точка входа: запуск и корректная остановка транспортов и игрового цикла."
  (:require [snake-arena.net :as net]))

(defn -main [& _args]
  (let [server (net/start-server!)
        stopped (promise)
        hook (Thread. ^Runnable (fn []
                                  (try ((:stop! server))
                                       (finally (deliver stopped true)))))]
    (.addShutdownHook (Runtime/getRuntime) hook)
    (println (str "snake-arena server: ws :" (:ws-port server)
                  ", tcp :" (:tcp-port server)))
    (try
      @stopped
      (finally
        ((:stop! server))
        (try (.removeShutdownHook (Runtime/getRuntime) hook)
             (catch IllegalStateException _))))))
