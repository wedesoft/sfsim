;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de>
;; SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.t-gui
  (:require
    [clojure.java.io :as io]
    [clojure.math :refer (PI to-radians)]
    [fastmath.matrix :refer (eye)]
    [fastmath.vector :refer (vec3 vec4)]
    [malli.dev.pretty :as pretty]
    [malli.instrument :as mi]
    [midje.sweet :refer :all]
    [sfsim.astro :as astro]
    [sfsim.config :as config]
    [sfsim.conftest :refer (is-image roughly-vector)]
    [sfsim.gui :refer :all]
    [sfsim.image :refer :all]
    [sfsim.physics :as physics]
    [sfsim.quaternion :as q]
    [sfsim.render :refer :all]
    [sfsim.texture :refer :all]
    [sfsim.units :as units])
  (:import
    (org.lwjgl
      BufferUtils)
    (org.lwjgl.glfw
      GLFW)
    (org.lwjgl.opengl
      GL11
      GL12)
    (org.lwjgl.nuklear
      Nuklear
      NkImage)))


(mi/collect! {:ns (all-ns)})
(mi/instrument! {:report (pretty/thrower)})

(GLFW/glfwInit)


(defmacro gui-framebuffer-render
  [width height & body]
  `(let [tex# (make-empty-texture-2d :sfsim.texture/linear :sfsim.texture/clamp GL11/GL_RGB8 ~width ~height)]
     (framebuffer-render ~width ~height :sfsim.render/noculling nil [tex#] ~@body)
     (let [img# (texture->image tex#)]
       (destroy-texture tex#)
       img#)))


(defmacro gui-offscreen-render
  [width height & body]
  `(with-invisible-window
     (gui-framebuffer-render ~width ~height ~@body)))


(defmacro gui-control-test
  [gui width height scale & body]
  `(gui-offscreen-render ~width ~height
                         (let [~gui (make-nuklear-gui-with-font ~scale)]
                           (nuklear-dark-style ~gui)
                           (nuklear-window ~gui "control test window" 0 0 ~width ~height :widget
                                           ~@body)
                           (render-nuklear-gui ~gui ~width ~height)
                           (destroy-nuklear-gui-with-font ~gui))))


(defmacro widget-test
  [gui canvas rect w h & body]
  `(gui-control-test
     ~gui ~w ~h 1.0
     (layout-row-dynamic ~gui (- ~h 8.0) 1)
     (widget ~gui ~canvas ~rect ~@body)))


(tabular "Instantiate GUI program"
         (fact
           (with-invisible-window
             (let [indices  [0 1 3 2]
                   vertices [-1.0 -1.0 0.5 0.5 ?r1 ?g1 ?b1 ?a1,
                             +1.0 -1.0 0.5 0.5 ?r1 ?g1 ?b1 ?a1,
                             -1.0  1.0 0.5 0.5 ?r1 ?g1 ?b1 ?a1,
                             +1.0  1.0 0.5 0.5 ?r1 ?g1 ?b1 ?a1]
                   program  (make-gui-program)
                   vao      (make-vertex-array-object program indices vertices ["position" 2 "texcoord" 2 "color" 4])
                   tex      (make-rgb-texture :sfsim.texture/linear :sfsim.texture/clamp
                                              #:sfsim.image{:width 1 :height 1 :data (byte-array [?r2 ?g2 ?b2 ?a2]) :channels 4})
                   output   (texture-render-color 1 1 true
                                                  (use-program program)
                                                  (uniform-matrix4 program "projection" (eye 4))
                                                  (uniform-sampler program "tex" 0)
                                                  (use-textures {0 tex})
                                                  (render-quads vao))
                   img      (rgba-texture->vectors4 output)]
               (destroy-texture output)
               (destroy-texture tex)
               (destroy-vertex-array-object vao)
               (destroy-program program)
               (get-vector4 img 0 0))) => (roughly-vector (vec4 ?r3 ?g3 ?b3 ?a3) 1e-6))
         ?r1 ?g1 ?b1 ?a1 ?r2 ?g2 ?b2 ?a2 ?r3 ?g3 ?b3 ?a3
         0.0 0.0 0.0 0.0  -1  -1  -1  -1 0.0 0.0 0.0 0.0
         1.0 1.0 1.0 1.0  -1  -1  -1  -1 1.0 1.0 1.0 1.0
         1.0 1.0 1.0 1.0   0   0   0   0 0.0 0.0 0.0 1.0)


(fact "Test GUI transformation matrix"
      (gui-offscreen-render 160 120
                            (let [indices  [0 2 3 1]
                                  vertices [0   0 0.5 0.5 0 0 0 1
                                            160   0 0.5 0.5 1 0 0 1
                                            0 120 0.5 0.5 0 1 0 1
                                            160 120 0.5 0.5 0 0 1 1]
                                  program  (make-gui-program)
                                  vao      (make-vertex-array-object program indices vertices ["position" 2 "texcoord" 2 "color" 4])
                                  tex      (make-rgb-texture :sfsim.texture/linear :sfsim.texture/clamp
                                                             #:sfsim.image{:width 1 :height 1 :data (byte-array [-1 -1 -1 -1]) :channels 4})]
                              (use-program program)
                              (uniform-matrix4 program "projection" (gui-matrix 160 120))
                              (uniform-sampler program "tex" 0)
                              (use-textures {0 tex})
                              (render-quads vao)
                              (destroy-texture tex)
                              (destroy-vertex-array-object vao)
                              (destroy-program program))) => (is-image "test/clj/sfsim/fixtures/gui/projection.png" 0.08))


(facts "Create null texture"
       (with-invisible-window
         (let [null-texture (make-null-texture)
               buffer       (BufferUtils/createByteBuffer 4)]
           (with-texture GL11/GL_TEXTURE_2D (.id (.texture null-texture))
             (GL11/glGetTexImage GL11/GL_TEXTURE_2D 0 GL12/GL_RGBA GL11/GL_UNSIGNED_BYTE buffer))
           (.x (.uv null-texture)) => 0.5
           (.y (.uv null-texture)) => 0.5
           (doseq [i (range 4)] (.get buffer i) => -1)
           (destroy-null-texture null-texture))))


(facts "Set up rendering mode"
       (gui-offscreen-render 160 120
                             (let [indices  [0 2 3 1 4 5 7 6]
                                   vertices [0   0 0.5 0.5 1 0 0 1.0
                                             100   0 0.5 0.5 1 0 0 1.0
                                             0  80 0.5 0.5 1 0 0 1.0
                                             100  80 0.5 0.5 1 0 0 1.0
                                             60  40 0.5 0.5 0 1 0 0.5
                                             160  40 0.5 0.5 0 1 0 0.5
                                             60 120 0.5 0.5 0 1 0 0.5
                                             160 120 0.5 0.5 0 1 0 0.5]
                                   program  (make-gui-program)
                                   vao      (make-vertex-array-object program indices vertices ["position" 2 "texcoord" 2 "color" 4])
                                   pixel    #:sfsim.image{:width 1 :height 1 :data (byte-array [-1 -1 -1 -1]) :channels 4}
                                   tex      (make-rgb-texture :sfsim.texture/linear :sfsim.texture/clamp pixel)]
                               (with-overlay-blending
                                 (clear (vec3 0 0 0))
                                 (use-program program)
                                 (uniform-matrix4 program "projection" (gui-matrix 160 120))
                                 (uniform-sampler program "tex" 0)
                                 (use-textures {0 tex})
                                 (render-quads vao)
                                 (destroy-texture tex)
                                 (destroy-vertex-array-object vao)
                                 (destroy-program program)))) => (is-image "test/clj/sfsim/fixtures/gui/mode.png" 22.0))


(fact "Render font to bitmap"
      (let [bitmap-font (make-bitmap-font "resources/fonts/b612.ttf" 512 512 18)]
        (:sfsim.gui/image bitmap-font)) => (is-image "test/clj/sfsim/fixtures/gui/font.png" 7.22 false))


(facts "Render a slider"
       (gui-control-test gui 160 40 1.0 (layout-row-dynamic gui 32.0 1) (slider-int gui 0 50 100 1))
       => (is-image "test/clj/sfsim/fixtures/gui/slider.png" 0.1))


(fact "Use font to render button"
      (gui-control-test gui 160 40 1.0 (layout-row-dynamic gui 32.0 1) (button-label gui "Test Button"))
      => (is-image "test/clj/sfsim/fixtures/gui/button.png" 0.30))


(fact "Use font to render large button"
      (gui-control-test gui 320 80 2.0 (layout-row-dynamic gui 64.0 1) (button-label gui "Large Button"))
      => (is-image "test/clj/sfsim/fixtures/gui/large-button.png" 0.30))


(facts "Test rendering with two GUI contexts"
       (with-invisible-window
         (let [bitmap-font         (make-bitmap-font "resources/fonts/b612.ttf" 512 512 18)
               font                (make-font bitmap-font 1.0 1.0)
               gui1                (make-nuklear-gui (:sfsim.gui/font font) 1.0)
               gui2                (make-nuklear-gui (:sfsim.gui/font font) 1.0)]
           (gui-framebuffer-render 320 40
                                   (nuklear-window gui1 "window-1" 0 0 160 40 :widget
                                                   (layout-row-dynamic gui1 32.0 1)
                                                   (button-label gui1 "Button A"))
                                   (nuklear-window gui2 "window-2" 160 0 160 40 :widget
                                                   (layout-row-dynamic gui2 32.0 1)
                                                   (button-label gui2 "Button B"))
                                   (render-nuklear-gui gui1 320 40)
                                   (render-nuklear-gui gui2 320 40)) => (is-image "test/clj/sfsim/fixtures/gui/guis.png" 0.10)
           (destroy-nuklear-gui gui2)
           (destroy-nuklear-gui gui1)
           (destroy-bitmap-font bitmap-font))))


(fact "Render a text label"
      (gui-control-test gui 160 40 1.0 (layout-row-dynamic gui 32.0 1) (text-label gui "Test Label"))
      => (is-image "test/clj/sfsim/fixtures/gui/label.png" 0.17))


(fact "Render an edit field"
      (let [data (edit-data "initial" 31 :sfsim.gui/filter-ascii)]
        (gui-control-test gui 160 40 1.0 (layout-row-dynamic gui 32.0 1) (edit-field gui data))
        => (is-image "test/clj/sfsim/fixtures/gui/edit.png" 0.21)
        (edit-get data) => "initial"
        (edit-set data "final")
        (edit-get data) => "final"))


(fact "Dynamic row layout with fractions"
      (gui-control-test gui 160 40 1.0
                        (layout-row gui 38 3
                                    (layout-row-push gui 0.2)
                                    (text-label gui "One")
                                    (layout-row-push gui 0.3)
                                    (text-label gui "Two")
                                    (layout-row-push gui 0.5)
                                    (text-label gui "Three"))) => (is-image "test/clj/sfsim/fixtures/gui/dynamic-layout.png" 0.10))


(fact "Render check box"
      (gui-control-test gui 160 40 1.0 (layout-row-dynamic gui 32.0 1) (check-label gui "Check box" true))
      => (is-image "test/clj/sfsim/fixtures/gui/checkbox.png" 0.17))


(fact "Render radio button"
      (gui-control-test gui 160 40 1.0 (layout-row-dynamic gui 32.0 1) (option-label gui "Radio button" true))
      => (is-image "test/clj/sfsim/fixtures/gui/radio.png" 0.17))


(fact "Render image button"
      (gui-offscreen-render
        160 140
        (let [gui (-> (make-nuklear-gui-with-font 1.0)
                      (register-image :fubk "test/clj/sfsim/fixtures/gui/fubk.png"))]
          (nuklear-dark-style gui)
          (nuklear-window gui "control test window" 0 0 160 140 :widget
                          (layout-row-dynamic gui 132.0 1)
                          (button-image gui :fubk))
          (render-nuklear-gui gui 160 140)
          (destroy-nuklear-gui-with-font gui)))
      => (is-image "test/clj/sfsim/fixtures/gui/image-button.png" 0.17))


(facts "Convert number to formatted string"
       (java.util.Locale/setDefault java.util.Locale/US)
       (float-str 0.0) => "   0.00"
       (float-str PI) => "   3.14"
       (float-str (- PI)) => "  -3.14"
       (float-str 123.456) => " 123.46"
       (float-str -123.456) => "-123.46"
       (float-str 7733.0) => " 7.733k"
       (float-str 12345.6) => " 12.35k"
       (float-str 123456.7) => " 123.5k"
       (float-str 6378000.0) => " 6.378M"
       (float-str 1e+7) => " 10.00M"
       (float-str 1e+8) => " 100.0M"
       (float-str 1e+9) => " 1.000G"
       (float-str 1e+10) => " 10.00G"
       (float-str 1e+11) => " 100.0G"
       (float-str 1e+12) => " 1.000T"
       (float-str 1e+13) => " 10.00T"
       (float-str 1e+14) => " 100.0T"
       (float-str 1e+15) => "  1e+15")


(fact "Text width"
      (gui-offscreen-render
        256 256
        (let [gui (make-nuklear-gui-with-font 1.0)]
          (text-width "Test" (:sfsim.gui/bitmap-font gui)) => (roughly 29.630 1e-3)
          (destroy-nuklear-gui-with-font gui))))


(fact "Define rectangle"
      (with-rect rect 5 3 20 10 [(.x rect) (.y rect) (.w rect) (.h rect)]) => [5.0 3.0 20.0 10.0])

(fact "Define colour"
      (with-color fg 63 127 255 [(.r fg) (.g fg) (.b fg)]) => [63 127 -1])


(fact "Define colours"
      (with-colors [] 42) => 42
      (with-colors [fg 63 127 255] [(.r fg) (.g fg) (.b fg)]) => [63 127 -1])


(fact "Test filled rect"
      (widget-test
        gui canvas rect 160 24
        (with-color red 255 0 0
          (fill-rect canvas rect 0.0 red)))
      => (is-image "test/clj/sfsim/fixtures/gui/filled-rect.png" 0.10))


(fact "Test stroke rect"
      (widget-test
        gui canvas rect 160 24
        (with-color red 255 0 0
          (stroke-rect canvas rect 0.0 3.0 red)))
      => (is-image "test/clj/sfsim/fixtures/gui/stroke-rect.png" 0.16))


(fact "Test filled circle"
      (widget-test
        gui canvas rect 160 160
        (with-color red 255 0 0
          (fill-circle canvas rect red)))
      => (is-image "test/clj/sfsim/fixtures/gui/filled-circle.png" 0.10))


(fact "Test stroke circle"
      (widget-test
        gui canvas rect 160 160
        (with-color red 255 0 0
          (stroke-circle canvas rect 3.0 red)))
      => (is-image "test/clj/sfsim/fixtures/gui/stroke-circle.png" 0.10))


(fact "Test stroke line"
      (widget-test
        gui canvas rect 160 80
        (with-color red 255 0 0
          (stroke-line canvas 10 10 150 70 3.0 red)))
      => (is-image "test/clj/sfsim/fixtures/gui/stroke-line.png" 0.10))


(fact "Test drawing of text"
      (widget-test
        gui canvas rect 160 24
        (with-color red 255 0 0
          (draw-text canvas (.x rect) (.y rect) (.w rect) (.h rect) "Some red text" (:sfsim.gui/bitmap-font gui) red)))
      => (is-image "test/clj/sfsim/fixtures/gui/text.png" 0.10))


(fact "Test drawing of text right"
      (widget-test
        gui canvas rect 160 24
        (with-color red 255 0 0
          (draw-text-right canvas (.x rect) (.y rect) (.w rect) (.h rect) "Some red text" (:sfsim.gui/bitmap-font gui) red)))
      => (is-image "test/clj/sfsim/fixtures/gui/text-right.png" 0.10))


(fact "Test drawing with larger font"
      (gui-offscreen-render
        320 48
        (let [gui         (make-nuklear-gui-with-font 1.0)
              bitmap-font (make-bitmap-font "resources/fonts/b612.ttf" 1024 1024 36)
              font        (make-font bitmap-font 1.0 1.0)]
          (nuklear-dark-style gui)
          (nuklear-window gui "control test window" 0 0 320 48 :widget
                          (layout-row-dynamic gui 40.0 1)
                          (widget gui canvas rect
                                  (with-colors [bg 0 0 0
                                                red 255 0 0]
                                    (Nuklear/nk_draw_text canvas rect "Some red text"  (:sfsim.gui/font font) bg red))))
                          (render-nuklear-gui gui 320 48)
                          (destroy-bitmap-font bitmap-font)
                          (destroy-nuklear-gui-with-font gui)))
      => (is-image "test/clj/sfsim/fixtures/gui/text-large.png" 0.10))


(def orbital-params #:sfsim.physics{:periapsis-altitude 280000.0
                                    :apoapsis-altitude 7544246.555
                                    :radius 6378000.0
                                    :semi-major-axis 1.0290123277258096E7
                                    :semi-minor-axis 9627788.819867665
                                    :altitude 280000.0
                                    :eccentricity 0.35297179435015597
                                    :orbital-period 5421.2
                                    :time-since-periapsis 1253.2
                                    :time-since-apoapsis -3242.0
                                    :velocity 9000.0
                                    :inclination (to-radians 3.5)
                                    :longitude-ascending-node (to-radians 359.96)
                                    :argument-of-periapsis (to-radians 30.0)
                                    :true-anomaly (to-radians 45.0)})


(fact "Render orbit MFD"
      (doseq [s [1 2]]
             (gui-offscreen-render
               (quot 264 s) (quot 264 s)
               (let [gui (make-nuklear-gui-with-font (/ 1.0 s))]
                 (nuklear-dark-style gui)
                 (nuklear-window gui "control test window" 0 0 (quot 264 s) (quot 264 s) :widget
                                 (layout-row-dynamic gui (/ 256.0 s) 1)
                                 (orbit-mfd gui orbital-params))
                 (render-nuklear-gui gui (quot 264 s) (quot 264 s))
                 (destroy-nuklear-gui-with-font gui)))
             => (is-image (format "test/clj/sfsim/fixtures/gui/orbit-%d.png" s) 0.10)))


(when (.exists (io/file ".integration"))
  (tabular "Render orbit navball"
           (fact
             (with-invisible-window
               (quot 264 ?scale) (quot 264 ?scale)
               (let [gui (make-navball (make-nuklear-gui-with-font 1.0))]
                 (navball-prepare gui ?orientation)
                 (nuklear-dark-style gui)
                 (nuklear-window gui "control test window" 0 0 (quot 264 ?scale) (quot 264 ?scale) :widget
                                 (layout-row-dynamic gui (/ 256.0 ?scale) 1)
                                 (navball-mfd gui {:sfsim.physics/roll-rate ?roll
                                                   :sfsim.physics/pitch-rate ?pitch
                                                   :sfsim.physics/yaw-rate ?yaw}))
                 (gui-framebuffer-render
                   (quot 264 ?scale) (quot 264 ?scale)
                   (render-nuklear-gui gui (quot 264 ?scale) (quot 264 ?scale))
                   (destroy-navball gui)
                   (destroy-nuklear-gui-with-font gui))))
             => (is-image (str "test/clj/sfsim/fixtures/integration/" ?image) 0.1))
           ?orientation                                ?roll ?pitch ?yaw ?scale ?image
           (q/->Quaternion 1 0 0 0)                    0     0      0    1      "orbit-navball-neutral.png"
           (q/rotation (to-radians 45.0) (vec3 0 1 0)) 0     0      0    1      "orbit-navball-roll.png"
           (q/->Quaternion 1 0 0 0)                    0     0      0    2      "orbit-navball-small.png"
           (q/->Quaternion 1 0 0 0)                    0.03  0.05   0.09 1      "orbit-navball-rotating.png"))


(tabular "Display roll rate scale"
         (fact
           (widget-test gui canvas rect 160 24 (draw-roll-rate gui canvas rect -5 5 1 ?rate))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?rate ?result
          0.0   "roll-zero.png"
         -5.0   "roll-min.png"
         -8.0   "roll-min.png"
          5.0   "roll-max.png"
          8.0   "roll-max.png")


(tabular "Display yaw rate scale"
         (fact
           (widget-test gui canvas rect 160 24 (draw-yaw-rate gui canvas rect -5 5 1 ?rate))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?rate ?result
          0.0   "yaw-zero.png"
         -5.0   "yaw-min.png"
         -8.0   "yaw-min.png"
          5.0   "yaw-max.png"
          8.0   "yaw-max.png")


(tabular "Display pitch rate scale"
         (fact
           (widget-test gui canvas rect 24 160 (draw-pitch-rate gui canvas rect -5 5 1 ?rate))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?rate ?result
          0.0   "pitch-zero.png"
         -5.0   "pitch-min.png"
         -8.0   "pitch-min.png"
          5.0   "pitch-max.png"
          8.0   "pitch-max.png")


(tabular "Display rudder control input"
         (fact
           (widget-test gui canvas rect 160 96 (draw-rudder-control gui canvas rect ?control))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?control ?result
          1.0     "rudder-control-left.png"
         -1.0     "rudder-control-right.png"
          0.0     "rudder-control-centre.png")


(tabular "Display elevator control input"
         (fact
           (widget-test gui canvas rect 120 120 (draw-elevator-control gui canvas rect ?control))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?control ?result
          1.0     "elevator-control-down.png"
         -1.0     "elevator-control-up.png"
          0.0     "elevator-control-centre.png")


(tabular "Display aileron control input"
         (fact
           (widget-test gui canvas rect 120 120 (draw-aileron-control gui canvas rect ?control))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?control ?result
          1.0     "aileron-control-left.png"
         -1.0     "aileron-control-right.png"
          0.0     "aileron-control-centre.png")


(def control-settings #:sfsim.input{:aileron 0.25 :elevator 0.5 :rudder 1.0})


(fact "Render control inputs MFD"
      (doseq [s [1 2]]
             (gui-offscreen-render
               (quot 264 s) (quot 264 s)
               (let [gui (make-nuklear-gui-with-font (/ 1.0 s))]
                 (nuklear-dark-style gui)
                 (nuklear-window gui "control test window" 0 0 (quot 264 s) (quot 264 s) :widget
                                 (layout-row-dynamic gui (/ 256.0 s) 1)
                                 (controls-mfd gui control-settings))
                 (render-nuklear-gui gui (quot 264 s) (quot 264 s))
                 (destroy-nuklear-gui-with-font gui)))
             => (is-image (format "test/clj/sfsim/fixtures/gui/controls-%d.png" s) 0.10)))


(tabular "Display speed tape"
         (fact
           (widget-test gui canvas rect (+ 8 6 12 (* 5 9)) 168 (draw-speed gui canvas rect ?speed))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?speed ?result
          0.0   "speed-0.png"
          0.2   "speed-0-2.png"
          0.5   "speed-0-5.png"
          0.8   "speed-0-8.png"
          2.0   "speed-2.png"
          5.0   "speed-5.png"
          9.2   "speed-9-2.png"
          9.7   "speed-9-7.png"
         10.0   "speed-10.png"
         10.2   "speed-10-2.png"
         10.7   "speed-10-7.png")


(tabular "Display vertical speed tape"
         (fact
           (widget-test gui canvas rect (+ 6 (* 6 9) 12 8) 168 (draw-vertical-speed gui canvas rect ?vertical-speed))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?vertical-speed ?result
           0.0           "vertical-speed-0.png"
           5.0           "vertical-speed-5.png"
          20.0           "vertical-speed-20.png"
         -5.0            "vertical-speed-neg-5.png"
         -20.0           "vertical-speed-neg-20.png")


(facts "Get decimals of number"
       (decimals 1) => 1
       (decimals 7) => 1
       (decimals 10) => 2
       (decimals 17) => 2
       (decimals 100) => 3
       (decimals 123) => 3)


(facts "Tick interval of height values"
       (height-rounding 1) => 100
       (height-rounding 10) => 100
       (height-rounding 100) => 100
       (height-rounding 1000) => 1000
       (height-rounding 10000) => 10000
       (height-rounding 100000) => 100000)


(tabular "Display height tape"
         (fact
           (widget-test gui canvas rect (+ 6 (* 6 9) 12 8) 168 (draw-height gui canvas rect ?height))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?height ?result
         0.0     "height-0.png"
         7.0     "height-7.png"
         997.0   "height-997.png"
         1000.0  "height-1000.png"
         1070.0  "height-1070.png"
         9999.0  "height-9999.png")


(tabular "Display angle-of-attack tape"
         (fact
           (widget-test gui canvas rect (+ 6 (* 5 9) 12 8) 168 (draw-angle-of-attack gui canvas rect ?angle-of-attack))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?angle-of-attack ?result
           0.0            "angle-of-attack-0-0.png"
           0.7            "angle-of-attack-0-7.png"
          -0.7            "angle-of-attack-neg-0-7.png"
           5.0            "angle-of-attack-5.png"
          20.0            "angle-of-attack-20.png"
          -5.0            "angle-of-attack-neg-5.png"
         -20.0            "angle-of-attack-neg-20.png")


(tabular "Display angle-of-attack tape"
         (fact
           (widget-test gui canvas rect (+ 128 8) (+ 128 8) (draw-acceleration gui canvas rect (* units/gravitation ?acceleration)))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?acceleration ?result
          0.0           "acceleration-0-0.png"
          1.0           "acceleration-1-0.png"
         -1.0           "acceleration-neg-1-0.png"
          3.0           "acceleration-3-0.png"
          4.0           "acceleration-4-0.png"
          5.0           "acceleration-5-0.png"
         -2.0           "acceleration-neg-2-0.png")


(tabular "Display dynamic pressure tape"
         (fact
           (widget-test gui canvas rect (+ 6 (* 5 9) 12 8) 168 (draw-dynamic-pressure gui canvas rect ?dynamic-pressure))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?dynamic-pressure ?result
            0.0           "dynamic-pressure-0.png"
          150.0           "dynamic-pressure-150.png"
         3000.0           "dynamic-pressure-3000.png")


(tabular "Display heading tape"
         (fact
           (widget-test gui canvas rect (+ 256 8) (+ 32 8) (draw-heading gui canvas rect ?heading))
           => (is-image (str "test/clj/sfsim/fixtures/gui/" ?result) 0.1))
         ?heading  ?result
          0.0       "heading-0.png"
          5.0       "heading-5.png"
         -5.0       "heading-neg-5.png")


(def speed-height-settings {:sfsim.gui/speed 25.0 :sfsim.gui/vertical-speed -20.0 :sfsim.gui/height 1234.0 :sfsim.gui/heading 355.0})


(fact "Render speed and height MFD"
      (doseq [s [1 2]]
             (gui-offscreen-render
               (quot 264 s) (quot 264 s)
               (let [gui (make-nuklear-gui-with-font (/ 1.0 s))]
                 (nuklear-dark-style gui)
                 (nuklear-window gui "horizon test window" 0 0 (quot 264 s) (quot 264 s) :widget
                                 (layout-row-dynamic gui (/ 256.0 s) 1)
                                 (speed-height-mfd gui speed-height-settings))
                 (render-nuklear-gui gui (quot 264 s) (quot 264 s))
                 (destroy-nuklear-gui-with-font gui)))
             => (is-image (format "test/clj/sfsim/fixtures/gui/speed-height-%d.png" s) 0.10)))


(def aerodynamic-settings {:sfsim.gui/angle-of-attack 20.0 :sfsim.gui/dynamic-pressure 2500.0 :sfsim.gui/acceleration 9.81})


(fact "Render angle of attack MFD"
      (doseq [s [1 2]]
             (gui-offscreen-render
               (quot 264 s) (quot 264 s)
               (let [gui (make-nuklear-gui-with-font (/ 1.0 s))]
                 (nuklear-dark-style gui)
                 (nuklear-window gui "horizon test window" 0 0 (quot 264 s) (quot 264 s) :widget
                                 (layout-row-dynamic gui (/ 256.0 s) 1)
                                 (aerodynamic-mfd gui aerodynamic-settings))
                 (render-nuklear-gui gui (quot 264 s) (quot 264 s))
                 (destroy-nuklear-gui-with-font gui)))
             => (is-image (format "test/clj/sfsim/fixtures/gui/aerodynamic-%d.png" s) 0.10)))


(def test-scenarios
  {:runway {:longitude-degrees -1.3747
            :latitude-degrees 50.9672
            :height 0.0
            :heading-degrees 90.0
            :speed 0.0
            :camera-pitch-degrees -4
            :date #:sfsim.astro{:year 2026 :month 6 :day 22}
            :ground true
            :orbit false}
   :orbit {:longitude-degrees -1.3747
           :latitude-degrees 50.9672
           :height 260000.0
           :heading-degrees 90.0
           :speed 8000.0
           :camera-pitch-degrees -10
           :date #:sfsim.astro{:year 2026 :month 6 :day 22}
           :ground false
           :orbit true}})


(tabular "Set runway and orbit scenarios"
         (fact
           (let [scenario ?scenario
                 calls    (atom {})
                 state    {:input {:sfsim.input/time-lapse 3.0
                                   :sfsim.input/menu :old-menu
                                   :sfsim.input/controls {:sfsim.input/throttle 1.0}}
                           :physics {:existing :physics-state}
                           :camera {:existing :camera-state}}]
             (with-redefs [physics/get-orientation
                           (fn [domain physics-state]
                               (q/->Quaternion 1 0 0 0))
                           physics/set-domain
                           (fn [physics-state domain]
                             (swap! calls assoc :domain domain)
                             physics-state)
                           physics/set-geographic
                           (fn [physics-state surface planet elevation longitude latitude height heading]
                             (swap! calls assoc :geographic
                                    [surface planet elevation longitude latitude height heading])
                             physics-state)
                           physics/set-julian-date-ut
                           (fn [physics-state julian-date]
                             (swap! calls assoc :julian-date julian-date)
                             physics-state)
                           physics/set-speed
                           (fn [physics-state domain linear-speed angular-speed]
                             (swap! calls assoc :speed [domain linear-speed angular-speed])
                             physics-state)]
               (let [result (set-scenario state :test-surface scenario)]
                 (get-in result [:input :sfsim.input/time-lapse]) => 1
                 (get-in result [:input :sfsim.input/menu]) => nil
                 (get-in result [:input :sfsim.input/controls])
                 => {:sfsim.input/brake false
                     :sfsim.input/parking-brake ?ground
                     :sfsim.input/gear-down ?ground
                     :sfsim.input/aileron 0.0
                     :sfsim.input/elevator 0.0
                     :sfsim.input/rudder 0.0
                     :sfsim.input/throttle 0.0
                     :sfsim.input/air-brake false
                     :sfsim.input/rcs ?orbit
                     :sfsim.input/rcs-roll 0
                     :sfsim.input/rcs-pitch 0
                     :sfsim.input/rcs-yaw 0}
                 (:camera result)
                 => {:existing :camera-state
                     :sfsim.camera/domain (if ?orbit :sfsim.camera/fast :sfsim.camera/slow)
                     :sfsim.camera/target-yaw 0.0
                     :sfsim.camera/target-pitch (to-radians ?camera-pitch)
                     :sfsim.camera/target-roll 0.0
                     :sfsim.camera/target-distance 100.0}
                 (get-in result [:physics :existing]) => :physics-state
                 (get-in result [:physics :sfsim.physics/throttle]) => 0.0
                 (get-in result [:physics :sfsim.physics/air-brake]) => 0.0
                 (get-in result [:physics :sfsim.physics/gear]) => (if ?ground 1.0 0.0)
                 (get-in result [:physics :sfsim.physics/rcs-thrust]) => (vec3 0 0 0)
                 (get-in result [:physics :sfsim.physics/control-surfaces]) => (vec3 0 0 0)
                 (get-in result [:physics :sfsim.physics/brake]) => 0.0
                 @calls
                 => {:domain ?domain
                     :geographic [:test-surface
                                  config/planet-config
                                  (:sfsim.model/elevation config/model-config)
                                  (to-radians (:longitude-degrees scenario))
                                  (to-radians (:latitude-degrees scenario))
                                  (:height scenario)
                                  (to-radians (:heading-degrees scenario))]
                     :julian-date (astro/julian-date (:date scenario))
                     :speed (if ?orbit
                              [:sfsim.physics/orbit (vec3 8000 0 0) (vec3 0 0 0)]
                              [:sfsim.physics/surface (vec3 0 0 0) (vec3 0 0 0)])}))))
         ?scenario                            ?domain                     ?camera-pitch ?ground ?orbit
         (test-scenarios :runway) :sfsim.physics/surface   -4.0         true    false
         (test-scenarios :orbit)  :sfsim.physics/orbit    -10.0        false    true)


(facts "Display flash message"
       (set-flash-message {:sfsim.gui/menu nil} "test message")
       => {:sfsim.gui/message-time 3.0 :sfsim.gui/message-text "test message" :sfsim.gui/menu nil}
       (flash-message-update {:sfsim.gui/message-time 0.0 :sfsim.gui/message-text nil} 0.25)
       => {:sfsim.gui/message-time 0.0 :sfsim.gui/message-text nil}
       (flash-message-update {:sfsim.gui/message-time 0.0 :sfsim.gui/message-text nil :sfsim.gui/menu nil} 0.25)
       => {:sfsim.gui/message-time 0.0 :sfsim.gui/message-text nil :sfsim.gui/menu nil}
       (flash-message-update {:sfsim.gui/message-time 0.0 :sfsim.gui/message-text "test message"} 0.25)
       => {:sfsim.gui/message-time 0.0 :sfsim.gui/message-text nil}
       (flash-message-update {:sfsim.gui/message-time 1.0 :sfsim.gui/message-text "test message"} 0.25)
       => {:sfsim.gui/message-time 0.75 :sfsim.gui/message-text "test message"}
       (flash-message-update {:sfsim.gui/message-time 1.0 :sfsim.gui/message-text "test message" :sfsim.gui/menu nil} 0.25)
       => {:sfsim.gui/message-time 0.75 :sfsim.gui/message-text "test message" :sfsim.gui/menu nil})


(GLFW/glfwTerminate)
