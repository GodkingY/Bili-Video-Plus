// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
    vec3 synthesis_pq(vec3 linear_rgb)
    {
        vec3 p = pow(clamp(linear_rgb, 0.0, 10000.0 / 203.0) * 0.0203,
                     vec3(2610.0 / 16384.0));
        vec3 t = 1.0 / fma(vec3(2392.0 / 128.0), p, vec3(1.0));
        // Express the weighted cubic exponent directly in the denominator reciprocal.
        vec3 exponent = fma(t, fma(t, fma(t, vec3(-0.2091452777), vec3(-1.6654376984)),
                                     vec3(-19.4895648956)), vec3(0.9942703843));
        return exp2(exponent);
    }

    float relative_fit(float stationary_error, float warped_error)
    {
        return stationary_error > warped_error
            ? (stationary_error - warped_error) / stationary_error : 0.0;
    }

    vec3 sample_witness(sampler2D image, vec2 p, vec2 extent, vec2 texel_size)
    {
        p = clamp(p, vec2(0.0), extent - 1.0);
        vec2 lo = floor(p);
        vec2 center = (lo + 1.0) * texel_size;
        vec2 fraction = p - lo;
        vec4 red = textureGather(image, center, 0);
        vec4 green = textureGather(image, center, 1);
        vec4 blue = textureGather(image, center, 2);
        // Gather returns bottom-left, bottom-right, top-right, top-left.
        vec3 a = vec3(red.w, green.w, blue.w);
        vec3 b = vec3(red.z, green.z, blue.z);
        vec3 c = vec3(red.x, green.x, blue.x);
        vec3 d = vec3(red.y, green.y, blue.y);
        return mix(mix(a, b, fraction.x), mix(c, d, fraction.x), fraction.y);
    }

    vec4 synthesize_pixel(sampler2D source0, sampler2D source1, sampler2D warp0,
                          sampler2D warp1, sampler2D scene_map, ivec2 pixel,
                          vec2 output_extent, vec2 motion_extent, vec2 projection,
                          float blend, int hdr)
    {
        vec2 uv = (vec2(pixel) + 0.5) / output_extent;
        ivec2 source_extent = ivec2(output_extent);
        ivec2 source_pixel = clamp(pixel, ivec2(0), source_extent - 1);
        vec4 original0 = texelFetch(source0, source_pixel, 0);
        vec4 original1 = texelFetch(source1, source_pixel, 0);
        vec2 scene_change = texelFetch(scene_map, ivec2(0), 0).rg;
        if (scene_change.r > 0.45 || scene_change.g > 0.08) {
            return blend < 0.5 ? original0 : original1;
        } else {
            vec4 f = textureLod(warp0, uv, 0.0);
            vec4 r = textureLod(warp1, uv, 0.0);
            const vec4 finite_limit = vec4(uintBitsToFloat(0x7f7fffffu));
            if (!all(lessThanEqual(abs(f), finite_limit)) ||
                !all(lessThanEqual(abs(r), finite_limit))) {
                f = vec4(0.0);
                r = vec4(0.0);
            }
            vec4 original = mix(original0, original1, blend);
            // Without displacement, trajectory and stationary errors agree.
            if (all(equal(vec4(f.xy, r.xy), vec4(0.0))))
                return original;

            // Aperture recovery needs support from both inverse maps.
            if (max(f.z, r.z) == 0.0 && min(f.w, r.w) == 0.0)
                return original;

            // Match the photometric data term in source pixel coordinates.
            vec2 scale = output_extent / motion_extent;
            vec2 displacement0 = f.xy * scale;
            vec2 displacement1 = r.xy * scale;
            vec2 p0 = vec2(pixel) + displacement0;
            vec2 p1 = vec2(pixel) + displacement1;
            vec4 warped0 = sample_rgba(source0, p0, source_extent);
            vec4 warped1 = sample_rgba(source1, p1, source_extent);
            float certified = min(f.w, r.w);
            float unique = min(min(f.z, r.z), certified);
            float strongest = max(f.z, r.z);
            vec2 phase = vec2(1.0 - blend, blend);
            bool same_original = all(equal(original0.rgb, original1.rgb));
            bool fixed_weights = false;
            if (hdr != 0 && (strongest <= certified || same_original) &&
                !any(isnan(warped0.rgb)) && !any(isnan(warped1.rgb))) {
                vec3 lo = max(min(warped0.rgb, warped1.rgb), 0.0);
                vec3 hi = min(max(warped0.rgb, warped1.rgb), 10000.0 / 203.0);
                // The PQ slope in log luminance is below 0.12. These ratios
                // bound the error below 0.03 or 0.002, respectively. The
                // resulting shared confidence is certified in either case.
                float ratio = unique == certified ? 1.27 : 1.016;
                fixed_weights = all(lessThanEqual(hi, ratio * lo));
            }
            vec2 visibility = phase * certified;
            if (!fixed_weights) {
                vec3 metric0 = vec3(0.0), metric1 = vec3(0.0);
                if (hdr == 0 || !all(equal(warped0.rgb, warped1.rgb))) {
                    metric0 = hdr != 0 ? synthesis_pq(warped0.rgb) : warped0.rgb;
                    metric1 = hdr != 0 ? synthesis_pq(warped1.rgb) : warped1.rgb;
                }
                vec3 conflict = abs(metric0 - metric1);
                float color_error = max(conflict.r, max(conflict.g, conflict.b));
                // An edge can constrain motion without a unique tangential match.
                // Recover it only when both directions and full-size colors agree.
                float aperture = certified * (1.0 - smoothstep(0.002, 0.02, color_error));
                float reliable = max(unique, aperture);
                float conflict_weight = smoothstep(0.03, 0.15, color_error);
                float stationary_error = 0.0;
                if ((strongest > reliable || (strongest > 0.0 && conflict_weight > 0.0)) &&
                    !same_original) {
                    vec3 stationary0 = hdr != 0 ? synthesis_pq(original0.rgb) : original0.rgb;
                    vec3 stationary1 = hdr != 0 ? synthesis_pq(original1.rgb) : original1.rgb;
                    vec3 stationary = abs(stationary0 - stationary1);
                    stationary_error = max(stationary.r, max(stationary.g, stationary.b));
                }
                vec2 confidence = max(vec2(f.z, r.z) * relative_fit(stationary_error, color_error),
                                      reliable);
                vec2 weights = phase * confidence;
                if (!(color_error >= 0.0))
                    return original;
                visibility = weights * (1.0 - conflict_weight);
                if (conflict_weight > 0.0 && stationary_error > 0.0) {
                    // Each inverse predicts both endpoints of one trajectory.
                    // Conflicting inverse hypotheses cannot validate each other.
                    vec2 texel_size = 1.0 / output_extent;
                    vec3 paired1 = sample_witness(source1, vec2(pixel) -
                        displacement0 * projection.x, output_extent, texel_size);
                    vec3 paired0 = sample_witness(source0, vec2(pixel) -
                        displacement1 * projection.y, output_extent, texel_size);
                    vec3 predicted1 = hdr != 0 ? synthesis_pq(paired1) : paired1;
                    vec3 predicted0 = hdr != 0 ? synthesis_pq(paired0) : paired0;
                    vec3 error0 = abs(metric0 - predicted1);
                    vec3 error1 = abs(predicted0 - metric1);
                    vec2 paired_error = vec2(max(error0.r, max(error0.g, error0.b)),
                                             max(error1.r, max(error1.g, error1.b)));
                    vec2 support = vec2(1.0) - smoothstep(vec2(0.03), vec2(0.15), paired_error);
                    vec2 evidence = support * vec2(relative_fit(stationary_error, paired_error.x),
                                                   relative_fit(stationary_error, paired_error.y));
                    evidence = mix(vec2(0.0), evidence, greaterThan(vec2(f.z, r.z), vec2(0.0)));
                    visibility += conflict_weight * phase * vec2(f.z, r.z) * evidence;
                }
            }
            return original * (1.0 - visibility.x - visibility.y) +
                   warped0 * visibility.x + warped1 * visibility.y;
        }
    }
