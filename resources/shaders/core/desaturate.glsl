#version 450 core

float rgb_to_grayscale(vec3 rgb);

// Desaturate linear RGB values by mixing them with their grayscale value.
vec3 desaturate(vec3 rgb, float amount)
{
  return mix(rgb, vec3(rgb_to_grayscale(rgb)), amount);
}
