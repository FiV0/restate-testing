(ns org.example-test
  (:require [clojure.test :refer [deftest is]]
            [org.example])
  (:import (org.example Library KotlinLibraryKt)))

(deftest java-interop
  (is (true? (Library/someLibraryMethod))))

(deftest kotlin-interop
  (is (= "Hello, World!" (KotlinLibraryKt/myFunction))))
