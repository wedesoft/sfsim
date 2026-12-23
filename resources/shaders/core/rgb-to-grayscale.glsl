#version 450 core

// Convert linear RGB values to grayscale using Rec. 709 luminance weights.
float rgb_to_grayscale(vec3 rgb)
{
  return dot(rgb, vec3(0.2126, 0.7152, 0.0722));
}
