#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;
layout(rgba16f, binding = 0) writeonly uniform highp image2D out_image;
uniform highp sampler2D first;
uniform highp sampler2D second;
uniform ivec2 radius;

#include "sample_header.inc"

void main()
{
    ivec2 output_pixel = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(output_pixel, imageSize(out_image)))) return;
    vec4 color = vec4(0.0);
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
    if (all(lessThan(pixel, 2 * radius + 1))) {
        ivec2 size = textureSize(first, 0);
        vec2 vector = vec2(pixel - radius);
        float cost = 0.0;
        for (int index = 0; index < 64; index++) {
            vec2 p = vec2(radius) + (vec2(index % 8, index / 8) + 0.5) / 8.0 *
                     vec2(size - 1 - 2 * radius);
            vec3 error = sample_color(first, p) - sample_color(second, p + vector);
            cost += dot(abs(error), vec3(0.25)) +
                    0.25 * abs(dot(error, vec3(0.2126, 0.7152, 0.0722)));
        }
        color = pack_evidence(cost / 64.0);
    }
    imageStore(out_image, output_pixel, color);
}
