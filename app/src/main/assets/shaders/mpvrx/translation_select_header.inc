// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
    shared vec4 minima[64];

    bool preferred(float cost, int index, float best, int best_index, ivec2 size)
    {
        ivec2 radius = (size - 1) / 2;
        vec2 vector = vec2(ivec2(index % size.x, index / size.x) - radius);
        vec2 best_vector = vec2(ivec2(best_index % size.x,
                                    best_index / size.x) - radius);
        float norm = dot(vector, vector);
        float best_norm = dot(best_vector, best_vector);
        return cost < best || (cost == best &&
               (norm < best_norm || (norm == best_norm && index < best_index)));
    }
