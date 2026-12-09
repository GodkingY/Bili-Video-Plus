#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(local_size_x = 64, local_size_y = 1) in;
layout(rgba16f, binding = 0) writeonly uniform highp image2D out_image;
uniform highp sampler2D costs;

#include "sample_header.inc"
#include "translation_select_header.inc"

void main()
{
    ivec2 size = textureSize(costs, 0);
    ivec2 radius = (size - 1) / 2;
    int lane = int(gl_LocalInvocationIndex);
    int best_index = radius.y * size.x + radius.x;
    float best = 1e20;
    float runner_up = 1e20;
    for (int index = lane; index < size.x * size.y; index += 64) {
        float cost = unpack_evidence(texelFetch(costs,
                            ivec2(index % size.x, index / size.x), 0));
        if (preferred(cost, index, best, best_index, size)) {
            runner_up = best;
            best = cost;
            best_index = index;
        } else {
            runner_up = min(runner_up, cost);
        }
    }
    // The runner-up can share a lane with the winner; keep both until reduction.
    minima[lane] = vec4(best, float(best_index), runner_up, 0);
    barrier();
    if (lane == 0) {
        best = 1e20;
        runner_up = 1e20;
        for (int index = 0; index < 64; index++) {
            vec4 value = minima[index];
            if (preferred(value.x, int(value.y), best, best_index, size)) {
                runner_up = min(runner_up, best);
                best = value.x;
                best_index = int(value.y);
            } else {
                runner_up = min(runner_up, value.x);
            }
            runner_up = min(runner_up, value.z);
        }
        float zero = unpack_evidence(texelFetch(costs, radius, 0));
        float uniqueness = clamp((runner_up - best - 0.000001) /
                                 max(runner_up, 0.000001), 0.0, 1.0);
        ivec2 vector = ivec2(best_index % size.x, best_index / size.x) - radius;
        imageStore(out_image, ivec2(0),
                   vec4(vector, best, best < zero ? uniqueness : 0.0));
    }
}
