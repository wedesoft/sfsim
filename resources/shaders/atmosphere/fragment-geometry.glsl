#version 450 core

<% (if (not full) %>
uniform float z_far;
<% ) %>
<% (if full %>
uniform mat4 camera_to_world;
uniform vec3 light_direction;
<% ) %>

in VS_OUT
{
  vec3 direction;
} fs_in;

layout (location = 0) out vec4 camera_point;
<% (if (not full) %>
layout (location = 1) out float dist;
<% ) %>
<% (if full %>
layout (location = 1) out vec4 camera_normal;
layout (location = 2) out vec4 diffuse_material;
layout (location = 3) out float metallic_material;
layout (location = 4) out float specular_material;
layout (location = 5) out vec4 emissive_material;
<% ) %>

<% (if full %>
vec3 sun_color(vec3 direction)
{
  // The Sun's apparent angular radius is about 0.266 degrees as seen from
  // Earth. Comparing chord distance avoids loss of precision near the disc.
  const float sun_angular_radius = radians(0.2666);
  vec3 sun_direction = normalize(light_direction);
  float angular_distance = length(normalize(direction) - sun_direction);
  float disc_radius = 2.0 * sin(0.5 * sun_angular_radius);

  // Smooth the silhouette over approximately one pixel to avoid aliasing.
  float edge_width = max(fwidth(angular_distance), 1e-7);
  float disc = 1.0 - smoothstep(disc_radius - edge_width,
                                disc_radius + edge_width,
                                angular_distance);

  // Approximate solar limb darkening: the disc is brightest at its center
  // and about 40% as bright at the visible edge.
  float radial_distance = clamp(angular_distance / disc_radius, 0.0, 1.0);
  float limb_cosine = sqrt(max(0.0, 1.0 - radial_distance * radial_distance));
  float limb_brightness = 0.4 + 0.6 * limb_cosine;
  return vec3(disc * limb_brightness);
}
<% ) %>

void main()
{
  vec3 direction = normalize(fs_in.direction);
  camera_point = vec4(direction, 0.0);
<% (if (not full) %>
  dist = z_far;
<% ) %>
<% (if full %>
  camera_normal = vec4(0, 0, 0, 0);
  diffuse_material = vec4(0, 0, 0, 0);
  metallic_material = 0.0;
  specular_material = 1.0;
  vec3 incoming = sun_color(mat3(camera_to_world) * direction);
  emissive_material = vec4(incoming, 0);
<% ) %>
}
