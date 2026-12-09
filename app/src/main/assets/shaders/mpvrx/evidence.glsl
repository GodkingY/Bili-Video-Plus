#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;
layout(rgba16f, binding = 0) writeonly uniform highp image2D out_image;
layout(rgba16f, binding = 1) writeonly uniform highp image2D backward_evidence;
uniform highp sampler2D first;
uniform highp sampler2D second;
uniform highp sampler2D forward;
uniform highp sampler2D backward;

#include "sample_header.inc"
#include "refine_header.inc"

void main()
{
    ivec2 output_pixel = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(output_pixel, imageSize(out_image)))) return;
    vec4 color = vec4(0.0);
    ivec2 grid = textureSize(forward, 0);
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
    if (all(lessThan(pixel, grid))) {
        vec2 position = (vec2(pixel) + 0.5) / vec2(grid);
        vec2 size = vec2(textureSize(first, 0));
        vec2 center = position * size - 0.5;
        vec2 f = texelFetch(forward, pixel, 0).xy;
        vec2 r = texelFetch(backward, pixel, 0).xy;
        bool use_forward = any(notEqual(f, vec2(0)));
        bool use_backward = any(notEqual(r, vec2(0)));
        vec2 evidence = vec2(0.0);
        if (use_forward || use_backward) {
            vec3 cost = bidirectional_cost(first, second, center, f, r);
            if (use_forward)
                evidence.x = max(0.0, cost.x - cost.y);
            if (use_backward)
                evidence.y = max(0.0, cost.x - cost.z);
        }
        color = pack_evidence(evidence.x);
        imageStore(backward_evidence, pixel, pack_evidence(evidence.y));
    }
    imageStore(out_image, output_pixel, color);
}
