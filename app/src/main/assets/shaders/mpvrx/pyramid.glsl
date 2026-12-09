#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;
layout(rgba16f, binding = 0) writeonly uniform highp image2D out_image;
uniform highp sampler2D source;
uniform vec2 source_scale;

#include "sample_header.inc"

void main()
{
    ivec2 output_pixel = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(output_pixel, imageSize(out_image)))) return;
    vec2 p = (vec2(output_pixel) + 0.5) * source_scale - 0.5;
    vec4 color = vec4(sample_color(source, p), 1.0);
    imageStore(out_image, output_pixel, color);
}
