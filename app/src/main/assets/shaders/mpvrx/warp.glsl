#version 320 es
// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
precision highp float;
precision highp int;
layout(local_size_x = 8, local_size_y = 8) in;
layout(rgba16f, binding = 0) writeonly uniform highp image2D out_image;
uniform highp sampler2D forward;
uniform highp sampler2D backward;
uniform vec2 output_size;
uniform vec2 map_size;
uniform float weight;

#include "sample_header.inc"
#include "synthesis_header.inc"

void main()
{
    ivec2 output_pixel = ivec2(gl_GlobalInvocationID.xy);
    if (any(greaterThanEqual(output_pixel, imageSize(out_image)))) return;
    vec4 color = vec4(0.0);
    vec2 uv = (vec2(gl_GlobalInvocationID.xy) + 0.5) / map_size;
    vec2 source = uv;
    vec2 previous = source;
    for (int i = 0; i < 4; i++) {
        previous = source;
        source = uv - weight * textureLod(forward, source, 0.0).xy / map_size;
    }
    vec4 f = textureLod(forward, source, 0.0);
    vec2 next = uv - weight * f.xy / map_size;
    vec2 error = (next - source) * output_size;
    float residual = length(error);
    if (residual > 0.25) {
        vec2 difference = error - (source - previous) * output_size;
        float denominator = dot(difference, difference);
        if (denominator > 0.0) {
            // Solve the linearized fixed point using consecutive residuals.
            vec2 candidate = next - (next - source) * dot(error, difference) / denominator;
            if (support(candidate, map_size) > 0.0) {
                vec4 match = textureLod(forward, candidate, 0.0);
                float candidate_residual =
                    length((candidate + weight * match.xy / map_size - uv) * output_size);
                if (candidate_residual < residual) {
                    source = candidate;
                    f = match;
                    residual = candidate_residual;
                }
            }
        }
    }
    vec2 displacement = -weight * f.xy;
    f.xy /= map_size;
    float trust = quality(f);
    // Qualify each inverse independently. The samples at the common phase
    // determine agreement, including the aperture case.
    float geometry = 1.0 - smoothstep(0.25, 1.0, residual);
    vec4 reverse = textureLod(backward, source + f.xy, 0.0);
    float reliable = 1.0 - smoothstep(0.001, 0.01, max(f.z, reverse.z));
    float cycle = length(f.xy * map_size + reverse.xy);
    float certified = max(trust * (1.0 - smoothstep(0.5, 1.5, cycle)),
                          reliable * (1.0 - smoothstep(0.1, 0.5, cycle)));
    if (any(isnan(reverse)) || any(isinf(reverse)))
        certified = 0.0;
    geometry *= min(support(source, map_size), support(source + f.xy, map_size));
    if (any(isnan(f)) || any(isinf(f)) ||
        isnan(geometry) || isinf(geometry))
        geometry = 0.0;
    // Use the solved vector directly. Subtracting normalized coordinates
    // loses precision before half-float storage, even for integer translations.
    color = vec4(displacement,
                 trust * geometry, certified * geometry);
    imageStore(out_image, output_pixel, color);
}
