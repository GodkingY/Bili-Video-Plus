// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
    float support(vec2 p, vec2 size)
    {
        vec2 distance = min(p, 1.0 - p) * size;
        return clamp(min(distance.x, distance.y), 0.0, 1.0);
    }

    float quality(vec4 vector)
    {
        return (1.0 - smoothstep(0.01, 0.08, vector.z)) *
               smoothstep(0.01, 0.15, vector.w);
    }
