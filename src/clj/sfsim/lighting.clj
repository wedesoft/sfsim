;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de>
;; SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.lighting
    "Shaders and methods for lighting pass"
    (:require
      [comb.template :as template]
      [fastmath.matrix :refer (mulm inverse)]
      [malli.core :as m]
      [sfsim.render :refer (make-program destroy-program setup-shadow-and-opacity-maps uniform-sampler uniform-float uniform-int
                            use-program uniform-matrix4 uniform-vector3 setup-shadow-matrices use-textures) :as render]
      [sfsim.shaders :as shaders]
      [sfsim.atmosphere :as atmosphere]
      [sfsim.matrix :as matrix]
      [sfsim.model :as model]
      [sfsim.clouds :as clouds]
      [sfsim.planet :as planet]
      [sfsim.quaternion :refer (quaternion)]
      [sfsim.texture :as texture]
      [sfsim.util :refer (N N0)]))


(def lighting-data
  (m/schema [:map [:sfsim.render/config render/render-config]
             [:sfsim.planet/config planet/planet-config]
             [:sfsim.opacity/data matrix/shadow-data]
             [:sfsim.clouds/data clouds/cloud-data]
             [:sfsim.atmosphere/luts atmosphere/atmosphere-luts]]))


(def lighting-renderer
  (m/schema [:map [::programs [:map-of :int :int]]
             [::render-config render/render-config]
             [::atmosphere-luts atmosphere/atmosphere-luts]]))


(def geometry-buffers
  (m/schema [:map [:sfsim.model/width N] [:sfsim.model/height N]
             [:sfsim.model/depth texture/texture-2d]
             [:sfsim.model/point-texture texture/texture-2d]
             [:sfsim.model/normal-texture texture/texture-2d]
             [:sfsim.model/diffuse-texture texture/texture-2d]
             [:sfsim.model/metallic-texture texture/texture-2d]
             [:sfsim.model/specular-texture texture/texture-2d]
             [:sfsim.model/emissive-texture texture/texture-2d]]))


(def cloud-render-vars
  (m/schema [:map [:sfsim.render/window-width N] [:sfsim.render/window-height N]
             [:sfsim.render/overlay-width N] [:sfsim.render/overlay-height N]
             [:sfsim.render/overlay-projection matrix/fmat4]
             [:sfsim.render/origin matrix/fvec3] [:sfsim.render/light-direction matrix/fvec3]
             [:sfsim.render/amplification :double]
             [:sfsim.render/camera-to-world matrix/fmat4] [:sfsim.render/camera-to-object matrix/fmat4]
             [:sfsim.render/object-distance :double]]))


(def cloud-geometry
  (m/schema [:map [:sfsim.clouds/points :any] [:sfsim.clouds/distance :any]]))


(defn fragment-lighting
  {:malli/schema [:=> [:cat N0] :string]}
  [num-scene-shadows]
  (template/eval (slurp "resources/shaders/lighting/fragment.glsl") {:num-scene-shadows num-scene-shadows}))


(defn make-lighting-program
  {:malli/schema [:=> [:cat N0 N] :int]}
  [num-scene-shadows num-steps]
  (make-program :sfsim.render/vertex [shaders/vertex-passthrough]
                :sfsim.render/fragment [(fragment-lighting num-scene-shadows) shaders/phong shaders/ray-sphere
                                        atmosphere/attenuation-outer atmosphere/attenuation-point planet/surface-radiance-function
                                        (clouds/overall-shading num-steps (clouds/overall-shading-parameters num-scene-shadows))
                                        (shaders/shadow-lookup "scene_shadow_lookup" "scene_shadow_size")
                                        (shaders/percentage-closer-filtering "average_scene_shadow" "scene_shadow_lookup"
                                                                             "scene_shadow_size" [["sampler2DShadow" "shadow_map"]])
                                        atmosphere/cloud-overlay shaders/desaturate]))


(defn setup-scene-shadows
  {:malli/schema [:=> [:cat :int matrix/shadow-data N0 N0] :nil]}
  [program shadow-data texture-offset num-scene-shadows]
  (let [scene-shadow-size  (:sfsim.opacity/scene-shadow-size shadow-data)]
    (uniform-int program "scene_shadow_size" scene-shadow-size)
    (doseq [i (range num-scene-shadows)]
           (uniform-sampler program (str "scene_shadow_map_" (inc ^long i)) (+ texture-offset i)))))


(defn set-static-lighting-uniforms
  {:malli/schema [:=> [:cat lighting-data :int N0] :nil]}
  [data program num-scene-shadows]
  (let [render-config       (:sfsim.render/config data)
        planet-config       (:sfsim.planet/config data)
        cloud-data          (:sfsim.clouds/data data)
        shadow-data         (:sfsim.opacity/data data)
        atmosphere-luts     (:sfsim.atmosphere/luts data)
        radius              (:sfsim.planet/radius planet-config)
        amplification       (:sfsim.render/amplification render-config)
        albedo              (:sfsim.planet/albedo planet-config)
        cloud-subsampling   (:sfsim.render/cloud-subsampling render-config)
        depth-sigma         (:sfsim.clouds/depth-sigma cloud-data)
        min-depth-exponent  (:sfsim.clouds/min-depth-exponent cloud-data)]
    (use-program program)
    (uniform-sampler program "clouds" 0)
    (uniform-sampler program "dist" 1)
    (atmosphere/setup-atmosphere-uniforms program atmosphere-luts 2 true)
    (setup-scene-shadows program shadow-data 6 num-scene-shadows)
    (setup-shadow-and-opacity-maps program shadow-data (+ num-scene-shadows 6))
    (uniform-float program "albedo" albedo)
    (uniform-float program "amplification" amplification)
    (uniform-float program "radius" radius)
    (uniform-int program "cloud_subsampling" cloud-subsampling)
    (uniform-float program "depth_sigma" depth-sigma)
    (uniform-float program "min_depth_exponent" min-depth-exponent)))


(defn make-lighting-renderer
  {:malli/schema [:=> [:cat lighting-data] lighting-renderer]}
  [data]
  (let [render-config       (:sfsim.render/config data)
        shadow-config       (:sfsim.opacity/data data)
        atmosphere-luts     (:sfsim.atmosphere/luts data)
        num-steps           (:sfsim.opacity/num-steps shadow-config)
        scene-shadow-counts (:sfsim.opacity/scene-shadow-counts shadow-config)
        programs            (zipmap scene-shadow-counts (mapv #(make-lighting-program % num-steps) scene-shadow-counts))]
    (doseq [[num-scene-shadows program] programs]
           (set-static-lighting-uniforms data program num-scene-shadows))
    {::programs programs
     ::render-config render-config
     ::atmosphere-luts atmosphere-luts}))


(defn destroy-lighting-renderer
  {:malli/schema [:=> [:cat lighting-renderer] :nil]}
  [renderer]
  (doseq [program (vals (::programs renderer))]
    (destroy-program program)))


(defn set-dynamic-lighting-uniforms
  {:malli/schema [:=> [:cat lighting-renderer N N matrix/fvec3 quaternion matrix/fvec3 render/render-vars
                       cloud-render-vars planet/shadow-vars cloud-geometry :any
                       [:sequential model/scene-shadow] :double :double] :nil]}
  [lighting-renderer width height camera-position camera-orientation light-direction planet-render-vars
   cloud-render-vars shadow-vars cloud-geometry clouds object-shadows tint desaturation]
  (let [program           ((::programs lighting-renderer) (count object-shadows))
        atmosphere-luts   (::atmosphere-luts lighting-renderer)
        camera-to-world   (matrix/transformation-matrix (matrix/quaternion->matrix camera-orientation) camera-position)
        z-far             (:sfsim.render/z-far planet-render-vars)
        overlay-width     (:sfsim.render/overlay-width cloud-render-vars)
        overlay-height    (:sfsim.render/overlay-height cloud-render-vars)
        opacity-step      (:sfsim.opacity/opacity-step shadow-vars)
        num-scene-shadows (count object-shadows)]
    (setup-shadow-matrices program shadow-vars)
    (uniform-int program "width" width)
    (uniform-int program "height" height)
    (uniform-matrix4 program "camera_to_world" camera-to-world)
    (uniform-matrix4 program "world_to_camera" (inverse camera-to-world))
    (uniform-vector3 program "origin" camera-position)
    (uniform-vector3 program "light_direction" light-direction)
    (uniform-float program "z_far" z-far)
    (uniform-int program "overlay_width" overlay-width)
    (uniform-int program "overlay_height" overlay-height)
    (uniform-float program "opacity_step" opacity-step)
    (uniform-float program "tint" tint)
    (uniform-float program "desaturation" desaturation)
    (doseq [i (range num-scene-shadows)]
           (let [matrices         (:sfsim.model/matrices (nth object-shadows i))
                 world-to-object  (:sfsim.matrix/world-to-object matrices)
                 object-to-shadow (:sfsim.matrix/object-to-shadow-map matrices)
                 camera-to-shadow (mulm object-to-shadow (mulm world-to-object camera-to-world))]
             (uniform-matrix4 program (str "camera_to_shadow_map_" (inc ^long i)) camera-to-shadow)))
    (use-textures {0 clouds
                   1 (:sfsim.clouds/distance cloud-geometry)
                   2 (:sfsim.atmosphere/transmittance atmosphere-luts)
                   3 (:sfsim.atmosphere/scatter atmosphere-luts)
                   4 (:sfsim.atmosphere/mie atmosphere-luts)
                   5 (:sfsim.atmosphere/surface-radiance atmosphere-luts)})
    (use-textures (zipmap (drop 6 (range))
                          (map :sfsim.model/shadows object-shadows)))
    (use-textures (zipmap (drop (+ num-scene-shadows 6) (range))
                          (concat (:sfsim.opacity/shadows shadow-vars)
                                  (:sfsim.opacity/opacities shadow-vars))))))


(defn render-lighting
  {:malli/schema [:=> [:cat lighting-renderer N N geometry-buffers matrix/shadow-data matrix/fvec3 quaternion
                       matrix/fvec3 render/render-vars cloud-render-vars planet/shadow-vars cloud-geometry :any
                       [:sequential model/scene-shadow] :boolean] :nil]}
  [lighting-renderer width height geometry-buffers shadow-config camera-position camera-orientation
   light-direction planet-render-vars cloud-render-vars shadow-vars cloud-geometry clouds object-shadows
   darken]
  (let [program           ((::programs lighting-renderer) (count object-shadows))
        render-config     (::render-config lighting-renderer)
        num-steps         (:sfsim.opacity/num-steps shadow-config)
        num-scene-shadows (count object-shadows)
        tint              (if darken (:sfsim.render/tint render-config) 0.0)
        desaturation      (if darken (:sfsim.render/desaturation render-config) 0.0)]
    (model/render-lighting geometry-buffers program (+ num-scene-shadows 4 2 (* 2 num-steps))
                           (set-dynamic-lighting-uniforms lighting-renderer width height camera-position
                                                          camera-orientation light-direction
                                                          planet-render-vars cloud-render-vars shadow-vars
                                                          cloud-geometry clouds object-shadows tint desaturation))))
