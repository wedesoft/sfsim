;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de>
;; SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.physics
  "Physics related functions except for Jolt bindings"
  (:require
    [clojure.math :refer (PI cos sin tan atan2 hypot to-radians sqrt acos log1p sinh pow floor to-degrees)]
    [clojure.set :refer (union)]
    [fastmath.matrix :refer (mulv mulm inverse mat3x3)]
    [fastmath.vector :refer (vec3 mag normalize mult add sub cross dot div)]
    [malli.core :as m]
    [sfsim.quaternion :refer (fvec3) :as q]
    [sfsim.matrix :refer (matrix->quaternion get-translation rotation-matrix)]
    [sfsim.model :as model]
    [sfsim.util :refer (sqr clamp)]
    [sfsim.planet :as planet]
    [sfsim.jolt :as jolt]
    [sfsim.astro :as astro]
    [sfsim.atmosphere :as atmosphere]
    [sfsim.aerodynamics :as aerodynamics])
  (:import [fastmath.vector Vec3]))


(set! *unchecked-math* :warn-on-boxed)
(set! *warn-on-reflection* true)


(def add-schema (m/schema [:=> [:cat :some :some] :some]))
(def scale-schema (m/schema [:=> [:cat :some :double] :some]))


(def gravitational-constant 6.67430e-11)


(defn runge-kutta
  "Runge-Kutta integration method"
  {:malli/schema [:=> [:cat :some :double [:=> [:cat :some :double] :some] add-schema scale-schema] :some]}
  [y0 dt dy + *]
  (let [dt2 (/ ^double dt 2.0)
        k1  (dy y0                0.0)
        k2  (dy (+ y0 (* k1 dt2)) dt2)
        k3  (dy (+ y0 (* k2 dt2)) dt2)
        k4  (dy (+ y0 (* k3 dt)) dt)]
    (+ y0 (* (reduce + [k1 (* k2 2.0) (* k3 2.0) k4]) (/ ^double dt 6.0)))))


(defn matching-scheme
  "Use two custom speed changes to make semi-implicit Euler result match a ground truth after the integration step"
  {:malli/schema [:=> [:cat :map number? :map fn? fn?] [:tuple :any :any]]}
  [y0 dt y1 scale subtract]
  (if (zero? ^double dt)
    (let [delta-speed (subtract (::speed y1) (::speed y0))]
      [(scale delta-speed 0.5) (scale delta-speed 0.5)])
    (let [delta-speed0 (scale (subtract (subtract (::position y1) (::position y0)) (scale (::speed y0) dt)) (/ 1.0 ^double dt))
          delta-speed1 (subtract (subtract (::speed y1) (::speed y0)) delta-speed0)]
      [delta-speed0 delta-speed1])))


(defn gravitation
  "Determine gravitation from planetary object"
  {:malli/schema [:=> [:cat fvec3 number?]
                  [:=> [:cat fvec3 fvec3] fvec3]]}
  [^Vec3 center ^double mass]
  (fn [position _speed]
      (let [radial-vector (sub position center)
            radius        (mag radial-vector)
            direction     (normalize radial-vector)
            gravity       (/ (* mass ^double gravitational-constant) (sqr radius))]
        (mult direction (- gravity)))))


(defn state-change
  "State change from position and speed dependent acceleration"
  {:malli/schema [:=> [:cat [:=> [:cat fvec3 fvec3] fvec3]]
                  [:=> [:cat [:map [:sfsim.physics/position fvec3]
                                  [:sfsim.physics/speed fvec3]]
                         number?]
                   [:map [:sfsim.physics/position fvec3]
                         [:sfsim.physics/speed fvec3]]]]}
  [acceleration]
  (fn [{::keys [position speed]} _dt]
    {::position speed ::speed (acceleration position speed)}))


(defn state-add
  "Add two state hashmaps"
  {:malli/schema [:=> [:cat [:map-of :keyword fvec3] [:map-of :keyword fvec3]]
                  [:map-of :keyword fvec3]]}
  [state1 state2]
  (merge-with add state1 state2))


(defn state-scale
  "Scale a state hashmap"
  {:malli/schema [:=> [:cat [:map-of :keyword fvec3] number?]
                  [:map-of :keyword fvec3]]}
  [state scale]
  (into {} (for [[k v] state] [k (mult v scale)])))


(defn centrifugal-acceleration
  "Determine centrifugal acceleration in a rotating coordinate system"
  {:malli/schema [:=> [:cat fvec3 fvec3] fvec3]}
  [omega position]
  (sub (cross omega (cross omega position))))


(defn coriolis-acceleration
  "Determine coriolis acceleration for a moving particle in a rotating coordinate system"
  {:malli/schema [:=> [:cat fvec3 fvec3] fvec3]}
  [omega speed]
  (sub (mult (cross omega speed) 2.0)))


(defn make-physics-state
  "Create initial physics state"
  {:malli/schema [:=> [:cat :any] :map]}
  [body]
  {::body body
   ::start-julian-date astro/T0
   ::offset-seconds 0.0
   ::position (vec3 0 0 0)
   ::speed (vec3 0 0 0)
   ::domain ::surface
   ::display-acceleration (vec3 0 0 0)
   ::display-speed (vec3 0 0 0)
   ::throttle 0.0
   ::air-brake 0.0
   ::gear 1.0
   ::rcs-thrust (vec3 0 0 0)
   ::control-surfaces (vec3 0 0 0)
   ::brake 0.0
   ::vehicle nil
   ::shockwave-strength 0.0
   ::local-mesh {::coords nil ::mesh nil}})


; m = mass (100t) plus payload (25t), half mass on main gears, one-eighth mass on front wheels
; stiffness: k = m * v ^ 2 / stroke ^ 2 (kinetic energy conversion, use half the mass for m, v = 3 m/s, stroke is expected travel of spring (here divided by 1.5)
; damping: c = 2 * dampingratio * sqrt(k * m) (use half mass and dampingratio of 0.6)
; brake torque: m * a * r (use half mass, a = 1.5 m/s^2)
(def main-wheel-base {:sfsim.jolt/width 0.4064
                      :sfsim.jolt/radius (* 0.5 1.1303)
                      :sfsim.jolt/inertia 16.3690  ; Wheel weight 205 pounds, inertia of cylinder = 0.5 * mass * radius ^ 2
                      :sfsim.jolt/angular-damping 0.2
                      :sfsim.jolt/suspension-min-length (+ 0.8)
                      :sfsim.jolt/suspension-max-length (+ 0.8 0.8128)
                      :sfsim.jolt/stiffness 1915744.798
                      :sfsim.jolt/damping 415231.299
                      :sfsim.jolt/max-brake-torque 100000.0})

(def front-wheel-base {:sfsim.jolt/width 0.22352
                       :sfsim.jolt/radius (* 0.5 0.8128)
                       :sfsim.jolt/inertia 2.1839  ; Assuming same density as main wheel
                       :sfsim.jolt/angular-damping 0.2
                       :sfsim.jolt/suspension-min-length (+ 0.5)
                       :sfsim.jolt/suspension-max-length (+ 0.5 0.5419)
                       :sfsim.jolt/stiffness 1077473.882
                       :sfsim.jolt/damping 155702.159})


(defn initialize-wheels
  "Get wheel positions from model and set up wheel parameters"
  {:malli/schema [:=> [:cat :map :any] :map]}
  [state model]
  (let [gltf-to-aerodynamic  (rotation-matrix aerodynamics/gltf-to-aerodynamic)
        main-wheel-left-pos  (get-translation (mulm gltf-to-aerodynamic (model/get-node-transform model "Main Wheel Left")))
        main-wheel-right-pos (get-translation (mulm gltf-to-aerodynamic (model/get-node-transform model "Main Wheel Right")))
        front-wheel-pos      (get-translation (mulm gltf-to-aerodynamic (model/get-node-transform model "Wheel Front")))
        main-wheel-left      (assoc main-wheel-base
                                    :sfsim.jolt/position
                                    (sub main-wheel-left-pos
                                         (vec3 0 0 (- ^double (:sfsim.jolt/suspension-max-length main-wheel-base) 0.8))))
        main-wheel-right     (assoc main-wheel-base
                                    :sfsim.jolt/position
                                    (sub main-wheel-right-pos
                                         (vec3 0 0 (- ^double (:sfsim.jolt/suspension-max-length main-wheel-base) 0.8))))
        front-wheel          (assoc front-wheel-base
                                    :sfsim.jolt/position
                                    (sub front-wheel-pos
                                         (vec3 0 0 (- ^double (:sfsim.jolt/suspension-max-length front-wheel-base) 0.5))))]
    (assoc state ::wheels [main-wheel-left main-wheel-right front-wheel])))


(defn rcs-set
  "Get list of names for RCS thruster triplet given a location string"
  {:malli/schema [:=> [:cat :string] [:vector :string]]}
  [location]
  [(str "RCS " location "1") (str "RCS " location "2") (str "RCS " location "3")])


(defn rcs-sets
  "Get set with names for RCS thruster triplets given a list of location strings"
  {:malli/schema [:=> [:cat [:* :string]] [:set :string]]}
  [& locations]
  (set (mapcat rcs-set locations)))


(defn all-rcs
  "Get list of all thruster names"
  {:malli/schema [:=> [:cat] [:set :string]]}
  []
  (into #{"Plume"} (mapcat rcs-set ["FF" "FU" "L" "LA" "LD" "LU" "R" "RA" "RD" "RU" "LF" "RF" "LFD" "RFD"])))


(defn initialize-thrusters
  "Get thruster transforms from model"
  {:malli/schema [:=> [:cat :map :any] :map]}
  [state model]
  (let [gltf-to-aerodynamic (rotation-matrix aerodynamics/gltf-to-aerodynamic)]
    (assoc state ::thrusters
           (into {}
                 (remove nil?
                         (map (fn [rcs-name] (some->> (model/get-node-transform model rcs-name)
                                                      (mulm gltf-to-aerodynamic)
                                                      (vector rcs-name)))
                              (all-rcs)))))))


(defn get-julian-date-ut
  "Get universal time Julian date"
  {:malli/schema [:=> [:cat :map] number?]}
  [state]
  (+ ^double (::start-julian-date state) (/ ^double (::offset-seconds state) 86400.0)))


(defn set-julian-date-ut
  "Set universal time Julian date"
  {:malli/schema [:=> [:cat :map number?] :map]}
  [state jd-ut]
  (-> state
      (assoc ::start-julian-date jd-ut)
      (assoc ::offset-seconds 0.0)))


(defn set-control-inputs
  "Apply inputs to space craft"
  {:malli/schema [:=> [:cat :map :map number?] :map]}
  [state inputs ^double dt]
  (-> state
      (assoc ::throttle (:sfsim.input/throttle inputs))
      (update ::air-brake (fn [^double x] (clamp (+ x (* (if (:sfsim.input/air-brake inputs) 2.0 -2.0) dt)) 0.0 1.0)))
      (update ::gear (fn [^double x] (clamp (+ x (* (if (:sfsim.input/gear-down inputs) 0.25 -0.25) dt)) 0.0 1.0)))
      (assoc ::rcs-thrust (mult (vec3 (:sfsim.input/rcs-roll inputs) (:sfsim.input/rcs-pitch inputs) (:sfsim.input/rcs-yaw inputs))
                                -1000000.0))
      (assoc ::control-surfaces (mult (vec3 (:sfsim.input/aileron inputs) (:sfsim.input/elevator inputs) (:sfsim.input/rudder inputs))
                                      (to-radians 20.0)))
      (assoc ::brake (if (:sfsim.input/brake inputs) 1.0 (if (:sfsim.input/parking-brake inputs) 0.1 0.0)))))


(defmulti set-pose
  "Set position and orientation of space craft"
  (fn [_state domain _position _orientation] domain))
(m/=> set-pose [:=> [:cat :map :keyword fvec3 q/quaternion] :map])


(defmethod set-pose ::surface
  [state _domain position orientation]
  (jolt/set-translation (::body state) position)  ; Jolt handles position information to detect collisions with surface
  (jolt/set-orientation (::body state) orientation)  ; Jolt handles orientation information
  (-> state
      (assoc ::domain ::surface)
      (assoc ::position (vec3 0 0 0))))  ; Position offset is zero


(defmethod set-pose ::orbit
  [state _domain position orientation]
  (jolt/set-translation (::body state) (vec3 0 0 0))  ; Jolt only handles position changes
  (jolt/set-orientation (::body state) orientation)  ; Jolt handles orientation information
  (-> state
      (assoc ::domain ::orbit)
      (assoc ::position position)))  ; Store double precision position


(defmulti get-position
  "Get position of space craft"
  (fn [domain state] [(::domain state) domain]))
(m/=> get-position [:=> [:cat :keyword :map] fvec3])


(defmethod get-position [::surface ::surface]
  [_domain state]
  (jolt/get-translation (::body state)))


(defmethod get-position [::surface ::orbit]
  [_domain state]
  (let [jd-ut         (get-julian-date-ut state)
        earth-to-icrs (astro/earth-to-icrs jd-ut)]
    (mulv earth-to-icrs (jolt/get-translation (::body state)))))


(defmethod get-position [::orbit ::surface]
  [_domain state]
  (let [jd-ut         (get-julian-date-ut state)
        icrs-to-earth (inverse (astro/earth-to-icrs jd-ut))]
    (mulv icrs-to-earth (::position state))))


(defmethod get-position [::orbit ::orbit]
  [_domain state]
  (::position state))


(defmulti get-orientation
  "Get orientation of space craft"
  (fn [domain state] [(::domain state) domain]))
(m/=> get-orientation [:=> [:cat :keyword :map] q/quaternion])


(defmethod get-orientation [::surface ::surface]
  [_domain state]
  (jolt/get-orientation (::body state)))


(defmethod get-orientation [::surface ::orbit]
  [_domain state]
  (let [jd-ut             (get-julian-date-ut state)
        earth-to-icrs     (astro/earth-to-icrs jd-ut)
        earth-orientation (matrix->quaternion earth-to-icrs)]
    (q/* earth-orientation (jolt/get-orientation (::body state)))))


(defmethod get-orientation [::orbit ::surface]
  [_domain state]
  (let [jd-ut            (get-julian-date-ut state)
        icrs-to-earth    (inverse (astro/earth-to-icrs jd-ut))
        icrs-orientation (matrix->quaternion icrs-to-earth)]
    (q/* icrs-orientation (jolt/get-orientation (::body state)))))


(defmethod get-orientation [::orbit ::orbit]
  [_domain state]
  (jolt/get-orientation (::body state)))


(defn geographic->vector
  "Convert geographic coordinates to unit vector"
  {:malli/schema [:=> [:cat number? number?] fvec3]}
  [longitude latitude]
  (vec3 (* (cos longitude) (cos latitude)) (* (sin longitude) (cos latitude)) (sin latitude)))


(defn set-geographic
  "Set position by specifying longitude, latitude, and height"
  {:malli/schema [:=> [:cat :map [:=> [:cat fvec3] number?] :map
                       number? number? number? number? number?] :map]}
  [state surface planet elevation longitude latitude height heading]
  (let [point       (geographic->vector longitude latitude)
        radius      (:sfsim.planet/radius planet)
        max-terrain (:sfsim.planet/max-height planet)
        terrain     (if (>= ^double height (+ ^double max-terrain ^double elevation))
                      ^double radius
                      (+ ^double (surface point) ^double elevation))]
    (set-pose state ::surface (mult point (max terrain (+ ^double radius ^double height)))
              (reduce q/* [(q/rotation longitude (vec3 0 0 1))
                           (q/rotation (+ ^double latitude (to-radians 90.0)) (vec3 0 -1 0))
                           (q/rotation heading (vec3 0 0 1))]))))


(defn get-geographic
  "Get longitude, latitude, heading, and height of spacecraft."
  {:malli/schema [:=> [:cat :map :map] :map]}
  [state planet]
  (let [^Vec3 position (get-position ::surface state)
        x              (.x position)
        y              (.y position)
        z              (.z position)
        longitude      (atan2 y x)
        latitude       (atan2 z (hypot x y))
        sin-lon        (sin longitude)
        cos-lon        (cos longitude)
        sin-lat        (sin latitude)
        north          (vec3 (* (- sin-lat) cos-lon)
                             (* (- sin-lat) sin-lon)
                             (cos latitude))
        east           (vec3 (- sin-lon) cos-lon 0.0)
        orientation    (get-orientation ::surface state)
        forward        (q/rotate-vector orientation (vec3 1 0 0))]
    {:longitude longitude
     :latitude  latitude
     :height    (- (mag position) ^double (:sfsim.planet/radius planet))
     :heading   (mod (atan2 (dot forward east) (dot forward north))
                     (* 2.0 PI))}))


(defn get-height
  "Get height of space craft"
  {:malli/schema [:=> [:cat :map :map] number?]}
  [state planet]
  (let [position  (get-position ::surface state)]
    (- (mag position) ^double (:sfsim.planet/radius planet))))


(defmulti set-speed
  "Set speed vector of space craft"
  (fn [_state domain _linear-velocity _angular-velocity] domain))
(m/=> set-speed [:=> [:cat :map :keyword fvec3 fvec3] :map])


(defmethod set-speed ::surface
  [state _domain linear-velocity angular-velocity]
  (jolt/set-linear-velocity (::body state) linear-velocity)
  (jolt/set-angular-velocity (::body state) angular-velocity)
  (assoc state ::speed (vec3 0 0 0)))


(defmethod set-speed ::orbit
  [state _domain linear-velocity angular-velocity]
  (jolt/set-linear-velocity (::body state) (vec3 0 0 0))
  (jolt/set-angular-velocity (::body state) angular-velocity)
  (assoc state ::speed linear-velocity))


(defmulti get-linear-speed
  "Get speed vector of space craft"
  (fn [domain state] [(::domain state) domain]))
(m/=> get-linear-speed [:=> [:cat :keyword :map] fvec3])


(defmethod get-linear-speed [::surface ::surface]
  [_domain state]
  (jolt/get-linear-velocity (::body state)))


(defmethod get-linear-speed [::surface ::orbit]
  [_domain state]
  (let [jd-ut                  (get-julian-date-ut state)
        position               (jolt/get-translation (::body state))
        linear-velocity        (jolt/get-linear-velocity (::body state))
        earth-to-icrs          (astro/earth-to-icrs jd-ut)
        earth-angular-velocity (vec3 0 0 astro/earth-rotation-speed)
        earth-local-speed      (cross earth-angular-velocity position)]
    (mulv earth-to-icrs (add linear-velocity earth-local-speed))))


(defn orbit-velocity->surface-velocity
  {:malli/schema [:=> [:cat :map fvec3] fvec3]}
  [state velocity]
  (let [jd-ut                  (get-julian-date-ut state)
        icrs-to-earth          (inverse (astro/earth-to-icrs jd-ut))
        linear-velocity        (mulv icrs-to-earth velocity)
        earth-angular-velocity (vec3 0 0 astro/earth-rotation-speed)
        earth-local-speed      (cross earth-angular-velocity (get-position ::surface state))]
    (sub linear-velocity earth-local-speed)))


(defmethod get-linear-speed [::orbit ::surface]
  [_domain state]
  (let [jd-ut                  (get-julian-date-ut state)
        icrs-to-earth          (inverse (astro/earth-to-icrs jd-ut))
        linear-velocity        (mulv icrs-to-earth (::speed state))
        earth-angular-velocity (vec3 0 0 astro/earth-rotation-speed)
        earth-local-speed      (cross earth-angular-velocity (get-position ::surface state))]
    (sub linear-velocity earth-local-speed)))


(defmethod get-linear-speed [::orbit ::orbit]
  [_domain state]
  (::speed state))


(defmulti get-angular-speed
  "Get angular velocity vector of space craft"
  (fn [domain state] [(::domain state) domain]))
(m/=> get-angular-speed [:=> [:cat :keyword :map] fvec3])


(defmethod get-angular-speed [::surface ::surface]
  [_domain state]
  (jolt/get-angular-velocity (::body state)))


(defmethod get-angular-speed [::surface ::orbit]
  [_domain state]
  (let [jd-ut                  (get-julian-date-ut state)
        angular-velocity       (jolt/get-angular-velocity (::body state))
        earth-angular-velocity (vec3 0 0 astro/earth-rotation-speed)
        earth-to-icrs          (astro/earth-to-icrs jd-ut)]
    (mulv earth-to-icrs (add angular-velocity earth-angular-velocity))))


(defmethod get-angular-speed [::orbit ::surface]
  [_domain state]
  (let [jd-ut                  (get-julian-date-ut state)
        icrs-to-earth          (inverse (astro/earth-to-icrs jd-ut))
        angular-velocity       (mulv icrs-to-earth (jolt/get-angular-velocity (::body state)))
        earth-angular-velocity (vec3 0 0 astro/earth-rotation-speed)]
    (sub angular-velocity earth-angular-velocity)))


(defmethod get-angular-speed [::orbit ::orbit]
  [_domain state]
  (jolt/get-angular-velocity (::body state)))


(defmulti set-domain
  "Switch reference system of space craft"
  (fn [state target] [(::domain state) target]))
(m/=> set-domain [:=> [:cat :map :keyword] :map])


(defmethod set-domain :default
  [state target]
  (assert (= target (::domain state)))
  state)


(defmethod set-domain [::surface ::orbit]
  [state _target]
  (let [position      (get-position ::orbit state)
        orientation   (get-orientation ::orbit state)
        linear-speed  (get-linear-speed ::orbit state)
        angular-speed (get-angular-speed ::orbit state)]
    (-> state
        (set-pose ::orbit position orientation)
        (set-speed ::orbit linear-speed angular-speed))))


(defmethod set-domain [::orbit ::surface]
  [state _target]
  (let [position         (get-position ::surface state)
        orientation      (get-orientation ::surface state)
        linear-velocity  (get-linear-speed ::surface state)
        angular-velocity (get-angular-speed ::surface state)]
    (-> state
        (set-pose ::surface position orientation)
        (set-speed ::surface linear-velocity angular-velocity))))


(defn update-domain
  "Switch domain of space craft depending on height"
  {:malli/schema [:=> [:cat :map :map] :map]}
  [state {:sfsim.planet/keys [radius space-boundary]}]
  (let [height (- (mag (get-position ::surface state)) ^double radius)]
    (set-domain state (if (>= height ^double space-boundary) ::orbit ::surface))))


(defn get-display-speed
  "Get absolute speed in current domain"
  {:malli/schema [:=> [:cat :map] number?]}
  [state]
  (mag (::display-speed state)))


(defn get-display-vertical-speed
  "Get vertical speed in current domain"
  {:malli/schema [:=> [:cat :map] number?]}
  [state]
  (let [domain   (::domain state)
        position (get-position domain state)
        speed    (::display-speed state)]
    (dot speed (normalize position))))


(defmulti get-display-surface-speed
  "Get surface speed"
  (fn [state] (::domain state)))
(m/=> get-display-surface-speed [:=> [:cat :map] fvec3])


(defmethod get-display-surface-speed ::surface
  [state]
  (::display-speed state))


(defmethod get-display-surface-speed ::orbit
  [state]
  (orbit-velocity->surface-velocity state (::display-speed state)))


(defn get-display-angle-of-attack
  "Get angle of attack if moving relative to Earth"
  {:malli/schema [:=> [:cat :map] number?]}
  [state]
  (let [body-speed (aerodynamics/linear-speed-in-body-system
                     (get-orientation ::surface state)
                     (get-display-surface-speed state))]
    (if (>= ^double (:sfsim.aerodynamics/speed body-speed) 1.0)
      (to-degrees (:sfsim.aerodynamics/alpha body-speed))
      0.0)))



(defn get-display-dynamic-pressure
  "Get dynamic pressure"
  {:malli/schema [:=> [:cat :map :map] number?]}
  [state planet]
  (let [height  (get-height state planet)
        density (atmosphere/density-at-height height)
        speed   (mag (get-display-surface-speed state))]
    (aerodynamics/dynamic-pressure density speed)))


(defn get-display-acceleration
  "Get acceleration of spacecraft"
  {:malli/schema [:=> [:cat :map] fvec3]}
  [state]
  (::display-acceleration state))


(defmulti update-state
  "Perform simulation step"
  (fn [state _dt _acceleration] (::domain state)))
(m/=> update-state [:=> [:cat :map number? [:=> [:cat fvec3 fvec3] fvec3]] :map])


(defmethod update-state ::surface
  [state dt gravitation]
  (let [body         (::body state)
        mass         (jolt/get-mass body)
        position     (jolt/get-translation body)
        speed        (jolt/get-linear-velocity body)
        initial      {::position position ::speed speed}
        omega        (vec3 0 0 astro/earth-rotation-speed)
        acceleration (fn [position speed] (reduce add [(gravitation position speed)
                                                       (centrifugal-acceleration omega position)
                                                       (coriolis-acceleration omega speed)]))
        final        (runge-kutta initial dt (state-change acceleration) state-add state-scale)
        [dv1 dv2]    (matching-scheme initial dt final mult sub)]
    (jolt/set-gravity (vec3 0 0 0))
    (jolt/add-impulse body (mult dv1 mass))
    (jolt/update-system dt 1)
    (let [display-speed (jolt/get-linear-velocity body)]
      (jolt/add-impulse body (mult dv2 mass))
      (-> state
          (update ::offset-seconds + dt)
          (cond-> (pos? ^double dt)
                  (assoc ::display-acceleration (sub (div (sub (jolt/get-linear-velocity body) speed) dt)
                                                     (acceleration (mult (add position (jolt/get-translation body)) 0.5) speed))))
          (assoc ::display-speed display-speed)))))


(defmethod update-state ::orbit
  [state dt gravitation]
  (let [body      (::body state)
        mass      (jolt/get-mass body)
        position  (::position state)
        speed     (::speed state)
        initial   {::position position ::speed speed}
        final     (runge-kutta initial dt (state-change gravitation) state-add state-scale)
        [dv1 dv2] (matching-scheme initial dt final mult sub)]
    (jolt/set-gravity (vec3 0 0 0))
    (jolt/add-impulse body (mult dv1 mass))
    (jolt/update-system dt 1)
    (jolt/add-impulse body (mult dv2 mass))
    (let [delta-position (add (mult speed dt) (jolt/get-translation body))
          delta-speed    (jolt/get-linear-velocity body)]
      (jolt/set-translation body (vec3 0 0 0))
      (jolt/set-linear-velocity body (vec3 0 0 0))
      (let [position               (add position delta-position)
            speed                  (add speed delta-speed)]
        (-> state
            (update ::offset-seconds + dt)
            (assoc ::position position)
            (assoc ::speed speed)
            (cond-> (pos? ^double dt)
                    (assoc ::display-acceleration (sub (div delta-speed dt)
                                                       (gravitation (sub position (mult delta-position 0.5)) speed))))
            (assoc ::display-speed speed))))))


(defmulti add-force
  "Add force affecting space craft"
  (fn [domain state _force_] [domain (::domain state)]))
(m/=> add-force [:=> [:cat :keyword :map fvec3] :any])


(defmethod add-force [::surface ::surface]
  [_domain state force_]
  (jolt/add-force (::body state) force_))


(defmethod add-force [::orbit ::surface]
  [_domain state force_]
  (let [jd-ut         (get-julian-date-ut state)
        icrs-to-earth (inverse (astro/earth-to-icrs jd-ut))]
    (jolt/add-force (::body state) (mulv icrs-to-earth force_))))


(defmethod add-force [::surface ::orbit]
  [_domain state force_]
  (let [jd-ut         (get-julian-date-ut state)
        earth-to-icrs (astro/earth-to-icrs jd-ut)]
    (jolt/add-force (::body state) (mulv earth-to-icrs force_))))


(defmethod add-force [::orbit ::orbit]
  [_domain state force_]
  (jolt/add-force (::body state) force_))


(defmulti add-torque
  "Add torque affecting space craft"
  (fn [domain state _torque_] [domain (::domain state)]))
(m/=> add-torque [:=> [:cat :keyword :map fvec3] :any])


(defmethod add-torque [::surface ::surface]
  [_domain state torque_]
  (jolt/add-torque (::body state) torque_))


(defmethod add-torque [::orbit ::surface]
  [_domain state torque_]
  (let [jd-ut         (get-julian-date-ut state)
        icrs-to-earth (inverse (astro/earth-to-icrs jd-ut))]
    (jolt/add-torque (::body state) (mulv icrs-to-earth torque_))))


(defmethod add-torque [::surface ::orbit]
  [_domain state torque_]
  (let [jd-ut         (get-julian-date-ut state)
        earth-to-icrs (astro/earth-to-icrs jd-ut)]
    (jolt/add-torque (::body state) (mulv earth-to-icrs torque_))))


(defmethod add-torque [::orbit ::orbit]
  [_domain state torque_]
  (jolt/add-torque (::body state) torque_))


(defn active-rcs
  "Return set of names of active RCS thruster triplets"
  {:malli/schema [:=> [:cat :map] [:set :string]]}
  [state]
  (-> #{}
      (union (when (not (zero? ^double (::throttle state))) #{"Plume"}))
      (union (when (neg? ^double ((::rcs-thrust state) 0)) (rcs-sets "RD" "LU")))
      (union (when (pos? ^double ((::rcs-thrust state) 0)) (rcs-sets "LD" "RU")))
      (union (when (neg? ^double ((::rcs-thrust state) 1)) (rcs-sets "LD" "RD" "FU")))
      (union (when (pos? ^double ((::rcs-thrust state) 1)) (rcs-sets "LU" "RU" "LFD" "RFD")))
      (union (when (neg? ^double ((::rcs-thrust state) 2)) (rcs-sets "L" "RF")))
      (union (when (pos? ^double ((::rcs-thrust state) 2)) (rcs-sets "R" "LF")))))


(defn set-thruster-forces
  "Set forces and torques of main thruster and RCS thrusters"
  {:malli/schema [:=> [:cat :map number?] :map]}
  [state thrust]
  (let [orientation (get-orientation ::orbit state)
        throttle    (::throttle state)
        rcs-thrust  (::rcs-thrust state)]
    (add-force ::orbit state (q/rotate-vector orientation (vec3 (* ^double throttle ^double thrust) 0 0)))
    (add-torque ::orbit state (q/rotate-vector orientation rcs-thrust))
    state))


(defn set-aerodynamic-forces
  "Set forces and torques caused by aerodynamics"
  {:malli/schema [:=> [:cat :map :map] :map]}
  [state planet]
  (let [radius           (:sfsim.planet/radius planet)
        height           (- (mag (get-position ::surface state)) ^double radius)
        orientation      (get-orientation ::surface state)
        linear-velocity  (get-linear-speed ::surface state)
        angular-velocity (get-angular-speed ::surface state)
        loads  (aerodynamics/aerodynamic-loads height orientation linear-velocity angular-velocity
                                               (::control-surfaces state) (::gear state) (::air-brake state))]
    (add-force ::surface state (:sfsim.aerodynamics/forces loads))
    (add-torque ::surface state (:sfsim.aerodynamics/moments loads))
    (assoc state ::shockwave-strength (:sfsim.aerodynamics/shockwave-strength loads))))


(defn create-vehicle-constraint
  "Create vehicle constraint if it does not exist"
  {:malli/schema [:=> [:cat :map [:vector :any]] :map]}
  [state wheels]
  (if (not (::vehicle state))
    (let [body     (::body state)
          position (get-position ::surface state)
          world-up (normalize position)]
      (assoc state ::vehicle (jolt/create-and-add-vehicle-constraint body world-up (vec3 0 0 -1) (vec3 1 0 0) wheels)))
    state))


(defn destroy-vehicle-constraint
  "Destroy vehicle constraint if it exists"
  {:malli/schema [:=> [:cat :map] :map]}
  [state]
  (if-let [vehicle (::vehicle state)]
          (do
            (jolt/remove-and-destroy-constraint vehicle)
            (assoc state ::vehicle nil))
          state))


(defn update-gear-status
  "Create or destroy vehicle constraint depending on whether gear is down or not"
  {:malli/schema [:=> [:cat :map] :map]}
  [state]
  (let [wheels (::wheels state)
        gear   (::gear state)]
    (if (= gear 1.0)
      (create-vehicle-constraint state wheels)
      (destroy-vehicle-constraint state))))


(defn update-brakes
  "Update vehicle constraint with brake settings"
  {:malli/schema [:=> [:cat :map] :map]}
  [state]
  (when-let [vehicle (::vehicle state)]
            (jolt/set-brake-input vehicle (::brake state)))
  state)


(defn set-wheel-angles
  "Set wheel rotation angles in radians"
  {:malli/schema [:=> [:cat :map [:vector number?]] :any]}
  [state wheel-angles]
  (when-let [vehicle (::vehicle state)]
    (jolt/set-wheel-rotation-angle vehicle 0 (nth wheel-angles 0))
    (jolt/set-wheel-rotation-angle vehicle 1 (nth wheel-angles 1))
    (jolt/set-wheel-rotation-angle vehicle 2 (nth wheel-angles 2))))


(defn get-wheel-angles
  "Get wheel rotation angles in radians"
  {:malli/schema [:=> [:cat :map] [:vector number?]]}
  [state]
  (if-let [vehicle (::vehicle state)]
          [(jolt/get-wheel-rotation-angle vehicle 0)
           (jolt/get-wheel-rotation-angle vehicle 1)
           (jolt/get-wheel-rotation-angle vehicle 2)]
          [0.0 0.0 0.0]))


(defn set-suspension
  "Set suspension lengths in meters"
  {:malli/schema [:=> [:cat :map [:vector number?]] :any]}
  [state suspension]
  (when-let [vehicle (::vehicle state)]
    (jolt/set-suspension-length vehicle 0 (nth suspension 0))
    (jolt/set-suspension-length vehicle 1 (nth suspension 1))
    (jolt/set-suspension-length vehicle 2 (nth suspension 2))))


(defn get-suspension
  "Get suspension lengths in meters"
  {:malli/schema [:=> [:cat :map] [:vector number?]]}
  [state]
  (if-let [vehicle (::vehicle state)]
          [(jolt/get-suspension-length vehicle 0)
           (jolt/get-suspension-length vehicle 1)
           (jolt/get-suspension-length vehicle 2)]
          [(+ 0.8 0.8128) (+ 0.8 0.8128) (+ 0.5 0.5419)]))


(defn save-state
  "Convert most of physics state to a serializable representation"
  {:malli/schema [:=> [:cat :map] :map]}
  [state]
  (let [domain (::domain state)]
    {::start-julian-date (::start-julian-date state)
     ::offset-seconds (::offset-seconds state)
     ::domain domain
     ::position (get-position domain state)
     ::orientation (get-orientation domain state)
     ::throttle (::throttle state)
     ::gear (::gear state)
     ::wheel-angles (get-wheel-angles state)
     ::suspension (get-suspension state)
     ::rcs-thrust (::rcs-thrust state)}))


(defn simulation-step
  "Method with all physics updates"
  {:malli/schema [:=> [:cat :map :map number? :map :any number?] :map]}
  [state controls dt planet-config split-orientations thrust]
  (-> state
      (update-domain planet-config)
      (set-control-inputs controls dt)
      (update-gear-status)
      (update-brakes)
      (update ::local-mesh planet/update-local-mesh split-orientations (get-position ::surface state))
      (set-thruster-forces thrust)
      (set-aerodynamic-forces planet-config)
      (update-state dt (gravitation (vec3 0 0 0) (:sfsim.planet/mass planet-config)))))


(defn gravitational-parameter
  "Get gravitational parameter of planet"
  {:malli/schema [:=> [:cat :map] number?]}
  ^double [planet]
  (* ^double (:sfsim.planet/mass planet) ^double gravitational-constant))


(defn orbital-velocity
  "Get velocity required for a circular orbit"
  {:malli/schema [:=> [:cat :map number?] number?]}
  ^double [planet ^double radius]
  (sqrt (/ (gravitational-parameter planet) radius)))


(defn specific-mechanical-energy
  "Get specific mechanical energy of orbiting object"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [speed (mag (get-linear-speed ::orbit state))]
    (- (* 0.5 speed speed)
       (/ (gravitational-parameter planet) (mag (get-position ::orbit state))))))


(defn specific-angular-momentum
  "Get specific angular momentum of orbiting object"
  {:malli/schema [:=> [:cat :map] fvec3]}
  ^Vec3 [state]
  (let [position (get-position ::orbit state)
        speed    (get-linear-speed ::orbit state)]
    (cross position speed)))


(defn semi-major-axis
  "Get semi-major axis of orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [mu      (gravitational-parameter planet)
        epsilon (specific-mechanical-energy planet state)]
    (- (/ mu (* 2.0 epsilon)))))


(defn semi-minor-axis
  "Get semi-minor axis of orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [epsilon (specific-mechanical-energy planet state)
        h       (specific-angular-momentum state)]
    (/ (mag h) (sqrt (abs (* 2.0 epsilon))))))


(defn eccentricity-vector
  "Get eccentricity vector of orbit"
  {:malli/schema [:=> [:cat :map :map] fvec3]}
  ^Vec3 [planet state]
  (let [position (get-position ::orbit state)
        speed    (get-linear-speed ::orbit state)
        mu       (gravitational-parameter planet)
        h        (cross position speed)]
    (sub (div (cross speed h) mu) (normalize position))))


(defn eccentricity
  "Get eccentricity of orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (mag (eccentricity-vector planet state)))


(defn periapsis
  "Get periapsis (lowest radius) of orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [mu (gravitational-parameter planet)
        h  (specific-angular-momentum state)
        e  (eccentricity planet state)]
    (/ (dot h h) (* mu (+ 1.0 e)))))


(defn apoapsis
  "Get apoapsis (highest radius) of orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [a (semi-major-axis planet state)
        e (eccentricity planet state)]
    (* a (+ 1.0 e))))


(defn true-anomaly
  "Get angle between periapsis and current position"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [mu     (gravitational-parameter planet)
        e      (eccentricity planet state)
        h      (specific-angular-momentum state)
        r      (get-position ::orbit state)
        v      (get-linear-speed ::orbit state)
        sign   (if (>= (dot v r) 0.0) 1.0 -1.0)
        cos-nu (* (/ 1.0 e) (- (/ (dot h h) (* mu (mag r))) 1.0))]
    (* sign (acos (clamp cos-nu -1.0 1.0)))))


(defn eccentric-anomaly
  "Get angle between periapsis and current position for elliptical orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [f (true-anomaly planet state)
        e (eccentricity planet state)]
    (atan2 (* (sqrt (- 1.0 (* e e))) (sin f)) (+ e (cos f)))))


(defn atanh
  "atanh(x) = 0.5 * log(1 + (2x / 1-x)"
  {:malli/schema [:=> [:cat number?] number?]}
  ^double [^double x]
  (* 0.5 (log1p (* 2.0 (/ x (- 1.0 x))))))


(defn hyperbolic-anomaly
  "Get angle between periapsis and current position for hyperbolic orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [f (true-anomaly planet state)
        e (eccentricity planet state)]
    (* 2.0 (atanh (* (sqrt (/ (- e 1.0) (+ e 1.0))) (tan (/ f 2.0)))))))


(defn mean-motion
  "Get mean motion of orbit in radians per second"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [mu     (gravitational-parameter planet)
        a      (abs (semi-major-axis planet state))]
    (sqrt (/ mu (* a a a)))))


(defn orbital-period
  "Get time to complete one orbit in seconds"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (/ (* 2.0 PI) (mean-motion planet state)))


(defn mean-anomaly
  "Get mean anomaly of orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [e (eccentricity planet state)]
    (if (<= e 1.0)
      (let [E (eccentric-anomaly planet state)]
        (- E (* e (sin E))))
      (let [H (hyperbolic-anomaly planet state)]
        (- (* e (sinh H)) H)))))


(defn time-since-periapsis
  "Get time since periapsis"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [M (mean-anomaly planet state)
        n (mean-motion planet state)]
    (/ M n)))


(defn time-since-apoapsis
  "Get time since apoapsis"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [t (time-since-periapsis planet state)
        T (orbital-period planet state)]
    (if (>= t 0.0)
      (- t (* 0.5 T)),
      (+ (* 0.5 T) t))))


(defn inclination
  "Get inclination of orbit"
  {:malli/schema [:=> [:cat :map] number?]}
  ^double [state]
  (let [momentum (specific-angular-momentum state)]
    (- (/ PI 2) (atan2 (.z ^Vec3 momentum) (hypot (.x ^Vec3 momentum) (.y ^Vec3 momentum))))))


(defn ascending-node
  "Compute vector pointing to ascending node"
  {:malli/schema [:=> [:cat :map] fvec3]}
  ^Vec3 [state]
  (let [pole (vec3 0 0 1)
        h    (specific-angular-momentum state)]
    (cross pole h)))


(defn longitude-ascending-node
  "Get longitude of ascending node of orbit"
  {:malli/schema [:=> [:cat :map] number?]}
  ^double [state]
  (let [ascending-node   (ascending-node state)
        signed-longitude (atan2 (.y ascending-node) (.x ascending-node))]
    (if (neg? signed-longitude)
      (+ signed-longitude (* 2.0 PI))
      signed-longitude)))


(defn argument-of-periapsis
  "Get argument of periapsis of orbit"
  {:malli/schema [:=> [:cat :map :map] number?]}
  ^double [planet state]
  (let [h   (specific-angular-momentum state)
        n   (ascending-node state)
        e   (eccentricity-vector planet state)
        ux  n
        uy  (cross h n)
        ex  (* (dot e ux) (mag uy))
        ey  (* (dot e uy) (mag ux))
        arg (atan2 ey ex)]
    (if (neg? arg)
      (+ arg (* 2.0 PI))
      arg)))


(defn orbital-parameters
  "Get hash-map of orbital parameters"
  {:malli/schema [:=> [:cat :map :map] :map]}
  [planet state]
  (let [radius   (:sfsim.planet/radius planet)
        position (get-position ::orbit state)
        height   (- (mag position) ^double radius)
        velocity (mag (get-linear-speed ::orbit state))]
    {::periapsis-altitude (- (periapsis planet state) ^double radius)
     ::apoapsis-altitude (- (apoapsis planet state) ^double radius)
     ::semi-major-axis (semi-major-axis planet state)
     ::semi-minor-axis (semi-minor-axis planet state)
     ::radius radius
     ::altitude height
     ::eccentricity (eccentricity planet state)
     ::orbital-period (orbital-period planet state)
     ::time-since-periapsis (time-since-periapsis planet state)
     ::time-since-apoapsis (time-since-apoapsis planet state)
     ::velocity velocity
     ::inclination (inclination state)
     ::longitude-ascending-node (longitude-ascending-node state)
     ::argument-of-periapsis (argument-of-periapsis planet state)
     ::true-anomaly (true-anomaly planet state)}))


(defn orbit-orientation
  "Get orientation of orbit relative to space craft (x: radial, y: along-track, z: cross-track)"
  {:malli/schema [:=> [:cat :map] q/quaternion]}
  [state]
  (let [position     (get-position ::orbit state)
        orientation  (get-orientation ::orbit state)
        h            (specific-angular-momentum state)
        radial       (normalize position)
        cross-track  (normalize h)
        along-track  (cross cross-track radial)
        uvw          (mat3x3 (radial 0) (along-track 0) (cross-track 0)
                             (radial 1) (along-track 1) (cross-track 1)
                             (radial 2) (along-track 2) (cross-track 2))]
    (q/* (q/inverse (matrix->quaternion uvw)) (q/* orientation (q/inverse (q/->Quaternion -0.5 0.5 0.5 -0.5))))))


(defn rotation-rates
  "Get roll, pitch, yaw rates in body system"
  {:malli/schema [:=> [:cat :map] :map]}
  [state]
  (let [orientation           (get-orientation ::orbit state)
        angular-speed         (get-angular-speed ::orbit state)
        body-angular-velocity (aerodynamics/angular-speed-in-body-system orientation angular-speed)]
    {::roll-rate (nth body-angular-velocity 0)
     ::pitch-rate (nth body-angular-velocity 1)
     ::yaw-rate (nth body-angular-velocity 2)}))


(defn exp-time-lapse
  "Exponentiate time lapse"
  {:malli/schema [:=> [:cat :int] :int]}
  ^long [^long exponent]
  (long (pow 2 exponent)))


(defn time-lapse-limit-throttle
  "Time lapse limit due to active main engine"
  {:malli/schema [:=> [:cat number?] :int]}
  ^long [^double throttle]
  (* 2 (exp-time-lapse (if (zero? throttle) 5 1))))


(defn time-lapse-limit-height
  "Time lapse limit due to atmospheric pressure"
  {:malli/schema [:=> [:cat number?] :int]}
  ^long [^double height]
  (* 2 (exp-time-lapse (min 5 (long (floor (/ height 10000)))))))


(defn time-lapse-limit-rcs
  "Time lapse limit due to active RCS thruster"
  {:malli/schema [:=> [:cat :map] :int]}
  ^long [controls]
  (let [^long rcs-roll  (:sfsim.input/rcs-roll controls)
        ^long rcs-pitch (:sfsim.input/rcs-pitch controls)
        ^long rcs-yaw   (:sfsim.input/rcs-yaw controls)]
    (* 2 (exp-time-lapse (if (and (zero? rcs-roll) (zero? rcs-pitch) (zero? rcs-yaw)) 5 1)))))


(defn time-lapse-limit-rotation
  {:malli/schema [:=> [:cat fvec3] :int]}
  ^long [angular-velocity]
  (let [factor (min 64.0 (/ (to-radians 360.0) (mag angular-velocity)))]
    (exp-time-lapse
      (max 0 (Math/getExponent (double factor))))))


(defn time-lapse-limit
  "Determine limited time lapse and information message"
  {:malli/schema [:=> [:cat :int :map :map :map]
                  [:map-of :keyword :any]]}
  [desired-time-lapse state planet controls]
  (let [height             (get-height state planet)
        limit-for-throttle (time-lapse-limit-throttle (:sfsim.input/throttle controls))
        limit-for-rcs      (time-lapse-limit-rcs controls)
        limit-for-height   (time-lapse-limit-height height)
        limit-for-rotation (time-lapse-limit-rotation (get-angular-speed ::orbit state))
        lowest-limit       (min limit-for-throttle limit-for-rcs limit-for-height limit-for-rotation)]
    (cond
      (and (> ^long desired-time-lapse limit-for-throttle) (= lowest-limit limit-for-throttle))
      {::time-lapse limit-for-throttle ::message "Time lapse limited with active main thruster"}
      (and (> ^long desired-time-lapse limit-for-rcs) (= lowest-limit limit-for-rcs))
      {::time-lapse limit-for-rcs ::message "Time lapse limited with active RCS thruster"}
      (and (> ^long desired-time-lapse limit-for-height) (= lowest-limit limit-for-height))
      {::time-lapse limit-for-height ::message "Time lapse limited because of atmosphere"}
      (and (> ^long desired-time-lapse limit-for-rotation) (= lowest-limit limit-for-rotation))
      {::time-lapse limit-for-rotation ::message "Time lapse limited because of angular velocity"}
      :else
      {::time-lapse desired-time-lapse ::message nil})))


(set! *warn-on-reflection* false)
(set! *unchecked-math* false)
