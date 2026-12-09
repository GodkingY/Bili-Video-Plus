#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(location = 0) out vec4 color;
uniform highp sampler2D first;
uniform highp sampler2D second;
uniform highp sampler2D forward;
uniform highp sampler2D backward;
uniform highp sampler2D scene;
uniform vec2 output_size;
uniform vec2 motion_size;
uniform vec2 projection_ratio;
uniform float alpha;

#include "sample_header.inc"
#include "synthesis_pixel_header.inc"

void main()
{
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    color = synthesize_pixel(first, second, forward, backward, scene, pixel,
                             output_size, motion_size, projection_ratio, alpha, 0);
}
