// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
    shared vec3 reference_colors[49];
    shared vec3 search_colors[361];
    shared float candidate_cost[169];
    shared int best_index[64];
    shared float second_cost[64];

    int motion_distance(int index, int side, int radius)
    {
        return abs(index % side - radius) + abs(index / side - radius);
    }

    void select_candidate(int index, int side, int radius,
                          inout int best, inout float runner_up)
    {
        float cost = candidate_cost[index];
        float best_cost = candidate_cost[best];
        if (cost < best_cost || (cost == best_cost &&
            (motion_distance(index, side, radius) < motion_distance(best, side, radius) ||
             (motion_distance(index, side, radius) == motion_distance(best, side, radius) &&
              index < best)))) {
            runner_up = best_cost;
            best = index;
        } else {
            runner_up = min(runner_up, cost);
        }
    }

    float difference(sampler2D second, vec2 p, vec2 delta,
                     float limit)
    {
        float sum = 0.0;
        for (int y = -3; y <= 3; y++) {
            for (int x = -3; x <= 3; x++) {
                vec2 q = p + vec2(x, y);
                vec3 a = reference_colors[(y + 3) * 7 + x + 3];
                vec3 b = sample_color(second, q + delta);
                vec3 d = abs(a - b);
                sum += dot(d, vec3(0.25)) +
                       0.25 * abs(dot(a - b, vec3(0.2126, 0.7152, 0.0722)));
                if (sum > limit * 49.0)
                    return sum / 49.0;
            }
        }
        return sum / 49.0;
    }

    // Adding an integer offset is exact when the fractional part is
    // representable at the largest magnitude in the entire search interval.
    bool exact_offsets(float p, int extent)
    {
        int exponent;
        frexp(abs(p) + float(extent), exponent);
        float step = ldexp(1.0, exponent - 24);
        return p == round(p / step) * step;
    }

    float cached_difference(ivec2 start, int width)
    {
        float sum = 0.0;
        for (int y = 0; y < 7; y++) {
            for (int x = 0; x < 7; x++) {
                vec3 a = reference_colors[y * 7 + x];
                vec3 b = search_colors[(start.y + y) * width + start.x + x];
                vec3 d = abs(a - b);
                sum += dot(d, vec3(0.25)) +
                       0.25 * abs(dot(a - b, vec3(0.2126, 0.7152, 0.0722)));
            }
        }
        return sum / 49.0;
    }

    float axis_cost(sampler2D second, vec2 p, ivec2 delta, ivec2 size, int radius)
    {
        vec2 q = p + vec2(delta);
        if (all(lessThanEqual(abs(delta), ivec2(radius))) &&
            all(greaterThanEqual(q, vec2(0))) &&
            all(lessThanEqual(q, vec2(size - 1)))) {
            int side = 2 * radius + 1;
            ivec2 candidate = delta + radius;
            return candidate_cost[candidate.y * side + candidate.x];
        }
        return difference(second, p, vec2(delta), 1e20);
    }

    float refine(float left, float center, float right)
    {
        float curvature = left + right - 2.0 * center;
        return curvature > 0.000001
             ? clamp(0.5 * (left - right) / curvature, -0.5, 0.5) : 0.0;
    }
