;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de>
;; SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.t-planet
  (:require
    [clojure.math :refer (PI exp pow to-radians)]
    [comb.template :as template]
    [fastmath.matrix :refer (eye diagonal inverse mulm rotation-matrix-3d-x rotation-matrix-3d-z)]
    [fastmath.vector :refer (vec3 vec4 dot mag normalize)]
    [malli.dev.pretty :as pretty]
    [malli.instrument :as mi]
    [midje.sweet :refer :all]
    [sfsim.atmosphere :as atmosphere]
    [sfsim.clouds :as clouds]
    [sfsim.conftest :refer (is-image roughly-vector)]
    [sfsim.image :refer :all]
    [sfsim.interpolate :refer :all]
    [sfsim.model :refer (make-geometry-buffers destroy-geometry-buffers render-geometry render-lighting)]
    [sfsim.matrix :refer :all :as matrix]
    [sfsim.lighting :as lighting]
    [sfsim.planet :refer :all :as planet]
    [sfsim.quaternion :as q]
    [sfsim.render :refer :all]
    [sfsim.shaders :as shaders]
    [sfsim.texture :refer :all]
    [sfsim.util :refer :all])
  (:import
    (clojure.lang
      Keyword)
    (org.lwjgl.opengl
      GL11 GL30)
    (org.lwjgl.glfw
      GLFW)))


(mi/collect! {:ns (all-ns)})
(mi/instrument! {:report (pretty/thrower)})

(GLFW/glfwInit)

(def radius 6378000.0)
(def max-height 100000.0)
(def ray-steps 10)
(def size 12)


(def earth
  #:sfsim.sphere{:centre (vec3 0 0 0)
                 :radius radius
                 :sfsim.atmosphere/height max-height
                 :sfsim.atmosphere/brightness (vec3 0.3 0.3 0.3)})


(def vertex-white
"#version 450 core
in vec3 point;
void main()
{
  gl_Position = vec4(point, 1);
}")


(def fragment-white
"#version 450 core
out vec3 fragColor;
void main()
{
  fragColor = vec3(1, 1, 1);
}")


(fact "Use vertex data to draw a quad"
      (offscreen-render 256 256
                        (let [indices   [0 1 3 2]
                              vertices  [-0.5 -0.5 0.5
                                         +0.5 -0.5 0.5
                                         -0.5  0.5 0.5
                                         +0.5  0.5 0.5]
                              program   (make-program :sfsim.render/vertex [vertex-white]
                                                      :sfsim.render/fragment [fragment-white])
                              variables ["point" 3 "surfacecoord" 2 "colorcoord" 2]
                              vao       (make-vertex-array-object program indices vertices variables)]
                          (clear (vec3 0 0 0))
                          (use-program program)
                          (raster-lines (render-quads vao))
                          (destroy-vertex-array-object vao)
                          (destroy-program program))) => (is-image "test/clj/sfsim/fixtures/planet/quad.png" 2.0))


(tabular "Tessellation control shader to control outer tessellation of quad using a uniform integer"
         (fact
           (offscreen-render 256 256
                             (let [indices     [0 1 3 2]
                                   vertices    [-0.5 -0.5 0.5 0.25 0.25 0.0 0.0,
                                                +0.5 -0.5 0.5 0.75 0.25 0.0 0.0,
                                                -0.5  0.5 0.5 0.25 0.75 0.0 0.0,
                                                +0.5  0.5 0.5 0.75 0.75 0.0 0.0]
                                   program     (make-program :sfsim.render/vertex [vertex-planet]
                                                             :sfsim.render/tess-control [tess-control-planet]
                                                             :sfsim.render/tess-evaluation [(tess-evaluation-planet 0)]
                                                             :sfsim.render/geometry [(geometry-planet-shading 0)]
                                                             :sfsim.render/fragment [fragment-white])
                                   variables   ["point" 3 "surfacecoord" 2 "colorcoord" 2]
                                   vao         (make-vertex-array-object program indices vertices variables)
                                   data        [-0.5 -0.5 0.5, 0.5 -0.5 0.5, -0.5  0.5 0.5, 0.5  0.5 0.5]
                                   surface     (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                                       #:sfsim.image{:width 2 :height 2 :data (float-array data) :channels 3})]
                               (clear (vec3 0 0 0))
                               (use-program program)
                               (uniform-sampler program "surface" 0)
                               (uniform-sampler program "height_tilesize" 2)
                               (uniform-sampler program "color_tilesize" 2)
                               (uniform-int program "inner_detail" 4)
                               (uniform-int program "up_detail" ?up)
                               (uniform-int program "left_detail" ?left)
                               (uniform-int program "down_detail" ?down)
                               (uniform-int program "right_detail" ?right)
                               (uniform-matrix4 program "tile_to_camera" (eye 4))
                               (uniform-vector3 program "tile_center" (vec3 0 0 0))
                               (uniform-matrix4 program "projection" (eye 4))
                               (uniform-float program "z_near" 0.0)
                               (use-textures {0 surface})
                               (raster-lines (render-patches vao))
                               (destroy-texture surface)
                               (destroy-vertex-array-object vao)
                               (destroy-program program))) => (is-image ?result 1.0))
         ?up ?left ?down ?right ?result
         4   4     4     4      "test/clj/sfsim/fixtures/planet/tessellation.png"
         4   2     2     2      "test/clj/sfsim/fixtures/planet/tessellation-0.png"
         2   4     2     2      "test/clj/sfsim/fixtures/planet/tessellation-1.png"
         2   2     4     2      "test/clj/sfsim/fixtures/planet/tessellation-2.png"
         2   2     2     4      "test/clj/sfsim/fixtures/planet/tessellation-3.png")


(def texture-coordinates-probe
  (template/fn [selector]
    "#version 450 core
in GEO_OUT
{
  vec2 colorcoord;
  vec3 point;
  vec4 camera_point;
} frag_in;
out vec3 fragColor;
void main()
{
  fragColor.rg = <%= selector %>;
  fragColor.b = 0;
}"))


(tabular "Test color texture coordinates"
         (fact
           (offscreen-render 256 256
                             (let [indices     [0 1 3 2]
                                   vertices    [-0.5 -0.5 0.5 0.25 0.25 0.25 0.25,
                                                +0.5 -0.5 0.5 0.75 0.25 0.75 0.25,
                                                -0.5  0.5 0.5 0.25 0.75 0.25 0.75,
                                                +0.5  0.5 0.5 0.75 0.75 0.75 0.75]
                                   program     (make-program :sfsim.render/vertex [vertex-planet]
                                                             :sfsim.render/tess-control [tess-control-planet]
                                                             :sfsim.render/tess-evaluation [(tess-evaluation-planet 0)]
                                                             :sfsim.render/geometry [(geometry-planet-shading 0)]
                                                             :sfsim.render/fragment [(texture-coordinates-probe ?selector)])
                                   variables   ["point" 3 "surfacecoord" 2 "colorcoord" 2]
                                   vao         (make-vertex-array-object program indices vertices variables)
                                   data        (map #(* % ?scale) [-0.5 -0.5 0.5, 0.5 -0.5 0.5, -0.5  0.5 0.5, 0.5  0.5 0.5])
                                   surface     (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                                       #:sfsim.image{:width 2 :height 2 :data (float-array data) :channels 3})]
                               (clear (vec3 0 0 0))
                               (use-program program)
                               (uniform-sampler program "surface" 0)
                               (uniform-sampler program "height_tilesize" 2)
                               (uniform-sampler program "color_tilesize" 2)
                               (uniform-int program "up_detail" 4)
                               (uniform-int program "left_detail" 4)
                               (uniform-int program "down_detail" 4)
                               (uniform-int program "right_detail" 4)
                               (uniform-matrix4 program "tile_to_camera" (eye 4))
                               (uniform-vector3 program "tile_center" (vec3 0 0 0))
                               (uniform-matrix4 program "projection" (eye 4))
                               (uniform-float program "z_near" 0.5)
                               (use-textures {0 surface})
                               (render-patches vao)
                               (destroy-texture surface)
                               (destroy-vertex-array-object vao)
                               (destroy-program program))) => (is-image ?result 0.04))
         ?selector                            ?scale ?result
         "frag_in.colorcoord"                 1.0    "test/clj/sfsim/fixtures/planet/color-coords.png"
         "frag_in.point.xy + vec2(0.5, 0.5)"  1.0    "test/clj/sfsim/fixtures/planet/point.png"
         "frag_in.point.xy + vec2(0.5, 0.5)"  1.1    "test/clj/sfsim/fixtures/planet/scaled-point.png")


(fact "Apply transformation to points in tessellation evaluation shader"
      (offscreen-render 256 256
                        (let [indices     [0 1 3 2]
                              vertices    [-0.6 -0.5 0.5 0.25 0.25 0.0 0.0
                                           +0.4 -0.5 0.5 0.75 0.25 0.0 0.0
                                           -0.6  0.5 0.5 0.25 0.75 0.0 0.0
                                           +0.4  0.5 0.5 0.75 0.75 0.0 0.0]
                              program     (make-program :sfsim.render/vertex [vertex-planet]
                                                        :sfsim.render/tess-control [tess-control-planet]
                                                        :sfsim.render/tess-evaluation [(tess-evaluation-planet 0)]
                                                        :sfsim.render/geometry [(geometry-planet-shading 0)]
                                                        :sfsim.render/fragment [fragment-white])
                              variables   ["point" 3 "surfacecoord" 2 "colorcoord" 2]
                              data        [-0.6 -0.5 0.5, 0.4 -0.5 0.5, -0.6  0.5 0.5, 0.4  0.5 0.5]
                              vao         (make-vertex-array-object program indices vertices variables)
                              surface     (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                                  #:sfsim.image{:width 2 :height 2 :data (float-array data)
                                                                                :channels 3})]
                          (clear (vec3 0 0 0))
                          (use-program program)
                          (uniform-sampler program "surface" 0)
                          (uniform-sampler program "height_tilesize" 2)
                          (uniform-sampler program "color_tilesize" 2)
                          (uniform-int program "inner_detail" 4)
                          (uniform-int program "up_detail" 4)
                          (uniform-int program "left_detail" 4)
                          (uniform-int program "down_detail" 4)
                          (uniform-int program "right_detail" 4)
                          (uniform-matrix4 program "tile_to_camera" (transformation-matrix (eye 3) (vec3 0.1 0 0)))
                          (uniform-vector3 program "tile_center" (vec3 0 0 0))
                          (uniform-matrix4 program "projection" (eye 4))
                          (uniform-float program "z_near" 0.0)
                          (use-textures {0 surface})
                          (raster-lines (render-patches vao))
                          (destroy-texture surface)
                          (destroy-vertex-array-object vao)
                          (destroy-program program)))
      => (is-image "test/clj/sfsim/fixtures/planet/tessellation.png" 1.0))


(fact "Apply projection matrix to points in tessellation evaluation shader"
      (offscreen-render 256 256
                        (let [indices     [0 1 3 2]
                              vertices    [-0.5 -0.5 0.0 0.25 0.25 0.0 0.0
                                           +0.5 -0.5 0.0 0.75 0.25 0.0 0.0
                                           -0.5  0.5 0.0 0.25 0.75 0.0 0.0
                                           +0.5  0.5 0.0 0.75 0.75 0.0 0.0]
                              program     (make-program :sfsim.render/vertex [vertex-planet]
                                                        :sfsim.render/tess-control [tess-control-planet]
                                                        :sfsim.render/tess-evaluation [(tess-evaluation-planet 0)]
                                                        :sfsim.render/geometry [(geometry-planet-shading 0)]
                                                        :sfsim.render/fragment [fragment-white])
                              variables   ["point" 3 "surfacecoord" 2 "colorcoord" 2]
                              vao         (make-vertex-array-object program indices vertices variables)
                              data        [-0.5 -0.5 0.0, 0.5 -0.5 0.0, -0.5  0.5 0.0, 0.5  0.5 0.0]
                              surface     (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                                  #:sfsim.image{:width 2 :height 2 :data (float-array data)
                                                                                :channels 3})]
                          (clear (vec3 0 0 0))
                          (use-program program)
                          (uniform-sampler program "surface" 0)
                          (uniform-sampler program "height_tilesize" 2)
                          (uniform-sampler program "color_tilesize" 2)
                          (uniform-int program "inner_detail" 4)
                          (uniform-int program "up_detail" 4)
                          (uniform-int program "left_detail" 4)
                          (uniform-int program "down_detail" 4)
                          (uniform-int program "right_detail" 4)
                          (uniform-float program "z_near" 0.0)
                          (uniform-matrix4 program "tile_to_camera" (transformation-matrix (eye 3) (vec3 0 0 -2)))
                          (uniform-vector3 program "tile_center" (vec3 0 0 0))
                          (uniform-matrix4 program "projection" (projection-matrix 256 256 1.0 3.0 (/ PI 3)))
                          (uniform-float program "z_near" 0.0)
                          (use-textures {0 surface})
                          (raster-lines (render-patches vao))
                          (destroy-texture surface)
                          (destroy-vertex-array-object vao)
                          (destroy-program program)))
      => (is-image "test/clj/sfsim/fixtures/planet/projection.png" 0.9))


(fact "Scale vertex coordinates using given height field"
      (offscreen-render 256 256
                        (let [indices     [0 1 3 2]
                              vertices    [-0.5 -0.5 0.5 0.25 0.25 0.0 0.0
                                           +0.5 -0.5 0.5 0.75 0.25 0.0 0.0
                                           -0.5  0.5 0.5 0.25 0.75 0.0 0.0
                                           +0.5  0.5 0.5 0.75 0.75 0.0 0.0]
                              program     (make-program :sfsim.render/vertex [vertex-planet]
                                                        :sfsim.render/tess-control [tess-control-planet]
                                                        :sfsim.render/tess-evaluation [(tess-evaluation-planet 0)]
                                                        :sfsim.render/geometry [(geometry-planet-shading 0)]
                                                        :sfsim.render/fragment [fragment-white])
                              variables   ["point" 3 "surfacecoord" 2 "colorcoord" 2]
                              vao         (make-vertex-array-object program indices vertices variables)
                              data        [-0.25 -0.25 0.25, 0.5 -0.5 0.5, -0.75 0.75 0.75, 1.0 1.0 1.0]
                              surface     (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                                  #:sfsim.image{:width 2 :height 2 :data (float-array data)
                                                                                :channels 3})]
                          (clear (vec3 0 0 0))
                          (use-program program)
                          (uniform-sampler program "surface" 0)
                          (uniform-sampler program "height_tilesize" 2)
                          (uniform-sampler program "color_tilesize" 2)
                          (uniform-int program "inner_detail" 4)
                          (uniform-int program "up_detail" 4)
                          (uniform-int program "left_detail" 4)
                          (uniform-int program "down_detail" 4)
                          (uniform-int program "right_detail" 4)
                          (uniform-matrix4 program "tile_to_camera" (eye 4))
                          (uniform-vector3 program "tile_center" (vec3 0 0 0))
                          (uniform-matrix4 program "projection" (eye 4))
                          (uniform-float program "z_near" 0.0)
                          (use-textures {0 surface})
                          (raster-lines (render-patches vao))
                          (destroy-texture surface)
                          (destroy-vertex-array-object vao)
                          (destroy-program program)))
      => (is-image "test/clj/sfsim/fixtures/planet/heightfield.png" 1.6))


(defn ray-scatter
  [x view-direction light-direction above-horizon]
  (let [value (* (pow (max (dot view-direction light-direction) 0.0) 10) (exp (/ (- radius (mag x)) 5500.0)))]
    (vec3 value value value)))


(def surface-radiance-earth (partial atmosphere/surface-radiance earth ray-scatter ray-steps))
(def surface-radiance-space-earth (atmosphere/surface-radiance-space earth [size size]))
(def S (pack-matrices (make-lookup-table surface-radiance-earth surface-radiance-space-earth)))


(defn surface-radiance-shader-test
  [setup probe & shaders]
  (fn [uniforms args]
    (with-invisible-window
      (let [indices          [0 1 3 2]
            vertices         [-1.0 -1.0 0.5, 1.0 -1.0 0.5, -1.0 1.0 0.5, 1.0 1.0 0.5]
            surface-radiance (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                     #:sfsim.image{:width size :height size :data S :channels 3})
            program          (make-program :sfsim.render/vertex [shaders/vertex-passthrough]
                                           :sfsim.render/fragment (conj shaders (apply probe args)))
            vao              (make-vertex-array-object program indices vertices ["point" 3])
            tex              (texture-render-color
                               1 1 true
                               (use-program program)
                               (uniform-sampler program "surface_radiance" 0)
                               (apply setup program uniforms)
                               (use-textures {0 surface-radiance})
                               (render-quads vao))
            img           (rgb-texture->vectors3 tex)]
        (destroy-texture tex)
        (destroy-texture surface-radiance)
        (destroy-vertex-array-object vao)
        (destroy-program program)
        (get-vector3 img 0 0)))))


(def surface-radiance-probe
  (template/fn [px py pz lx ly lz]
    "#version 450 core
out vec3 fragColor;
vec3 surface_radiance_function(vec3 point, vec3 light_direction);
void main()
{
  vec3 point = vec3(<%= px %>, <%= py %>, <%= pz %>);
  vec3 light_direction = vec3(<%= lx %>, <%= ly %>, <%= lz %>);
  fragColor = surface_radiance_function(point, light_direction);
}"))


(def surface-radiance-test
  (surface-radiance-shader-test
    (fn [program radius max-height size]
      (uniform-float program "radius" radius)
      (uniform-float program "max_height" max-height)
      (uniform-int program "surface_sun_elevation_size" size)
      (uniform-int program "surface_height_size" size))
    surface-radiance-probe surface-radiance-function shaders/surface-radiance-forward shaders/interpolate-2d
    shaders/height-to-index shaders/horizon-distance shaders/sun-elevation-to-index shaders/convert-2d-index))


(tabular "Shader function to determine ambient light scattered by the atmosphere"
         (fact ((surface-radiance-test [radius max-height size] [?x ?y ?z ?lx ?ly ?lz]) 0) => (roughly ?value 1e-3))
         ?x ?y ?z              ?lx ?ly ?lz ?value
         0  0  radius          0   0   1   0.770411
         0  0  radius          1   0   0   0.095782
         0  0  (+ radius 1000) 0   0   1   0.639491)


(def fake-transmittance
"#version 450 core
vec3 transmittance_track(vec3 p, vec3 q)
{
  float dist = distance(p, q);
  if (dist < 150) return vec3(1, 1, 1);
  if (dist < 150000) return vec3(0.5, 0.5, 0.5);
  return vec3(0, 0, 0);
}")


(def fake-ray-scatter
"#version 450 core
uniform vec3 scatter;
vec3 ray_scatter_track(vec3 light_direction, vec3 p, vec3 q)
{
  return scatter;
}
vec3 ray_scatter_outer(vec3 light_direction, vec3 point, vec3 direction)
{
  return scatter;
}")


(def fake-attenuation
"#version 450 core
uniform float amplification;
vec3 transmittance_track(vec3 p, vec3 q);
vec3 ray_scatter_track(vec3 light_direction, vec3 p, vec3 q);
vec4 attenuate(vec3 light_direction, vec3 start, vec3 point, vec4 incoming)
{
  vec3 transmittance = transmittance_track(start, point);
  vec3 in_scatter = ray_scatter_track(light_direction, start, point) * amplification;
  return vec4(incoming.rgb * transmittance + in_scatter * incoming.a, incoming.a);
}")


(def cloud-overlay-mock
"#version 450 core
uniform float clouds;
vec4 cloud_overlay(float depth)
{
  return vec4(clouds, clouds, clouds, clouds);
}")


(def planet-and-cloud-shadows-mock
"#version 450 core
uniform float shadow;
float planet_and_cloud_shadows(vec4 point)
{
  return shadow;
}")


(def land-noise-mock
"#version 450 core
uniform float land_noise_value;
float land_noise(vec3 point)
{
  return land_noise_value;
}")


(def planet-indices [0 1 3 2])


(def planet-vertices
  [-0.5 -0.5 0.5 0.25 0.25 0.5 0.5
   +0.5 -0.5 0.5 0.75 0.25 0.5 0.5
   -0.5  0.5 0.5 0.25 0.75 0.5 0.5
   +0.5  0.5 0.5 0.75 0.75 0.5 0.5])


(def vertex-geometry-planet-mock
"#version 450 core
uniform mat4 camera_to_world;
in vec3 point;
in vec2 colorcoord;
uniform float distance;
out GEO_OUT
{
  vec2 colorcoord;
  vec3 point;
  vec4 camera_point;
} vs_out;
void main()
{
  vs_out.colorcoord = colorcoord;
  vec4 camera_point = vec4(point.xy * distance, -distance, 1);
  vs_out.camera_point = camera_point;
  vs_out.point = (camera_to_world * camera_point).xyz;
  gl_Position = vec4(point, 1);
}")


(defn make-planet-geometry-textures
  [program colors nx ny nz water]
  (let [day-night     (make-rgb-texture-array :sfsim.texture/linear :sfsim.texture/clamp
                                              [(slurp-image (str "test/clj/sfsim/fixtures/planet/" colors ".png"))
                                               (slurp-image (str "test/clj/sfsim/fixtures/planet/night.png"))])
        normals       (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                              #:sfsim.image{:width 2 :height 2
                                                            :data (float-array (flatten (repeat 4 [nx ny nz])))
                                                            :channels 3})
        water         (make-ubyte-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                             #:sfsim.image{:width 2 :height 2 :data (byte-array (repeat 8 water)) :channels 1})]
    (use-program program)
    (uniform-sampler program "day_night" 0)
    (uniform-sampler program "normals" 1)
    (uniform-sampler program "water" 2)
    {0 day-night 1 normals 2 water}))


(defn make-lighting-textures
  [program tr tg tb ar ag ab scatter size]
  (let [transmittance (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                              #:sfsim.image{:width size :height size
                                                            :data (float-array (flatten (repeat (* size size) [tr tg tb])))
                                                            :channels 3})
        radiance      (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                              #:sfsim.image{:width size :height size
                                                            :data (float-array (flatten (repeat (* size size) [ar ag ab])))
                                                            :channels 3})
        ray-scatter   (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                              #:sfsim.image{:width (* size size) :height (* size size)
                                                            :data (float-array (repeat (* size size size size 3) scatter))
                                                            :channels 3})]
    (use-program program)
    (uniform-sampler program "transmittance" 0)
    (uniform-sampler program "surface_radiance" 1)
    (uniform-sampler program "ray_scatter" 2)
    {0 transmittance 1 radiance 2 ray-scatter}))


(defn setup-planet-geometry-uniforms
  [program camera-to-world distance reflectivity specular land-noise lx ly lz]
  (let [world-to-camera (inverse camera-to-world)]
    (clear)
    (use-program program)
    (uniform-float program "distance" (double distance))
    (uniform-matrix4 program "world_to_camera" world-to-camera)
    (uniform-matrix4 program "camera_to_world" camera-to-world)
    (uniform-vector3 program "light_direction" (vec3 lx ly lz))
    (uniform-float program "water_threshold" 0.5)
    (uniform-vector3 program "water_color" (vec3 0.09 0.11 0.34))
    (uniform-float program "reflectivity" reflectivity)
    (uniform-float program "specular" specular)
    (uniform-float program "land_noise_value" land-noise)
    (uniform-float program "land_noise_scale" 1.0)
    (uniform-float program "land_noise_strength" 0.5)
    (uniform-float program "dawn_start" -0.05)
    (uniform-float program "dawn_end" 0.05)))


(defn setup-lighting-uniforms
  [program camera-to-world radius albedo amplification shadow dist lx ly lz scatter clouds size]
  (uniform-int program "height_size" size)
  (uniform-int program "elevation_size" size)
  (uniform-int program "light_elevation_size" size)
  (uniform-int program "heading_size" size)
  (uniform-int program "transmittance_height_size" size)
  (uniform-int program "transmittance_elevation_size" size)
  (uniform-int program "surface_height_size" size)
  (uniform-int program "surface_sun_elevation_size" size)
  (uniform-vector3 program "scatter" (vec3 0 0 0))
  (uniform-float program "albedo" albedo)
  (uniform-float program "amplification" amplification)
  (uniform-float program "specular" 100.0)
  (uniform-float program "shadow" shadow)
  (uniform-float program "clouds" clouds)
  (uniform-float program "radius" radius)
  (uniform-float program "max_height" 100000.0)
  (uniform-vector3 program "origin" (vec3 0 0 (+ radius dist)))
  (uniform-matrix4 program "camera_to_world" camera-to-world)
  (uniform-vector3 program "light_direction" (normalize (vec3 lx ly lz)))
  (uniform-vector3 program "scatter" (vec3 scatter scatter scatter))
  (uniform-float program "desaturation" 0.0)
  (uniform-float program "tint" 0.0))


(defn make-lighting-program
  []
  (make-program :sfsim.render/vertex [shaders/vertex-passthrough]
                :sfsim.render/fragment [(lighting/fragment-lighting 0) shaders/phong shaders/ray-shell
                                        fake-attenuation fake-transmittance fake-ray-scatter planet-and-cloud-shadows-mock
                                        atmosphere/transmittance-point surface-radiance-function cloud-overlay-mock
                                        shaders/is-above-horizon shaders/limit-interval shaders/desaturate
                                        (last atmosphere/attenuation-point)
                                        (last atmosphere/attenuation-outer)
                                        (last (clouds/environmental-shading 3)) (last (clouds/overall-shading 3 []))
                                        (last atmosphere/attenuation-track)]))


(defn make-planet-geometry-program
  [overlay]
  (make-program :sfsim.render/vertex [vertex-geometry-planet-mock]
                :sfsim.render/fragment [(last (fragment-planet-geometry true overlay)) overlay-shader land-noise-mock shaders/remap]))


(defn make-planet-vertex-array-object
  [geometry-program]
  (let [variables ["point" 3 "colorcoord" 2 "surfacecoord" 2] ]
    (make-vertex-array-object geometry-program planet-indices planet-vertices variables)))


(tabular "Render geometry and lighting of planet surface"
         (fact
           (with-invisible-window
             (let [geometry-program  (make-planet-geometry-program false)
                   vao               (make-planet-vertex-array-object geometry-program)
                   camera-to-world   (transformation-matrix (eye 3) (vec3 0 0 (+ radius ?dist)))
                   geometry-buffers  (make-geometry-buffers 256 256)
                   planet-textures   (make-planet-geometry-textures geometry-program ?colors ?nx ?ny ?nz ?water)
                   lighting-program  (make-lighting-program)
                   lighting-textures (make-lighting-textures lighting-program ?tr ?tg ?tb ?ar ?ag ?ab ?s 7)]
               (render-geometry geometry-buffers
                                (setup-planet-geometry-uniforms geometry-program camera-to-world ?dist ?refl 1000.0
                                                                ?lnoise ?lx ?ly ?lz)
                                (use-textures planet-textures)
                                (render-quads vao))
               (render-to-image 256 256 false
                                (render-lighting geometry-buffers lighting-program (count lighting-textures)
                                                 (setup-lighting-uniforms lighting-program camera-to-world radius ?alb
                                                                          ?a ?shd ?dist ?lx ?ly ?lz ?s ?clouds size)
                                                 (use-textures lighting-textures)))
               => (is-image (str "test/clj/sfsim/fixtures/planet/" ?result ".png") 0.33)
               (destroy-program lighting-program)
               (destroy-geometry-buffers geometry-buffers)
               (doseq [tex (vals planet-textures)] (destroy-texture tex))
               (doseq [tex (vals lighting-textures)] (destroy-texture tex))
               (destroy-vertex-array-object vao)
               (destroy-program geometry-program))))
         ?colors   ?alb ?a  ?tr ?tg ?tb ?ar ?ag ?ab ?water ?dist ?s  ?refl ?lnoise ?clouds ?shd ?lx ?ly ?lz ?nx ?ny ?nz ?result
         "white"   PI   1.0  1   1   1   0   0   0     0      100 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "fragment"
         "pattern" PI   1.0  1   1   1   0   0   0     0      100 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "colors"
         "white"   PI   1.0  1   1   1   0   0   0     0      100 0   0.0   0.0     0.0     1.0  0   0   1   0.8 0   0.6 "normal"
         "white"   0.9  1.0  1   1   1   0   0   0     0      100 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "albedo"
         "white"   0.9  2.0  1   1   1   0   0   0     0      100 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "amplify"
         "white"   PI   1.0  1   0   0   0   0   0     0      100 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "transmit"
         "pattern" PI   1.0  1   1   1   0.2 0.3 0.5   0      100 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "ambient"
         "white"   PI   1.0  1   1   1   0   0   0   220      100 0   0.0   0.0     0.0     1.0  0   0   1   0   0   0   "water"
         "white"   PI   1.0  1   1   1   0   0   0   255      100 0   0.5   0.0     0.0     1.0  0   0   1   0   0   1   "reflection1"
         "white"   PI   1.0  1   1   1   0   0   0   255      100 0   0.5   0.0     0.0     1.0  0   0.6 0.8 0   0   1   "reflection2"
         "pattern" PI   1.0  1   1   1   0   0   0   255      100 0   0.5   0.0     0.0     1.0  0   0  -1   0   0   1   "nightlights"
         "white"   PI   1.0  1   1   1   0   0   0     0    10000 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "absorption"
         "white"   PI   1.0  1   1   1   0   0   0     0   200000 0   0.0   0.0     0.0     1.0  0   0   1   0   0   1   "absorption"
         "white"   PI   0.5  1   1   1   0   0   0     0      100 0.5 0.0   0.0     0.0     1.0  0   0   1   0   0   1   "scatter"
         "pattern" PI   1.0  1   1   1   0   0   0     0      100 0   0.0   0.0     0.5     1.0  0   0   1   0   0   1   "clouds"
         "pattern" PI   1.0  1   1   1   0   0   0     0      100 0   0.0   0.0     0.0     0.5  0   0   1   0   0   1   "shadow"
         "white"   PI   1.0  1   1   1   0   0   0     0      100 0   0.0   1.0     0.0     1.0  0   0   1   0   0   1   "noise")


(tabular "Render overlay on planet surface"
         (fact
           (with-invisible-window
             (let [geometry-program  (make-planet-geometry-program ?overlay)
                   vao               (make-planet-vertex-array-object geometry-program)
                   camera-to-world   (transformation-matrix (eye 3)
                                                            (vec3 0 0 (+ radius ?dist)))
                   geometry-buffers  (make-geometry-buffers 256 256)
                   planet-textures   (make-planet-geometry-textures geometry-program ?colors ?nx ?ny ?nz 0)
                   diffuse-image     (slurp-image (str "test/clj/sfsim/fixtures/planet/" ?diffuse ".png"))
                   normal-image      (slurp-image (str "test/clj/sfsim/fixtures/planet/" ?normal ".png"))
                   markings-image    (slurp-image (str "test/clj/sfsim/fixtures/planet/" ?markings ".png"))
                   overlay           {:sfsim.planet/overlay-to-world
                                      (reduce mulm [(rotation-matrix (rotation-matrix-3d-x (to-radians ?rot-x)))
                                                    (rotation-matrix (rotation-matrix-3d-z (to-radians ?rot-z)))
                                                    (translation-matrix (vec3 -1675 -1675 radius))])
                                      :sfsim.planet/overlay-dx ?dx
                                      :sfsim.planet/overlay-dy ?dy
                                      :sfsim.planet/diffuse-tex (make-rgb-texture :sfsim.texture/linear :sfsim.texture/repeat
                                                                                  diffuse-image)
                                      :sfsim.planet/normal-tex (make-rgb-texture :sfsim.texture/linear :sfsim.texture/repeat
                                                                                 normal-image)
                                      :sfsim.planet/markings-tex (make-rgb-texture :sfsim.texture/nearest :sfsim.texture/clamp
                                                                                   markings-image)}
                   lighting-program  (make-lighting-program)
                   lighting-textures (make-lighting-textures lighting-program 1 1 1 0 0 0 ?s 7)]
               (render-geometry geometry-buffers
                                (setup-planet-geometry-uniforms geometry-program camera-to-world ?dist 0.0 1000.0
                                                                0.0 ?lx ?ly ?lz)
                                (setup-overlay-uniforms geometry-program overlay camera-to-world 3)
                                (use-textures planet-textures)
                                (render-quads vao))
               (render-to-image 256 256 false
                                (render-lighting geometry-buffers lighting-program (count lighting-textures)
                                                 (setup-lighting-uniforms lighting-program camera-to-world radius ?alb
                                                                          1.0 1.0 ?dist ?lx ?ly ?lz ?s 0.0 size)
                                                 (use-textures lighting-textures)))
               => (is-image (str "test/clj/sfsim/fixtures/planet/" ?result ".png") 0.33)
               (destroy-program lighting-program)
               (destroy-geometry-buffers geometry-buffers)
               (destroy-texture (:sfsim.planet/markings-tex overlay))
               (destroy-texture (:sfsim.planet/normal-tex overlay))
               (destroy-texture (:sfsim.planet/diffuse-tex overlay))
               (doseq [tex (vals planet-textures)] (destroy-texture tex))
               (doseq [tex (vals lighting-textures)] (destroy-texture tex))
               (destroy-vertex-array-object vao)
               (destroy-program geometry-program))))
         ?colors   ?alb ?dist ?s    ?dx    ?dy ?rot-z ?rot-x ?diffuse  ?normal  ?markings ?lx ?ly ?lz ?nx ?ny ?nz ?overlay ?result
         "white"   PI     100  0   50.0 3350.0  0.0    0.0   "white"   "flat"    "black"   0   0   1   0   0   1  false    "fragment"
         "green"   PI    4000  0   50.0 3350.0  0.0    0.0   "black"   "flat"    "black"   0   0   1   0   0   1  true     "overlay"
         "green"   PI    4000  0   50.0 3350.0  0.0    0.0   "white"   "flat"    "black"   0   0   1   0   0   1  true     "overlay-white"
         "green"   PI    4000  0   50.0 3350.0  0.0    0.0   "black"   "flat"    "white"   0   0   1   0   0   1  true     "overlay-white"
         "green"   PI    4000  0 3350.0 3350.0  0.0    0.0   "white"   "normals" "black"   1   0   1   0   0   1  true     "hill"
         "green"   PI    4000  0 3350.0 3350.0 30.0    0.0   "white"   "normals" "black"   1   0   1   0   0   1  true     "hillrotate"
         "green"   PI    4000  0   50.0 3350.0  0.0   90.0   "white"   "flat"    "black"   0   0   1   0   0   1  true     "overlay-away")


(def fragment-white-tree
"#version 450 core
in GEO_OUT
{
  vec2 colorcoord;
  vec3 point;
  vec4 camera_point;
} fs_in;
out vec3 fragColor;
void main()
{
  fragColor = vec3(1, 1, 1);
}")


(tabular "Render a planetary tile using the specified texture keys and neighbour tessellation"
         (fact
           (offscreen-render 256 256
                             (let [program    (make-program :sfsim.render/vertex [vertex-planet]
                                                            :sfsim.render/tess-control [tess-control-planet]
                                                            :sfsim.render/tess-evaluation [(tess-evaluation-planet 0)]
                                                            :sfsim.render/geometry [(geometry-planet-shading 0)]
                                                            :sfsim.render/fragment [fragment-white-tree])
                                   indices    [0 2 3 1]
                                   data       (flatten
                                                (for [y (range 1.0 -1.25 -0.25) x (range -1.0 1.25 0.25)]
                                                  [(* x 0.5) (* y 0.5) 0.5]))
                                   surf-tex   (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                                      #:sfsim.image{:width 9 :height 9 :data (float-array data)
                                                                                    :channels 3})
                                   vao        (make-vertex-array-object program indices)
                                   transform  (transformation-matrix (eye 3) (vec3 0 0 2.5))
                                   projection (projection-matrix 256 256 0.5 5.0 (/ PI 3))
                                   neighbours {:sfsim.quadtree/up-tessellation    ?up
                                               :sfsim.quadtree/left-tessellation  ?left
                                               :sfsim.quadtree/down-tessellation  ?down
                                               :sfsim.quadtree/right-tessellation ?right}
                                   tile       (merge {:sfsim.planet/vao vao :sfsim.planet/surf-tex surf-tex
                                                      :sfsim.quadtree/inner-tessellation 8
                                                      :sfsim.quadtree/center (vec3 0 0 0.5)} neighbours)]
                               (use-program program)
                               (clear (vec3 0 0 0))
                               (uniform-sampler program "surface" 0)
                               (uniform-sampler program "height_tilesize" 9)
                               (uniform-sampler program "color_tilesize" 9)
                               (uniform-matrix4 program "projection" projection)
                               (raster-lines (render-tile program tile (inverse transform) [] [:sfsim.planet/surf-tex]))
                               (destroy-texture surf-tex)
                               (destroy-vertex-array-object vao)
                               (destroy-program program))) => (is-image (str "test/clj/sfsim/fixtures/planet/" ?result) ?threshold))
         ?up   ?left ?down ?right ?result          ?threshold
         8     8     8     8      "tile.png"       1.07
         4     8     8     8      "tile-up.png"    1.07
         8     4     8     8      "tile-left.png"  1.07
         8     8     4     8      "tile-down.png"  1.07
         8     8     8     4      "tile-right.png" 1.07)


(defn render-tile-calls
  [program node transform scene-shadows texture-keys]
  (let [calls (atom [])]
    (with-redefs [render-tile (fn [program tile transform scene-shadows texture-keys]
                                (swap! calls conj [program tile transform scene-shadows texture-keys])
                                nil)]
      (render-tree program node transform scene-shadows texture-keys)
      @calls)))


(let [vao :sfsim.planet/vao]
  (tabular "Call each tile in tree to be rendered"
           (fact (render-tile-calls ?program ?node ?transform [] [:sfsim.planet/surf-tex]) => ?result)
           ?program ?transform ?node                           ?result
           1234     :transform {}                              []
           1234     :transform {vao 42}                        [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]
           1234     :transform {:sfsim.cubemap/face0 {vao 42}} [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]
           1234     :transform {:sfsim.cubemap/face1 {vao 42}} [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]
           1234     :transform {:sfsim.cubemap/face2 {vao 42}} [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]
           1234     :transform {:sfsim.cubemap/face3 {vao 42}} [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]
           1234     :transform {:sfsim.cubemap/face4 {vao 42}} [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]
           1234     :transform {:sfsim.cubemap/face5 {vao 42}} [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]
           1234     :transform {:sfsim.cubemap/face3 {:sfsim.quadtree/quad2 {vao 42}}}
           [[1234 {vao 42} :transform [] [:sfsim.planet/surf-tex]]]))


(facts "Maximum shadow depth for cloud shadows"
       (render-depth 4.0 1.0 0.0) => 3.0
       (render-depth 3.0 2.0 0.0) => 4.0
       (render-depth 4.0 0.0 1.0) => 3.0
       (render-depth 4.0 1.0 1.0) => 6.0)


(defn render-depth-mock
  ^double [^double radius ^double max-height ^double cloud-top]
  (fact [radius cloud-top] => [1000.0 100.0])
  300.0)


(facts "Create hashmap with render variables for rendering current frame of planet"
       (let [planet {:sfsim.planet/radius 1000.0}
             cloud  {:sfsim.clouds/cloud-top 100.0}
             render #:sfsim.render{:vfov 0.37843099429943355 :min-z-near 1.0 :cloud-subsampling 2}
             pos1   (vec3 (+ 1000 150) 0 0)
             pos2   (vec3 (+ 1000 75) 0 0)
             opos   (vec3 0 0 0)
             o      (q/rotation 0.0 (vec3 0 0 1))
             m-vars {:sfsim.model/object-radius 30.0 :sfsim.model/time 0.0 :sfsim.model/pressure 1.0 :sfsim.model/throttle 0.0}
             light  (vec3 1 0 0)]
         (with-redefs [planet/render-depth render-depth-mock
                       matrix/quaternion->matrix (fn [orientation] (fact [orientation] orientation => o) :rotation-matrix)
                       matrix/transformation-matrix (fn [rot _pos] (fact rot => :rotation-matrix) (eye 4))
                       matrix/projection-matrix (fn [w h _near _far vfov]
                                                    (fact [w h vfov] => #(contains? #{[320 240 0.37843099429943355]
                                                                                      [640 480 0.37843099429943355]} %))
                                                    (diagonal 1 2 3 4))]
           (:sfsim.render/origin (make-planet-render-vars2 planet cloud render 640 480 pos1 o light)) => pos1
           (:sfsim.render/z-near (make-planet-render-vars2 planet cloud render 640 480 pos1 o light)) => (roughly 47.633 1e-3)
           (:sfsim.render/z-near (make-planet-render-vars2 planet cloud render 640 480 pos2 o light)) => 1.0
           (:sfsim.render/z-far (make-planet-render-vars2 planet cloud render 640 480 pos1 o light)) => 300.0
           (:sfsim.render/camera-to-world (make-planet-render-vars2 planet cloud render 640 480 pos1 o light)) => (eye 4)
           (:sfsim.render/projection (make-planet-render-vars2 planet cloud render 640 480 pos1 o light)) => (diagonal 1 2 3 4)
           (:sfsim.render/light-direction (make-planet-render-vars2 planet cloud render 640 480 pos1 o light)) => light)))


(facts "Render planet geometry"
       (with-invisible-window
         (let [data             {:sfsim.planet/config {:sfsim.planet/tilesize 3
                                                       :sfsim.planet/color-tilesize 3
                                                       :sfsim.planet/worley-data "test/clj/sfsim/fixtures/clouds/worley-cover.raw"
                                                       :sfsim.planet/worley-size 8}}
               render-vars      #:sfsim.render{:projection (projection-matrix 160 120 0.1 10.0 (to-radians 46.82644889274108))
                                               :camera-to-world (transformation-matrix (eye 3) (vec3 0 0 5))}
               renderer         (make-planet-geometry-renderer data false 0 [])
               indices          [0 2 3 1]
               vao              (make-vertex-array-object (:sfsim.planet/program renderer) indices)
               data             [-1  1 0, 0  1 0, 1  1 0,
                                 -1  0 0, 0  0 0, 1  0 0,
                                 -1 -1 0, 0 -1 0, 1 -1 0]
               surface          (make-vector-texture-2d :sfsim.texture/linear :sfsim.texture/clamp
                                                        #:sfsim.image{:width 3 :height 3 :data (float-array data)
                                                                      :channels 3})
               tree             {:sfsim.planet/vao vao :sfsim.planet/surf-tex surface :sfsim.quadtree/center (vec3 0 0 2)
                                 :sfsim.quadtree/inner-tessellation 8
                                 :sfsim.quadtree/up-tessellation    8
                                 :sfsim.quadtree/left-tessellation  8
                                 :sfsim.quadtree/down-tessellation  8
                                 :sfsim.quadtree/right-tessellation 8}
               geometry         (clouds/render-cloud-geometry 160 120 (render-planet-geometry2 renderer render-vars false tree))]
           (get-vector4 (rgba-texture->vectors4 (:sfsim.clouds/points geometry)) 60 80)
           => (roughly-vector (vec4 0.011 0.011 -3.0 1.0) 1e-3)
           (get-float (float-texture-2d->floats (:sfsim.clouds/distance geometry)) 60 80)
           => (roughly 3.0 1e-3)
           (clouds/destroy-cloud-geometry geometry)
           (destroy-texture surface)
           (destroy-vertex-array-object vao)
           (destroy-planet-geometry-renderer renderer))))


(def vertex-plane
"#version 450 core
uniform mat4 projection;
uniform mat4 object_to_camera;
in vec3 point;
out VS_OUT
{
  vec4 camera_point;
} vs_out;
void main()
{
  vec4 camera_point = object_to_camera * vec4(point, 1);
  vs_out.camera_point = camera_point;
  gl_Position = projection * camera_point;
}")


(def fragment-plane
"#version 450 core
in VS_OUT
{
  vec4 camera_point;
} fs_in;
layout (location = 0) out vec4 camera_point;
void main()
{
  camera_point = fs_in.camera_point;
}")


(def vertex-decal
"#version 450 core
uniform mat4 projection;
uniform mat4 object_to_camera;
in vec3 point;
void main()
{
  vec4 camera_point = object_to_camera * vec4(point, 1);
  gl_Position = projection * camera_point;
}")


(def decal-indices
  [4 5 7 6    ; front (+z)
   1 0 2 3    ; back  (-z)
   0 4 6 2    ; left  (-x)
   5 1 3 7    ; right (+x)
   2 6 7 3    ; top   (+y)
   0 1 5 4])  ; bottom (-y)



(def fragment-darkgrey
"#version 450 core
in VS_OUT
{
  vec4 camera_point;
} fs_in;
out vec4 fragColor;
void main()
{
  fragColor = vec4(0.1, 0.1, 0.1, 1.0);
}")


(def light-vertices
  [-0.5 -0.5 -0.5
    0.5 -0.5 -0.5
   -0.5  0.5 -0.5
    0.5  0.5 -0.5
   -0.5 -0.5  0.5
    0.5 -0.5  0.5
   -0.5  0.5  0.5
    0.5  0.5  0.5])


(def light-positions
  [(vec3 -0.5 -0.5 0.05)
   (vec3  0.0 -0.5 0.05)
   (vec3  0.5 -0.5 0.05)
   (vec3 -0.5  0.5 0.05)
   (vec3  0.0  0.5 0.05)
   (vec3  0.5  0.5 0.05)
   (vec3 -0.5  0.0 0.05)
   (vec3  0.5  0.0 0.05)])


(def fragment-light
"#version 450 core
uniform sampler2D camera_point;
uniform mat4 object_to_camera;
uniform mat4 camera_to_object;
out vec4 fragColor;
void main()
{
  vec2 uv = vec2(gl_FragCoord.x / 320, gl_FragCoord.y / 240);
  vec4 cam_point = texture(camera_point, uv);
  vec4 normal = vec4(0, 0, 1, 0);
  vec4 point = camera_to_object * cam_point;
  if (point.w > 0.0 && length(point.xyz) <= 0.5) {
    float alpha = 0.05 * max(0, -dot(point.xyz, normal.xyz)) / dot(point.xyz, point.xyz);
    fragColor = vec4(1, 1, 1, alpha);
  } else
    discard;
}")


(fact "Render localized light sources"
      (with-invisible-window
        (let [point-texture    (make-empty-texture-2d :sfsim.texture/nearest :sfsim.texture/clamp GL30/GL_RGBA32F 320 240)
              indices          [0 1 3 2]
              vertices         [-1.0 -1.0 0.0, +1.0 -1.0 0.0, -1.0  1.0 0.0, +1.0  1.0 0.0]
              projection       (projection-matrix 320 240 0.1 10.0 (to-radians -34.5158770189817))
              object-to-camera (transformation-matrix (rotation-matrix-3d-x (to-radians 60.0)) (vec3 0 0 -4))
              program-geometry (make-program :sfsim.render/vertex [vertex-plane] :sfsim.render/fragment [fragment-plane])
              program-plane    (make-program :sfsim.render/vertex [vertex-plane] :sfsim.render/fragment [fragment-darkgrey])
              plane            (make-vertex-array-object program-geometry indices vertices ["point" 3])]
          (framebuffer-render 320 240 :sfsim.render/cullback nil [point-texture]
                              (use-program program-geometry)
                              (uniform-matrix4 program-geometry "projection" projection)
                              (uniform-matrix4 program-geometry "object_to_camera" object-to-camera)
                              (render-quads plane))
          (let [program-decal (make-program :sfsim.render/vertex [vertex-decal] :sfsim.render/fragment [fragment-light])
                cube          (make-vertex-array-object program-decal decal-indices light-vertices ["point" 3])
                img           (make-empty-texture-2d :sfsim.texture/nearest :sfsim.texture/clamp GL11/GL_RGB8 320 240)]
            (framebuffer-render 320 240 :sfsim.render/cullback nil [img]
                                (clear (vec3 0 0 0))
                                (use-program program-plane)
                                (uniform-matrix4 program-plane "projection" projection)
                                (uniform-matrix4 program-plane "object_to_camera" object-to-camera)
                                (render-quads plane)
                                (with-additive-blending
                                  (use-program program-decal)
                                  (uniform-sampler program-decal "camera_point" 0)
                                  (uniform-matrix4 program-decal "projection" projection)
                                  (use-textures {0 point-texture})
                                  (doseq [light-pos light-positions]
                                         (let [light-to-camera (mulm object-to-camera (translation-matrix light-pos))]
                                           (uniform-matrix4 program-decal "object_to_camera" light-to-camera)
                                           (uniform-matrix4 program-decal "camera_to_object" (inverse light-to-camera))
                                           (render-quads cube)))))
            (texture->image img) => (is-image "test/clj/sfsim/fixtures/planet/light.png" 0.5)
            (destroy-texture img)
            (destroy-vertex-array-object cube)
            (destroy-program program-decal)
            (destroy-vertex-array-object plane)
            (destroy-program program-geometry)
            (destroy-program program-plane))
          (destroy-texture point-texture))))


(GLFW/glfwTerminate)
