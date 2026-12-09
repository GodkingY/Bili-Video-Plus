#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;
layout(rgba16f, binding = 0) writeonly uniform highp image2D out_image;
uniform highp sampler2D first;
uniform highp sampler2D second;
uniform highp sampler2D forward;
uniform highp sampler2D backward;
uniform highp sampler2D evidence_map;
uniform highp sampler2D translation;
uniform int direction;
uniform vec2 grid_scale;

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
        vec2 size = vec2(textureSize(first, 0));
        vec2 p = (vec2(pixel) + 0.5) * grid_scale - 0.5;
        for (int y = -3; y <= 3; y += 2) {
            for (int x = -3; x <= 3; x += 2)
                reference_colors[((y + 3) / 2) * 4 + (x + 3) / 2] =
                    sample_color(first, p + vec2(x, y));
        }
        // Select an observed vector; averaging aliases can invent invalid motion.
        vec4 selected = texelFetch(forward, pixel, 0);
        float cost = patch_cost(second, p, selected.xy);
        float limit = cost + 0.000001;
        float best = -1.0;
        float nearest = 1e20;
        for (int y = -2; y <= 2; y++) {
            for (int x = -2; x <= 2; x++) {
                ivec2 q = clamp(pixel + ivec2(x, y), ivec2(0), grid - 1);
                float evidence = unpack_evidence(texelFetch(evidence_map, q, 0));
                float distance = float(x * x + y * y);
                if (!(evidence > best || (evidence == best && distance < nearest)))
                    continue;
                vec2 position = (vec2(q) + 0.5) / vec2(grid);
                vec4 value = texelFetch(forward, q, 0);
                vec4 reverse = textureLod(backward,
                                          position + value.xy / size, 0.0);
                if (any(isnan(value)) || any(isinf(value)) ||
                    any(isnan(reverse)) || any(isinf(reverse)))
                    continue;
                float cycle = length(value.xy + reverse.xy);
                if (cycle >= 1.5)
                    continue;
                float score = patch_cost(second, p, value.xy, limit);
                if (score > limit)
                    continue;
                selected = value;
                cost = score;
                best = evidence;
                nearest = distance;
            }
        }
        // Use the same local score tolerance as the observed-neighbor selection.
        vec4 hypothesis = texelFetch(translation, ivec2(0), 0);
        if (hypothesis.w > 0.0) {
            vec2 vector = direction != 0 ? -hypothesis.xy : hypothesis.xy;
            vector = clamp(vector, -p, size - 1.0 - p);
            float limit = cost + 0.000001;
            float score = patch_cost(second, p, vector, limit);
            if (score <= limit) {
                selected = vec4(vector, score, hypothesis.w);
                cost = score;
            }
        }
        color = vec4(selected.xy, cost, selected.w);
    }
    imageStore(out_image, output_pixel, color);
}
