;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de>
;; SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.core
  "Space flight simulator main program."
  (:gen-class)
  (:require
    [clojure.java.io :as io]
    [clojure.math :refer (PI to-radians)]
    [clojure.tools.logging :as log]
    [clojure.edn]
    [steffan-westcott.clj-otel.adapter.logback :as logback]
    [steffan-westcott.clj-otel.sdk.autoconfigure :as autoconfig]
    [malli.dev :as dev]
    [malli.dev.pretty :as pretty]
    [fastmath.matrix :refer (inverse mulv mulm eye rotation-matrix-3d-y rotation-matrix-3d-z)]
    [fastmath.vector :refer (vec3 mag sub normalize)]
    [sfsim.astro :as astro]
    [sfsim.atmosphere :as atmosphere]
    [sfsim.aerodynamics :as aerodynamics]
    [sfsim.version :refer (version)]
    [sfsim.camera :as camera]
    [sfsim.config :as config]
    [sfsim.gui :as gui]
    [sfsim.jolt :as jolt]
    [sfsim.steam :as steam]
    [sfsim.matrix :refer (rotation-matrix matrix->quaternion transformation-matrix)]
    [sfsim.model :as model]
    [sfsim.planet :as planet]
    [sfsim.clock :refer (start-clock elapsed-time)]
    [sfsim.physics :as physics]
    [sfsim.quadtree :as quadtree]
    [sfsim.quaternion :as q]
    [sfsim.render :as render]
    [sfsim.graphics :as graphics]
    [sfsim.texture :as texture]
    [sfsim.image :as image]
    [sfsim.audio :as audio]
    [sfsim.input :refer (make-event-buffer make-initial-state read-joystick-config read-settings-config process-events joysticks-poll
                         ->InputHandler char-callback key-callback cursor-pos-callback mouse-button-callback scroll-callback)])
  (:import
    (org.lwjgl.glfw
      GLFW
      GLFWVidMode
      GLFWErrorCallback
      GLFWErrorCallbackI)
    (org.lwjgl.nuklear
      Nuklear)))


(set! *unchecked-math* :warn-on-boxed)
(set! *warn-on-reflection* true)

(def frame-counter       (atom 0))
(def uptime              (atom 0.0))


(defn init-telemetry!
  "Initializes OpenTelemetry via autoconfig and attaches the Logback bridge."
  []
  (autoconfig/init-otel-sdk!)
  (logback/initialize))


(defn register-input-callbacks!
  "Register GLFW callbacks"
  [window event-buffer]
  (GLFW/glfwSetCharCallback window (char-callback event-buffer))
  (GLFW/glfwSetKeyCallback window (key-callback event-buffer))
  (GLFW/glfwSetCursorPosCallback window (cursor-pos-callback event-buffer))
  (GLFW/glfwSetMouseButtonCallback window (mouse-button-callback event-buffer))
  (GLFW/glfwSetScrollCallback window (scroll-callback event-buffer)))


(defn update-window-size
  "Update state variable with window size"
  [state window]
  (let [width (int-array 1)
        height (int-array 1)]
    (GLFW/glfwGetWindowSize ^long window ^ints width ^ints height)
    (-> state
        (assoc-in [:gui-state :sfsim.gui/window-width] (aget width 0))
        (assoc-in [:gui-state :sfsim.gui/window-height] (aget height 0)))))


(defn make-gui
  "Set up GUI object with desired scale"
  [scale]
  (let [gui (-> scale gui/make-nuklear-gui-with-font gui/make-navball)]
    (gui/nuklear-dark-style gui)
    gui))


(defn destroy-gui
  "Destroy GUI object"
  [gui]
  (gui/destroy-navball gui)
  (gui/destroy-nuklear-gui-with-font gui))


(defn update-fullscreen!
  "Synchronize window mode and GUI scale with the fullscreen setting"
  [state gui window window-width window-height]
  (when (not= (-> @state :input :sfsim.input/fullscreen) (-> @state :gui-state :sfsim.gui/fullscreen))
    (let [fullscreen     (-> @state :input :sfsim.input/fullscreen)
          monitor        (GLFW/glfwGetPrimaryMonitor)
          mode           (GLFW/glfwGetVideoMode monitor)
          desktop-width  (.width ^GLFWVidMode mode)
          desktop-height (.height ^GLFWVidMode mode)]
      (destroy-gui @gui)
      (if fullscreen
        (let [scale (double (/ desktop-height ^long window-height))]
          (GLFW/glfwSetWindowMonitor window 0 0 0 desktop-width desktop-height GLFW/GLFW_DONT_CARE)
          (reset! gui (make-gui scale)))
        (do
          (GLFW/glfwSetWindowMonitor window 0
                                     (quot (- desktop-width ^long window-width) 2)
                                     (quot (- desktop-height ^long window-height) 2)
                                     window-width window-height GLFW/GLFW_DONT_CARE)
          (reset! gui (make-gui 1.0))))
      (swap! state assoc-in [:gui-state :sfsim.gui/fullscreen] fullscreen))))


(defn update-menu
  "Update state variable with window method"
  [state]
  (update-in state [:gui-state :sfsim.gui/menu]
             (fn [menu]
                 (when (-> state :input :sfsim.input/menu)
                   (or menu gui/main-dialog)))))


(defn gear-animation
  "Get vector with animation timings to animate gear deployment and suspension"
  [physics-state]
  (let [gear (:sfsim.physics/gear physics-state)]
    (if (= ^double gear 1.0)
      (let [suspension (physics/get-suspension physics-state)]
        [(/ (- ^double (nth suspension 0) 0.8) 0.8128)
         (/ (- ^double (nth suspension 1) 0.8) 0.8128)
         (+ 1.0 (/ (- ^double (nth suspension 2) 0.5) 0.5419))])
      [(- 2.0 ^double gear)
       (- 2.0 ^double gear)
       (- 3.0 ^double gear)])))


(defn wheel-animation
  "Get vector with animation timings to animate the spacecraft wheels"
  [physics-state]
  (mapv #(mod (/ ^double % (* 2.0 PI)) 1.0) (physics/get-wheel-angles physics-state)))


(defn animate-spacecraft
  "Apply landing gear and wheel animations to the spacecraft scene"
  [scene physics-state]
  (let [wheel-animation (wheel-animation physics-state)
        gear-animation  (gear-animation physics-state)]
    (model/apply-transforms
      scene
      (model/animations-frame
        scene
        {"GearLeft" (nth gear-animation 0)
         "GearRight" (nth gear-animation 1)
         "GearFront" (nth gear-animation 2)
         "WheelLeft" (nth wheel-animation 0)
         "WheelRight" (nth wheel-animation 1)
         "WheelFront" (nth wheel-animation 2)}))))


(defn sunlight-direction
  "Determine vector to sun"
  [earth-sun jd-ut]
  (let [icrs-to-earth (inverse (astro/earth-to-icrs jd-ut))
        sun-pos       (earth-sun jd-ut)]
    (normalize (mulv icrs-to-earth sun-pos))))


(defn make-runway-overlay
  [longitude latitude]
  (let [earth-radius (:sfsim.planet/radius config/planet-config)
        diffuse-tex  (texture/make-rgb-texture :sfsim.texture/linear :sfsim.texture/repeat
                                               (image/slurp-image "data/texture/asphalt-diffuse.jpg"))
        normal-tex   (texture/make-rgb-texture :sfsim.texture/linear :sfsim.texture/repeat
                                               (image/slurp-image "data/texture/asphalt-normals.png"))
        markings-tex (texture/make-rgb-texture :sfsim.texture/nearest :sfsim.texture/clamp
                                               (image/slurp-image "data/texture/runway-markings.png"))]
    (texture/generate-mipmap diffuse-tex)
    (texture/generate-mipmap normal-tex)
    {:sfsim.planet/overlay-to-world (reduce mulm
                                            [(rotation-matrix (rotation-matrix-3d-z longitude))
                                             (rotation-matrix (rotation-matrix-3d-y (- latitude)))
                                             (rotation-matrix (rotation-matrix-3d-y (/ PI 2)))
                                             (rotation-matrix (rotation-matrix-3d-z (/ PI 2)))
                                             (transformation-matrix (eye 3) (vec3 -25 -50 earth-radius))])
     :sfsim.planet/overlay-dx 50.0
     :sfsim.planet/overlay-dy 3350.0
     :sfsim.planet/diffuse-tex diffuse-tex
     :sfsim.planet/normal-tex normal-tex
     :sfsim.planet/markings-tex markings-tex}))


(defn destroy-runway-overlay
  [overlay]
  (texture/destroy-texture (:sfsim.planet/markings-tex overlay))
  (texture/destroy-texture (:sfsim.planet/normal-tex overlay))
  (texture/destroy-texture (:sfsim.planet/diffuse-tex overlay)))


(defn init-runtime
  [longitude latitude]
  (let [window-width       (:sfsim.render/window-width config/render-config)
        window-height      (:sfsim.render/window-height config/render-config)
        object-radius      (:sfsim.model/object-radius config/model-config)
        user-stats         (steam/initialize)
        window             (render/make-window "sfsim" window-width window-height false)
        gui                (atom (make-gui 1.0))
        event-buffer       (atom (make-event-buffer))
        overlay            (make-runway-overlay longitude latitude)
        tile-tree          (planet/make-tile-tree)
        split-orientations (render/quad-splits-orientations (:sfsim.planet/tilesize config/planet-config) 8)
        surface            (quadtree/distance-to-surface config/planet-config split-orientations)
        spk                (astro/make-spk-document "data/astro/de430_1850-2150.bsp")  ; Spacecraft and Planet Kernel (SPK)
        barycenter-sun     (astro/make-spk-segment-interpolator spk 0 10)
        barycenter-earth   (astro/make-spk-segment-interpolator spk 0 3)
        earth-sun          (fn [jd-ut] (sub (barycenter-sun jd-ut) (barycenter-earth jd-ut)))
        graphics           (graphics/make-graphics2 [{:sfsim.graphics/model-file "data/models/venturestar.glb"
                                                      :sfsim.graphics/object-radius object-radius}]
                                                    [overlay])
        audio-resources    (audio/make-audio-runtime)]
    {:user-stats user-stats
     :window window
     :gui gui
     :event-buffer event-buffer
     :overlay overlay
     :graphics graphics
     :tile-tree tile-tree
     :split-orientations split-orientations
     :surface surface
     :earth-sun earth-sun
     :audio audio-resources}))


(defn destroy-runtime
  [{:keys [window gui graphics overlay tile-tree user-stats audio]}]
  (planet/destroy-tile-tree tile-tree)
  (destroy-gui @gui)
  (graphics/destroy-graphics2 graphics)
  (render/destroy-opengl-queries)
  (audio/destroy-audio-runtime audio)
  (destroy-runway-overlay overlay)
  (render/destroy-window window)
  (when user-stats (steam/destroy)))


(defn -main
  "Space flight simulator main function"
  [& _args]
  (try
    ;; Enable schema checking if ".schemas" exists.
    (when (.exists (io/file ".schemas"))
      (dev/start! {:report (pretty/thrower)}))

    ;; Initialize telemetry
    (init-telemetry!)

    ;; Add log message
    (log/info "starting sfsim" version)

    ;; Ensure floating point numbers use a dot as decimal separator
    (java.util.Locale/setDefault java.util.Locale/US)

    ;; Set GLFW error callback
    (GLFW/glfwSetErrorCallback
      (reify GLFWErrorCallbackI
             (invoke [_ _error description]
               (log/error (GLFWErrorCallback/getDescription description)))))

    ;; Initialise GLFW
    (when-not (GLFW/glfwInit)
              (throw (RuntimeException. "Failed to initialize GLFW")))

    ;; Initialise Jolt Physics
    (jolt/jolt-init)
    (jolt/set-gravity (vec3 0 0 0))

    (let [longitude           (to-radians -1.3747)
          latitude            (to-radians 50.9672)
          height              0.0
          runtime             (init-runtime longitude latitude)
          gltf-to-aerodynamic (rotation-matrix aerodynamics/gltf-to-aerodynamic)
          model               (first (:sfsim.graphics/scenes (:graphics runtime)))
          convex-hulls        (update (model/empty-meshes-to-points model) :sfsim.model/transform #(mulm gltf-to-aerodynamic %))]

      ;; Register GLFW callbacks
      (register-input-callbacks! (:window runtime) (:event-buffer runtime))

      (let [frametime           (atom 0.25)
            jd-ut               {:sfsim.astro/year 2026 :sfsim.astro/month 6 :sfsim.astro/day 22}
            input-state         (-> (make-initial-state) read-joystick-config read-settings-config)
            convex-hulls-join   (jolt/compound-of-convex-hulls-settings convex-hulls 0.1 (* 26.87036336765512 1.25))
            body                (jolt/create-and-add-dynamic-body convex-hulls-join (vec3 0 0 0) (q/->Quaternion 1 0 0 0))
            mass                (jolt/get-mass body)
            thrust              (* ^double mass 25.0)
            elevation           (:sfsim.model/elevation config/model-config)
            physics-state       (-> (physics/make-physics-state body)
                                    (physics/initialize-wheels model)
                                    (physics/initialize-thrusters model)
                                    (physics/set-geographic (:surface runtime) config/planet-config elevation longitude latitude height)
                                    (physics/set-julian-date-ut (astro/julian-date jd-ut)))
            camera-state        (camera/make-camera-state)
            window-width        (:sfsim.render/window-width config/render-config)
            window-height       (:sfsim.render/window-height config/render-config)
            gui-state           {:sfsim.gui/menu nil
                                 :sfsim.gui/window-width window-width
                                 :sfsim.gui/window-height window-height
                                 :sfsim.gui/fullscreen false
                                 :sfsim.gui/message-time 0.0
                                 :sfsim.gui/message-text nil}
            audio-state         (audio/make-audio-state)
            state               (atom {:gui-state gui-state
                                       :input input-state
                                       :physics physics-state
                                       :camera camera-state
                                       :audio audio-state})
            recording           (atom (and (.exists (java.io.File. "recording.edn"))  ; Initialize recording with "echo [] > recording.edn"
                                           (clojure.edn/read-string (slurp "recording.edn"))))]
        (start-clock)
        (jolt/set-friction body 0.8)
        (jolt/set-restitution body 0.25)
        (jolt/optimize-broad-phase)
        (while (not (GLFW/glfwWindowShouldClose (:window runtime)))
               (update-fullscreen! state (:gui runtime) (:window runtime) window-width window-height)
               (swap! state update-window-size (:window runtime))
               (let [dt              (elapsed-time)
                     time-lapse-info (-> @state
                                         :input
                                         :sfsim.input/time-lapse
                                         (physics/time-lapse-limit (:physics @state)
                                                                   config/planet-config
                                                                   (-> @state :input :sfsim.input/controls)))
                     window-width    (-> @state :gui-state :sfsim.gui/window-width)
                     window-height   (-> @state :gui-state :sfsim.gui/window-height)]
                 (swap! state assoc-in [:input :sfsim.input/time-lapse] (:sfsim.physics/time-lapse time-lapse-info))
                 (swap! state update :gui-state gui/flash-message-update dt)
                 (when-let [message (:sfsim.physics/message time-lapse-info)]
                   (swap! state update :gui-state gui/set-flash-message message))
                 (planet/update-tile-tree (assoc (:sfsim.graphics/planet-geometry-renderer (:graphics runtime))
                                                 :sfsim.planet/config config/planet-config)
                                          (:tile-tree runtime) (:sfsim.render/vfov config/render-config) window-height
                                          (:sfsim.camera/position (camera/get-camera-pose (:camera @state) (:physics @state))))
                 (swap! state update-menu)
                 (when (not (-> @state :input :sfsim.input/pause))
                   (swap! state update :physics physics/simulation-step
                          (-> @state :input :sfsim.input/controls)
                          (* ^double dt ^long (:sfsim.physics/time-lapse time-lapse-info))
                          config/planet-config (:split-orientations runtime) thrust))
                 (swap! state update :camera camera/camera-step (:physics @state) (-> @state :input :sfsim.input/camera) dt)
                  (swap! state update :audio audio/update-state (:audio runtime)
                         (:physics @state) (:input @state) (:camera @state))
                 (when (and @recording (not (-> @state :input :sfsim.input/pause)))
                   (let [frame {:physics (physics/save-state (:physics @state)) :camera (:camera @state)}]
                     (swap! recording conj frame)))
                 (let [object-position    (physics/get-position :sfsim.physics/surface (:physics @state))
                       height             (physics/get-height (:physics @state) config/planet-config)
                       pressure           (/ (atmosphere/pressure-at-height height) (atmosphere/pressure-at-height 0.0))
                       object-orientation (physics/get-orientation :sfsim.physics/surface (:physics @state))
                       [origin camera-orientation] ((juxt :sfsim.camera/position :sfsim.camera/orientation)
                                                    (camera/get-camera-pose (:camera @state) (:physics @state)))
                       velocity           (physics/get-linear-speed :sfsim.physics/surface (:physics @state))
                       speed-of-sound     (atmosphere/speed-of-sound (atmosphere/temperature-at-height height))
                       wind-from          (normalize velocity)
                       mach               (/ (mag velocity) speed-of-sound)
                       shockwave-strength (:sfsim.physics/shockwave-strength (:physics @state))
                       jd-ut              (physics/get-julian-date-ut (:physics @state))
                       light-direction    (sunlight-direction (:earth-sun runtime) jd-ut)
                       model-vars         (model/make-model-vars (:sfsim.physics/offset-seconds (:physics @state)) pressure
                                                                 (:sfsim.physics/throttle (:physics @state)))
                       wheels-scene       (animate-spacecraft model (:physics @state))
                       tree               (planet/get-current-tree (:tile-tree runtime))
                       frame-graphics     (assoc-in (:graphics runtime) [:sfsim.graphics/scenes 0] wheels-scene)
                       frame              (-> (graphics/make-frame frame-graphics
                                                                   window-width window-height origin camera-orientation
                                                                   light-direction
                                                                   [{:sfsim.graphics/object-position object-position
                                                                     :sfsim.graphics/object-orientation (q/* object-orientation
                                                                                                             (matrix->quaternion aerodynamics/gltf-to-aerodynamic))}]
                                                                   model-vars)
                                              (graphics/render-shadows frame-graphics tree)
                                              (graphics/render-scene-shadows frame-graphics)
                                              (graphics/render-shockwave-geometry frame-graphics wind-from mach)
                                              (graphics/render-cloud-geometry frame-graphics tree)
                                              (graphics/render-clouds-and-shockwave-and-plume
                                                frame-graphics (physics/active-rcs (:physics @state)) mach shockwave-strength)
                                              (graphics/render-geometry frame-graphics tree))]
                   (render/onscreen-render (:window runtime)
                                           (graphics/render-lighting frame frame-graphics)
                                           (render/with-culling :sfsim.render/noculling
                                             (let [menu (-> @state :gui-state :sfsim.gui/menu)]
                                               (GLFW/glfwSetInputMode (:window runtime) GLFW/GLFW_CURSOR
                                                                      (if menu GLFW/GLFW_CURSOR_NORMAL GLFW/GLFW_CURSOR_HIDDEN))
                                               (when menu (swap! state menu @(:gui runtime)
                                                                 {:window-width window-width
                                                                  :window-height window-height
                                                                  :surface (:surface runtime)})))
                                             (gui/information-display @(:gui runtime) window-width window-height @state @frametime
                                                                      (:sfsim.physics/time-lapse time-lapse-info))
                                             (gui/render-nuklear-gui @(:gui runtime) window-width window-height)))
                   (graphics/destroy-frame frame))
                 (Nuklear/nk_input_begin (:sfsim.gui/context @(:gui runtime)))
                 (GLFW/glfwPollEvents)
                 (swap! (:event-buffer runtime) joysticks-poll)
                 (Nuklear/nk_input_end (:sfsim.gui/context @(:gui runtime)))
                 (swap! state update :input process-events @(:event-buffer runtime) (->InputHandler @(:gui runtime)))
                 (reset! (:event-buffer runtime) (make-event-buffer))
                 (when (:user-stats runtime)
                   (steam/detect-achievements (:user-stats runtime) (:physics @state))
                   (steam/run-callbacks))
                 (when (-> @state :input :sfsim.input/quit)
                   (GLFW/glfwSetWindowShouldClose (:window runtime) true))
                 (swap! frametime (fn [^double x] (+ (* 0.95 x) (* 0.05 ^double dt))))
                 (swap! uptime + ^double dt)
                 (swap! frame-counter inc)))
        (destroy-runtime runtime)
        (jolt/jolt-destroy)
        (GLFW/glfwTerminate)))
  (catch Throwable e
         (log/error e "Throwable in main function")
         (System/exit 1)))
  (log/info (format "average fps was %.2f" (if (zero? ^double @uptime) 0.0 (/ ^double @frame-counter ^double @uptime))))
  (log/info "terminating sfsim" version)
  (System/exit 0))


(set! *warn-on-reflection* false)
(set! *unchecked-math* false)
