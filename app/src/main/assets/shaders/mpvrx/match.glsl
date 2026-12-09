#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(local_size_x = 64, local_size_y = 1) in;
layout(rgba16f, binding = 0) writeonly uniform highp image2D out_image;
uniform highp sampler2D first;
uniform highp sampler2D second;
uniform ivec3 settings;
uniform vec2 motion_scale;

#include "sample_header.inc"
#include "match_header.inc"

void main()
{
    vec2 uv = (vec2(gl_WorkGroupID.xy) + 0.5) / vec2(settings.xy);
    ivec2 size = textureSize(first, 0);
    vec2 p = uv * vec2(size) - 0.5;
    int lane = int(gl_LocalInvocationIndex);
    if (lane < 49)
        reference_colors[lane] = sample_color(first,
            p + vec2(lane % 7 - 3, lane / 7 - 3));
    int side = settings.z * 2 + 1;
    int width = side + 6;
    int extent = settings.z + 3;
    bool cache = exact_offsets(p.x, extent) && exact_offsets(p.y, extent);
    if (cache) {
        for (int index = lane; index < width * width; index += 64) {
            ivec2 offset = ivec2(index % width, index / width) - extent;
            search_colors[index] = sample_color(second, p + vec2(offset));
        }
    }
    barrier();
    for (int index = lane; index < side * side; index += 64) {
        ivec2 delta = ivec2(index % side, index / side) - settings.zz;
        vec2 q = p + vec2(delta);
        candidate_cost[index] = any(lessThan(q, vec2(0))) ||
                               any(greaterThan(q, vec2(size - 1)))
                             ? 1e20
                             : (cache ? cached_difference(delta + settings.zz, width)
                                      : difference(second, p, vec2(delta), 1e20));
    }
    barrier();
    // Sort by cost, distance, then scan order while retaining the runner-up.
    int index = lane;
    float runner_up = 1e20;
    if (lane < side * side) {
        for (int next = lane + 64; next < side * side; next += 64)
            select_candidate(next, side, settings.z, index, runner_up);
    } else {
        index = 169;
    }
    best_index[lane] = index;
    second_cost[lane] = runner_up;
    barrier();
    for (int stride = 32; stride > 0; stride /= 2) {
        if (lane < stride && best_index[lane + stride] < 169) {
            int left = best_index[lane];
            float other = second_cost[lane];
            if (left < 169) {
                select_candidate(best_index[lane + stride], side, settings.z,
                                 left, other);
            } else {
                left = best_index[lane + stride];
            }
            best_index[lane] = left;
            second_cost[lane] = min(other, second_cost[lane + stride]);
        }
        barrier();
    }
    if (lane == 0) {
        int index = best_index[0];
        ivec2 best_vector = ivec2(index % side, index / side) - settings.zz;
        float best = candidate_cost[index];
        float runner_up = second_cost[0];
        vec2 vector = vec2(best_vector);
        if (best > 0.000001) {
            vec2 subpixel;
            subpixel.x = refine(
                axis_cost(second, p, best_vector - ivec2(1, 0), size, settings.z), best,
                axis_cost(second, p, best_vector + ivec2(1, 0), size, settings.z));
            subpixel.y = refine(
                axis_cost(second, p, best_vector - ivec2(0, 1), size, settings.z), best,
                axis_cost(second, p, best_vector + ivec2(0, 1), size, settings.z));
            vec2 candidate = clamp(vector + subpixel, -p, vec2(size - 1) - p);
            float cost = difference(second, p, candidate, 1e20);
            if (cost < best) {
                vector = candidate;
                best = cost;
            }
        }
        float uniqueness = clamp((runner_up - best) / max(runner_up, 0.000001),
                                 0.0, 1.0);
        imageStore(out_image, ivec2(gl_WorkGroupID.xy),
                   vec4(vector * motion_scale, best, uniqueness));
    }
}
