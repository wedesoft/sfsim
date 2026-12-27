;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de> SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.camera
    "Camera movement math"
    (:require
      [clojure.math :refer (to-radians pow exp atan2 hypot)]
      [fastmath.vector :refer (vec3 mult add div cross normalize mag dot)]
      [fastmath.matrix :refer (cols->mat col)]
      [malli.core :as m]
      [sfsim.quaternion :as q]
      [sfsim.matrix :refer (fmat3 matrix->quaternion quaternion->matrix)]
      [sfsim.physics :as physics]
      [sfsim.util :refer (limit-angle)]))


(set! *unchecked-math* :warn-on-boxed)
(set! *warn-on-reflection* true)


(defn make-camera-state
  {:malli/schema [:=> [:cat] :map]}
  []
  {::domain ::slow
   ::distance 100.0
   ::roll 0.0
   ::pitch (to-radians -4.0)
   ::yaw 0.0
   ::target-distance 100.0
   ::target-roll 0.0
   ::target-pitch (to-radians -4.0)
   ::target-yaw 0.0
   ::pitch-offset (to-radians -6.0)})


(defn unit-cross
  "Determine a vector which is orthogonal to both a and b"
  {:malli/schema [:=> [:cat q/fvec3 q/fvec3] q/fvec3]}
  [a b]
  (let [c      (cross a b)
        length (mag c)]
    (if (zero? length)
      (q/orthogonal b)
      (div c length))))


(defn euler->quaternion
  "Convert Euler angles to quaternion for camera system"
  {:malli/schema [:=> [:cat :double :double :double] q/quaternion]}
  [yaw pitch roll]
  (let [rotation-y (q/rotation yaw (vec3 0 1 0))
        rotation-x (q/rotation pitch (vec3 1 0 0))
        rotation-z (q/rotation roll (vec3 0 0 1))]
    (q/* (q/* rotation-y rotation-x) rotation-z)))


(defn quaternion->euler
  "Convert quaternion to Euler angles"
  {:malli/schema [:=> [:cat q/quaternion]
                   [:map [:yaw :double] [:pitch :double] [:roll :double]]]}
  [quaternion]
  (let [matrix    (quaternion->matrix quaternion)
        x-axis    (col matrix 0)
        z-axis    (col matrix 2)
        yaw       (atan2 (z-axis 0) (z-axis 2))
        pitch     (atan2 (- ^double (z-axis 1)) (hypot (z-axis 0) (z-axis 2)))
        yaw-pitch (euler->quaternion yaw pitch 0.0)
        x-prime   (q/rotate-vector yaw-pitch (vec3 1 0 0))
        y-prime   (q/rotate-vector yaw-pitch (vec3 0 1 0))
        roll      (atan2 (dot y-prime x-axis) (dot x-prime x-axis))]
    {:yaw yaw :pitch pitch :roll roll}))


(defmulti get-forward-direction (fn [domain _physics-state] domain))
(m/=> get-forward-direction [:=> [:cat :keyword :map] q/fvec3])


(defmethod get-forward-direction ::slow
  [_domain physics-state]
  (let [orientation (physics/get-orientation :sfsim.physics/surface physics-state)]
    (q/rotate-vector orientation (vec3 1 0 0))))


(defmethod get-forward-direction ::fast
  [_domain physics-state]
  (physics/get-linear-speed :sfsim.physics/surface physics-state))


(defn horizon-system
  "Determine horizon-aligned camera matrix for given nose or speed vector and position"
  {:malli/schema [:=> [:cat q/fvec3 q/fvec3] fmat3]}
  [nose-or-speed position]
  (let [up       (normalize position)
        right    (unit-cross nose-or-speed up)
        backward (cross right up)]
    (cols->mat right up backward)))


(defn horizon-for-domain
  "Determine horizon-align4ed camera matrix for given camera domain and physics state"
  {:malli/schema [:=> [:cat :map :keyword] fmat3]}
  [physics-state domain]
  (let [position      (physics/get-position :sfsim.physics/surface physics-state)
        nose-or-speed (get-forward-direction domain physics-state)]
    (horizon-system nose-or-speed position)))


(defn camera->horizon
  "Quaternion for converting camera vectors to horizon vectors"
  {:malli/schema [:=> [:cat :map] q/quaternion]}
  [{::keys [yaw pitch roll]}]
  (euler->quaternion yaw pitch roll))


(defn get-camera-pose
  "Get camera pose in surface coordinates"
  {:malli/schema [:=> [:cat :map :map]
                   [:map [::position q/fvec3] [::orientation q/quaternion]]]}
  [camera-state physics-state]
  (let [position           (physics/get-position :sfsim.physics/surface physics-state)
        domain             (::domain camera-state)
        horizon            (matrix->quaternion (horizon-for-domain physics-state domain))
        object-direction   (q/* horizon (camera->horizon camera-state))
        camera-orientation (q/* object-direction (q/rotation (::pitch-offset camera-state) (vec3 1 0 0)))
        relative-position  (q/rotate-vector object-direction (mult (vec3 0 0 1) ^double (::distance camera-state)))]
    {::position (add position relative-position) ::orientation camera-orientation}))


(defn wrap-angles
  "Wrap around target and current angle in sync"
  {:malli/schema [:=> [:cat :map :keyword :keyword] :map]}
  [state target-key current-key]
  (let [target (target-key state)
        current (current-key state)
        difference (- ^double target ^double current)
        limit-target (limit-angle target)]
    (assoc state
           target-key limit-target
           current-key (- limit-target difference))))


(defn mix-values
  "Make current angle approach target angle"
  {:malli/schema [:=> [:cat :map :keyword :keyword :double] :map]}
  [state target-key current-key weight-current]
  (let [target (target-key state)
        current (current-key state)]
  (assoc state
         current-key (+ (* ^double current ^double weight-current) (* ^double target (- 1.0 ^double weight-current))))))


(defn update-camera-pose
  "Update the camera position according to user input"
  [camera-state ^double dt camera-input]
  (let [weight-previous (pow 0.25 dt)]
    (-> (if (:sfsim.input/reset camera-input)
          (assoc camera-state
                 ::target-yaw 0.0
                 ::target-pitch (to-radians -4.0)
                 ::target-roll 0.0
                 ::target-distance 100.0)
          camera-state)
        (wrap-angles ::target-yaw ::yaw)
        (wrap-angles ::target-pitch ::pitch)
        (wrap-angles ::target-roll ::roll)
        (update ::target-yaw + (* dt ^double (:sfsim.input/rotate-y camera-input)))
        (update ::target-pitch + (* dt ^double (:sfsim.input/rotate-x camera-input)))
        (update ::target-roll + (* dt ^double (:sfsim.input/rotate-z camera-input)))
        (update ::target-distance * (exp (* dt ^double (:sfsim.input/distance-change camera-input))))
        (mix-values ::target-yaw ::yaw weight-previous)
        (mix-values ::target-pitch ::pitch weight-previous)
        (mix-values ::target-roll ::roll weight-previous)
        (mix-values ::target-distance ::distance weight-previous))))


(defn horizons-angle
  "Determine angle between forward direction of horizon systems"
  {:malli/schema [:=> [:cat :map] :double]}
  [physics-state]
  (let [slow-horizon (horizon-for-domain physics-state ::slow)
        fast-horizon (horizon-for-domain physics-state ::fast)]
    (atan2 (dot (col slow-horizon 0) (col fast-horizon 2)) (dot (col slow-horizon 2) (col fast-horizon 2)))))


(defmulti set-mode (fn [state target _physics-state] [(::domain state) target]))
(m/=> set-mode [:=> [:cat :map :keyword :map] :map])


(defmethod set-mode :default
  [state target _physics-state]
  (assert (= target (::domain state)))
  state)


(defmethod set-mode [::slow ::fast]
  [state _target physics-state]
  (let [delta-angle (horizons-angle physics-state)]
    (-> state
        (update ::yaw - delta-angle)
        (update ::target-yaw - delta-angle)
        (assoc ::domain ::fast))))


(defmethod set-mode [::fast ::slow]
  [state _target physics-state]
  (let [delta-angle (horizons-angle physics-state)]
    (-> state
        (update ::yaw + delta-angle)
        (update ::target-yaw + delta-angle)
        (assoc ::domain ::slow))))


(defn camera-step
  "Perform camera updates"
  {:malli/schema [:=> [:cat :map :map :map :double] :map]}
  [state physics-state camera-input dt]
  (let [speed (mag (physics/get-linear-speed :sfsim.physics/surface physics-state))
        mode  (if (>= speed 500.0) ::fast ::slow)]
    (-> state
        (set-mode mode physics-state)
        (update-camera-pose dt camera-input))))


(set! *warn-on-reflection* false)
(set! *unchecked-math* false)
