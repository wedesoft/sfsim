;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de>
;; SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.ppo
    "Environment sampling and loss functions for Proximal Policy Optimization (PPO)"
    (:require
      ; [libpython-clj2.require :refer (require-python)]
      ; [libpython-clj2.python :refer (py.) :as py]
      [malli.core :as m]
      ; [sfsim.mlp :refer (tensor logprob-of-action without-gradient mse-loss indeterministic-act entropy-of-distribution
      ;                    critic-observation)]
      [sfsim.environment :refer (environment-observation environment-update environment-reward environment-done?
                                 environment-truncate?)]
      [sfsim.util :refer (N)]))


(comment  ; Disabled under Windows

(require-python '[torch :as torch]
                '[builtins :as python])


;; Trajectory samples collected from an environment before conversion to tensors.
(def samples
  (m/schema [:map [:observations [:sequential [:sequential number?]]]
             [:actions [:sequential [:sequential number?]]]
             [:logprobs [:sequential [:sequential number?]]]
             [:next-observations [:sequential [:sequential number?]]]
             [:rewards [:sequential number?]]
             [:dones [:sequential :boolean]]
             [:truncates [:sequential :boolean]]]))

(def advantaged-samples
  (m/schema [:map [:observations [:sequential [:sequential number?]]]
             [:actions [:sequential [:sequential number?]]]
             [:logprobs [:sequential [:sequential number?]]]
             [:next-observations [:sequential [:sequential number?]]]
             [:rewards [:sequential number?]]
             [:dones [:sequential :boolean]]
             [:truncates [:sequential :boolean]]
             [:advantages [:sequential number?]]]))

;; Samples whose values are opaque Torch tensors (e.g. after tensor-batch).
(def tensor-samples
  (m/schema [:map-of :keyword :any]))


(defn sample-environment
  "Collect trajectory data from environment"
  {:malli/schema [:=> [:cat fn? fn? N] samples]}
  [environment-factory policy size]
  (loop [state             (environment-factory)
         observations      []
         actions           []
         logprobs          []
         next-observations []
         rewards           []
         dones             []
         truncates         []
         i                 size]
    (if (pos? i)
      (let [observation      (environment-observation state)
            sample           (policy observation)
            action           (:action sample)
            logprob          (:logprob sample)
            reward           (environment-reward state action)
            done             (environment-done? state)
            truncate         (environment-truncate? state)
            next-state       (if (or done truncate) (environment-factory) (environment-update state action))
            next-observation (environment-observation next-state)]
        (recur next-state
               (conj observations observation)
               (conj actions action)
               (conj logprobs logprob)
               (conj next-observations next-observation)
               (conj rewards reward)
               (conj dones done)
               (conj truncates truncate)
               (dec i)))
      {:observations      observations
       :actions           actions
       :logprobs          logprobs
       :next-observations next-observations
       :rewards           rewards
       :dones             dones
       :truncates         truncates})))


(defn random-order
  "Create a list of randomly ordered indices"
  {:malli/schema [:=> [:cat N] [:sequential :int]]}
  [n]
  (shuffle (range n)))


(defn shuffle-samples
  "Random shuffle of samples"
  {:malli/schema [:function [:=> [:cat tensor-samples] tensor-samples]
                  [:=> [:cat tensor-samples :any] tensor-samples]]}
  ([samples]
   (shuffle-samples samples (random-order (python/len (first (vals samples))))))
  ([samples indices]
   (zipmap (keys samples) (map #(torch/index_select % 0 (torch/tensor indices)) (vals samples)))))


(defn create-batches
  "Create mini batches from environment samples"
  {:malli/schema [:=> [:cat N tensor-samples] [:vector tensor-samples]]}
  [batch-size samples]
  (apply mapv (fn [& args] (zipmap (keys samples) args)) (map #(py. % split batch-size) (vals samples))))


(defn tensor-batch
  "Convert batch to Torch tensors"
  {:malli/schema [:=> [:cat [:map [:observations [:sequential [:sequential number?]]]
                              [:logprobs [:sequential [:sequential number?]]]
                              [:actions [:sequential [:sequential number?]]]
                              [:advantages [:sequential number?]]]]
                  [:map [:observations :any]
                        [:logprobs :any]
                        [:actions :any]
                        [:advantages :any]]]}
  [batch]
  {:observations (tensor (:observations batch))
   :logprobs (tensor (:logprobs batch))
   :actions (tensor (:actions batch))
   :advantages (tensor (:advantages batch))})


(defn deltas
  "Compute difference between actual reward plus discounted estimate of next state and estimated value of current state"
  {:malli/schema [:=> [:cat [:map [:observations [:sequential [:sequential number?]]]
                              [:next-observations [:sequential [:sequential number?]]]
                              [:rewards [:sequential number?]]
                              [:dones [:sequential :boolean]]]
                       fn? number?] [:vector number?]]}
  [{:keys [observations next-observations rewards dones]} critic gamma]
  (mapv (fn [observation next-observation reward done]
            (- (+ reward (if done 0.0 (* gamma (critic next-observation)))) (critic observation)))
        observations next-observations rewards dones))


(defn advantages
  "Compute advantages attributed to each action"
  {:malli/schema [:=> [:cat [:map [:dones [:sequential :boolean]]
                              [:truncates [:sequential :boolean]]]
                       [:sequential number?] number? number?] [:vector number?]]}
  [{:keys [dones truncates]} deltas gamma lambda]
  (vec
    (reverse
    (rest
      (reductions
        (fn [advantage [delta done truncate]]
            (+ delta (if (or done truncate) 0.0 (* gamma lambda advantage))))
        0.0
        (reverse (map vector deltas dones truncates)))))))


;; Subset of sample keys actually needed by deltas/advantages (partial batches in tests omit the rest).
(def partial-samples
  (m/schema [:map [:observations [:sequential [:sequential number?]]]
             [:next-observations [:sequential [:sequential number?]]]
             [:rewards [:sequential number?]]
             [:dones [:sequential :boolean]]
             [:truncates [:sequential :boolean]]]))


(defn assoc-advantages
  "Associate advantages with batch of samples"
  {:malli/schema [:=> [:cat fn? number? number? partial-samples]
                      [:and partial-samples [:map [:advantages [:sequential number?]]]]]}
  [critic gamma lambda batch]
  (let [deltas     (deltas batch critic gamma)
        advantages (advantages batch deltas gamma lambda)]
    (assoc batch :advantages advantages)))


(defn critic-target
  "Determine target values for critic"
  {:malli/schema [:=> [:cat [:map [:observations :any] [:advantages :any]] fn?] :any]}
  [{:keys [observations advantages]} critic]
  (without-gradient (torch/add (critic observations) advantages)))


(defn assoc-critic-target
  "Associate critic target values with batch of samples"
  {:malli/schema [:=> [:cat fn? tensor-samples] tensor-samples]}
  [critic batch]
  (let [target (critic-target batch critic)]
    (assoc batch :critic-target target)))


(defn normalize-advantages
  "Normalize advantages"
  {:malli/schema [:=> [:cat [:map [:advantages :any]]] [:map [:advantages :any]]]}
  [batch]
  (let [advantages (:advantages batch)]
    (assoc batch :advantages (torch/div (torch/sub advantages (torch/mean advantages)) (torch/std advantages)))))


(defn sample-with-advantage-and-critic-target
  "Create batches of samples and add add advantages and critic target values"
  {:malli/schema [:=> [:cat fn? :any :any N N number? number?] [:vector tensor-samples]]}
  [environment-factory actor critic size batch-size gamma lambda]
  (->> (sample-environment environment-factory (indeterministic-act actor) size)
       (assoc-advantages (critic-observation critic) gamma lambda)
       tensor-batch
       (assoc-critic-target critic)
       normalize-advantages
       shuffle-samples
       (create-batches batch-size)))


(defn probability-ratios
  "Probability ratios for a actions using updated policy and old policy"
  {:malli/schema [:=> [:cat [:map [:observations :any] [:logprobs :any] [:actions :any]] fn?] :any]}
  [{:keys [observations logprobs actions]} logprob-of-action]
  (let [updated-logprobs (logprob-of-action observations actions)]
    (torch/exp (torch/clamp (py. (torch/sub updated-logprobs logprobs) sum 1) -4.0 4.0))))


(defn clipped-surrogate-loss
  "Clipped surrogate loss (negative objective)"
  {:malli/schema [:=> [:cat :any :any number?] :any]}
  [probability-ratios advantages epsilon]
  (torch/mean
    (torch/neg
      (torch/min
        (torch/mul probability-ratios advantages)
        (torch/mul (torch/clamp probability-ratios (- 1.0 epsilon) (+ 1.0 epsilon)) advantages)))))


(defn actor-loss
  "Compute loss value for batch of samples and actor"
  {:malli/schema [:=> [:cat [:map [:observations :any] [:logprobs :any] [:actions :any] [:advantages :any]]
                       :any number? number?] :any]}
  [samples actor epsilon entropy-factor]
  (let [ratios         (probability-ratios samples (logprob-of-action actor))
        entropy        (torch/mul entropy-factor (torch/neg (torch/mean (entropy-of-distribution actor (:observations samples)))))
        surrogate-loss (clipped-surrogate-loss ratios (:advantages samples) epsilon)]
    (torch/add surrogate-loss entropy)))


(defn critic-loss
  "Compute loss value for batch of samples and critic"
  {:malli/schema [:=> [:cat [:map [:observations :any] [:critic-target :any]] :any] :any]}
  [samples critic]
  (let [criterion (mse-loss)
        loss      (criterion (critic (:observations samples)) (:critic-target samples))]
    loss))

)
