(ns dacite.examples.dsync.cljs-test
  "nbb side of the dsync slice 1 tests. Run from the repo root:

     npm run dsync:test

   The checks are `dacite.examples.dsync.checks`. The JVM runs the same
   checks from `dacite.examples.dsync.local-test`.

   The LMDB checks need the `lmdb` addon. When it does not load, they are
   skipped and this exits 2."
  (:require [dacite.store.check :as check]
            [dacite.examples.dsync.checks :as checks]
            [dacite.store.nbb.lmdb :as lmdb]))

(defn- lmdb-gap
  "nil when an LMDB environment opens, else the error that kept it shut."
  []
  (let [dir ((:tmp-dir checks/env) "dacite-dsync-lmdb-probe-")]
    (try (lmdb/lmdb-close (lmdb/lmdb-store dir)) nil
         (catch :default e
           (when (re-find #"Cannot find module|ERR_DLOPEN|\.node|No native build"
                          (str (ex-message e) e))
             e))
         (finally ((:rm-rf checks/env) dir)))))

(defn -main
  [& _]
  (let [gap (lmdb-gap)
        names (cond->> (sort (keys checks/checks))
                gap (remove #(re-find #"lmdb" %)))
        rows (mapv #(check/run-one checks/checks checks/env %) names)
        bad (mapcat (fn [{:keys [name problems]}]
                      (map #(str name ": " %) problems))
                    rows)]
    (println (str "dsync checks: " (count rows) " tests, " (count bad)
                  " problems, slowest " (check/slowest rows)))
    (doseq [p bad] (println "  FAIL" p))
    (when gap
      (println "dsync lmdb SKIP: the native addon did not load.")
      (println (str "  " (ex-message gap))))
    (cond
      (pos? (count bad)) (js/process.exit 1)
      gap (js/process.exit 2)
      :else (println "dsync tests passed"))))
