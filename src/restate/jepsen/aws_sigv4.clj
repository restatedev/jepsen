; Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
;
; This file is part of the Restate Jepsen test suite,
; which is released under the MIT license.
;
; You can find a copy of the license in file LICENSE in the root
; directory of this repository or package, or at
; https://github.com/restatedev/jepsen/blob/main/LICENSE

(ns restate.jepsen.aws-sigv4
  "Minimal AWS Signature Version 4 HTTP client for direct backend verification against
  local S3/DynamoDB emulators (or custom endpoints) without SSH, IMDS, or external CLIs."
  (:require
   [cheshire.core :as json]
   [clojure.string :as str]
   [hato.client :as hc]
   [restate.http :as hu])
  (:import
   (java.net URI URLDecoder URLEncoder)
   (java.nio.charset StandardCharsets)
   (java.security MessageDigest)
   (java.time ZoneOffset ZonedDateTime)
   (java.time.format DateTimeFormatter)
   (javax.crypto Mac)
   (javax.crypto.spec SecretKeySpec)))

(def ^:private amz-date-fmt
  (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'") ZoneOffset/UTC))

(defn- hex [bytes]
  (apply str (map #(format "%02x" (bit-and % 0xff)) bytes)))

(defn- sha256-hex [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (hex (.digest md (.getBytes s StandardCharsets/UTF_8)))))

(defn- hmac-sha256 [key-bytes ^String data]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. key-bytes "HmacSHA256"))
    (.doFinal mac (.getBytes data StandardCharsets/UTF_8))))

(defn- aws-encode [^String s]
  (-> (URLEncoder/encode s "UTF-8")
      (str/replace "+" "%20")
      (str/replace "*" "%2A")
      (str/replace "%7E" "~")))

(defn- canonical-uri [^URI uri]
  (let [decoded (let [p (.getPath uri)] (if (str/blank? p) "/" p))]
    (->> (str/split decoded #"/" -1)
         (map aws-encode)
         (str/join "/"))))

(defn- canonical-query [^URI uri]
  (let [raw (.getRawQuery uri)]
    (if (str/blank? raw)
      ""
      (->> (str/split raw #"&")
           (map (fn [pair]
                  (let [[k v] (str/split pair #"=" 2)
                        dk (URLDecoder/decode k "UTF-8")
                        dv (URLDecoder/decode (or v "") "UTF-8")]
                    [(aws-encode dk) (aws-encode dv)])))
           (sort-by (juxt first second))
           (map (fn [[k v]] (str k "=" v)))
           (str/join "&")))))

(defn sign-headers
  "Computes AWS SigV4 headers for an HTTP request (including canonical query parameters)."
  [{:keys [method url service region access-key-id secret-access-key body headers timestamp]
    :or {body "" headers {}}}]
  (let [uri (URI/create url)
        host (if (pos? (.getPort uri))
               (str (.getHost uri) ":" (.getPort uri))
               (.getHost uri))
        c-uri (canonical-uri uri)
        c-query (canonical-query uri)
        amz-date (.format amz-date-fmt (or timestamp (ZonedDateTime/now ZoneOffset/UTC)))
        date-stamp (subs amz-date 0 8)
        payload-hash (sha256-hex body)
        lower-headers (merge {"host" host
                              "x-amz-content-sha256" payload-hash
                              "x-amz-date" amz-date}
                             (into {} (map (fn [[k v]] [(str/lower-case (name k)) (str/trim (str v))]) headers)))
        sorted-keys (sort (keys lower-headers))
        canonical-headers (apply str (map #(str % ":" (get lower-headers %) "\n") sorted-keys))
        signed-headers (str/join ";" sorted-keys)
        canonical-request (str/join "\n" [(str/upper-case (name method))
                                          c-uri
                                          c-query
                                          canonical-headers
                                          signed-headers
                                          payload-hash])
        scope (str date-stamp "/" region "/" service "/aws4_request")
        string-to-sign (str/join "\n" ["AWS4-HMAC-SHA256" amz-date scope (sha256-hex canonical-request)])
        k-date (hmac-sha256 (.getBytes (str "AWS4" secret-access-key) StandardCharsets/UTF_8) date-stamp)
        k-region (hmac-sha256 k-date region)
        k-service (hmac-sha256 k-region service)
        k-signing (hmac-sha256 k-service "aws4_request")
        signature (hex (hmac-sha256 k-signing string-to-sign))
        authorization (str "AWS4-HMAC-SHA256 Credential=" access-key-id "/" scope
                           ", SignedHeaders=" signed-headers
                           ", Signature=" signature)]
    (-> lower-headers
        (dissoc "host")
        (assoc "authorization" authorization))))

(defn s3-object-exists?
  "Checks whether an object exists in an S3-compatible store via a signed HEAD request."
  [{:keys [endpoint region access-key-id secret-access-key bucket key]}]
  (let [url (str (str/replace endpoint #"/+$" "") "/" bucket "/" key)
        headers (sign-headers {:method :head
                               :url url
                               :service "s3"
                               :region region
                               :access-key-id access-key-id
                               :secret-access-key secret-access-key})
        res (hc/head url {:http-client hu/client
                          :headers headers
                          :timeout 10000
                          :throw-exceptions? false})]
    (if (= 200 (:status res))
      {:found? true
       :status 200
       :content-length (some-> (get-in res [:headers "content-length"]) parse-long)}
      {:found? false
       :status (:status res)
       :not-found? (= 404 (:status res))
       :error (str "S3 HEAD " url " returned HTTP " (:status res))})))

(defn s3-get-object
  "Fetches an object body from an S3-compatible store via a signed GET request."
  [{:keys [endpoint region access-key-id secret-access-key bucket key]}]
  (let [url (str (str/replace endpoint #"/+$" "") "/" bucket "/" key)
        headers (sign-headers {:method :get
                               :url url
                               :service "s3"
                               :region region
                               :access-key-id access-key-id
                               :secret-access-key secret-access-key})
        res (hc/get url {:http-client hu/client
                         :headers headers
                         :timeout 10000
                         :throw-exceptions? false})]
    (if (= 200 (:status res))
      {:found? true :status 200 :body (:body res)}
      {:found? false
       :status (:status res)
       :not-found? (= 404 (:status res))
       :error (str "S3 GET " url " returned HTTP " (:status res))})))

(defn s3-prefix-non-empty?
  "Checks whether at least one object exists under `prefix` in an S3-compatible bucket
  using a signed ListObjectsV2 request."
  [{:keys [endpoint region access-key-id secret-access-key bucket prefix]}]
  (let [url (str (str/replace endpoint #"/+$" "") "/" bucket
                 "?list-type=2&max-keys=1&prefix=" (aws-encode prefix))
        headers (sign-headers {:method :get
                               :url url
                               :service "s3"
                               :region region
                               :access-key-id access-key-id
                               :secret-access-key secret-access-key})
        res (hc/get url {:http-client hu/client
                         :headers headers
                         :timeout 10000
                         :throw-exceptions? false})
        body (or (:body res) "")]
    (cond
      (not= 200 (:status res))
      {:found? false
       :error (str "S3 ListObjectsV2 " url " returned HTTP " (:status res))}

      (re-find #"<Contents>" body)
      {:found? true
       :sample-key (second (re-find #"<Key>([^<]+)</Key>" body))}

      :else
      {:found? false
       :error (str "no objects found under s3://" bucket "/" prefix)})))

(defn dynamodb-item-exists?
  "Checks whether a partition key exists in a DynamoDB table via a signed GetItem call."
  [{:keys [endpoint region access-key-id secret-access-key table key]}]
  (let [url (str (str/replace endpoint #"/+$" "") "/")
        body (json/generate-string {:TableName table
                                    :ProjectionExpression "pk"
                                    :Key {:pk {:S key}}})
        headers (sign-headers {:method :post
                               :url url
                               :service "dynamodb"
                               :region region
                               :access-key-id access-key-id
                               :secret-access-key secret-access-key
                               :body body
                               :headers {"content-type" "application/x-amz-json-1.0"
                                         "x-amz-target" "DynamoDB_20120810.GetItem"}})
        res (hc/post url {:http-client hu/client
                          :headers headers
                          :body body
                          :timeout 10000
                          :throw-exceptions? false})]
    (cond
      (not= 200 (:status res))
      {:found? false
       :error (str "DynamoDB GetItem returned HTTP " (:status res) ": " (:body res))}

      (contains? (json/parse-string (:body res)) "Item")
      {:found? true}

      :else
      {:found? false
       :error (str "item " key " not found in table " table)})))
