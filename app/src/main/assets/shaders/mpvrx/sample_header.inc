// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
    vec4 sample_rgba(sampler2D image, vec2 p, ivec2 size)
    {
        p = clamp(p, vec2(0), vec2(size - 1));
        ivec2 lo = ivec2(floor(p));
        ivec2 hi = min(lo + ivec2(1), size - 1);
        vec2 fraction = p - vec2(lo);
        vec4 a = texelFetch(image, lo, 0);
        vec4 b = texelFetch(image, ivec2(hi.x, lo.y), 0);
        vec4 c = texelFetch(image, ivec2(lo.x, hi.y), 0);
        vec4 d = texelFetch(image, hi, 0);
        return mix(mix(a, b, fraction.x), mix(c, d, fraction.x), fraction.y);
    }

    vec4 sample_rgba(sampler2D image, vec2 p)
    {
        return sample_rgba(image, p, textureSize(image, 0));
    }

    vec3 sample_color(sampler2D image, vec2 p)
    {
        return sample_rgba(image, p).rgb;
    }

    vec3 hdr_encode(vec3 linear_rgb)
    {
        vec3 p = pow(max(linear_rgb * 0.0203, 0.0),
                     vec3(2610.0 / 16384.0));
        // log1p(-q) avoids rounding a near-one quotient before the PQ power.
        // For 0..10000 nits q is in [0, 21/128]. Eight terms bound the
        // real-arithmetic PQ relative truncation error below 9.1e-7.
        vec3 q = (1.0 - 3424.0 / 4096.0) * (vec3(1.0) - p) /
                 (vec3(1.0) + (2392.0 / 128.0) * p);
        vec3 log_ratio = -q * (vec3(1.0) + q * (vec3(1.0 / 2.0) +
            q * (vec3(1.0 / 3.0) + q * (vec3(1.0 / 4.0) +
            q * (vec3(1.0 / 5.0) + q * (vec3(1.0 / 6.0) +
            q * (vec3(1.0 / 7.0) + q * vec3(1.0 / 8.0))))))));
        return exp((2523.0 / 32.0) * log_ratio);
    }

    // Only the metric is bounded; synthesis remains linear.
    vec3 hdr_proxy(vec3 linear_rgb)
    {
        return hdr_encode(clamp(linear_rgb, 0.0, 10000.0 / 203.0));
    }

    // Keep FP32 ordering scores exact in the supported RGBA16F format.
    vec4 pack_evidence(float evidence)
    {
        uint bits = floatBitsToUint(evidence);
        return vec4(uvec4(bits, bits >> 8, bits >> 16, bits >> 24) & uvec4(255));
    }

    float unpack_evidence(vec4 evidence)
    {
        uvec4 bytes = uvec4(evidence);
        uint bits = bytes.x | (bytes.y << 8) | (bytes.z << 16) |
                    (bytes.w << 24);
        return uintBitsToFloat(bits);
    }
