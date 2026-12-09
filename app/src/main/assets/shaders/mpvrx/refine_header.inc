// SPDX-License-Identifier: LGPL-2.1-or-later
// Adapted from FongMi/mpv video/out/gpu_next/motion.c. See NOTICE.
    // The first patch is identical for every parent, LK and axis candidate.
    vec3 reference_colors[16];

    // Central differences stay inside the matching patch extent.
    vec3 patch_tensor(sampler2D first, vec2 p)
    {
        float xx = 0.0, xy = 0.0, yy = 0.0;
        for (int y = -2; y <= 2; y++) {
            for (int x = -2; x <= 2; x++) {
                vec2 q = p + vec2(x, y);
                vec3 dx = sample_color(first, q + vec2(1, 0)) -
                          sample_color(first, q - vec2(1, 0));
                vec3 dy = sample_color(first, q + vec2(0, 1)) -
                          sample_color(first, q - vec2(0, 1));
                xx += dot(dx, dx);
                xy += dot(dx, dy);
                yy += dot(dy, dy);
            }
        }
        return vec3(xx, xy, yy);
    }

    float predictor_strength(sampler2D image, vec2 p)
    {
        vec3 center = sample_color(image, p);
        vec3 contrast = max(abs(center - sample_color(image, p + vec2(6, 0))),
                            abs(center - sample_color(image, p - vec2(6, 0))));
        contrast = max(contrast, abs(center - sample_color(image, p + vec2(0, 6))));
        contrast = max(contrast, abs(center - sample_color(image, p - vec2(0, 6))));
        return max(contrast.r, max(contrast.g, contrast.b));
    }

    vec2 dense_pair_cost(sampler2D first, sampler2D second, vec2 p, vec2 vector)
    {
        vec2 cost = vec2(0);
        for (int y = -3; y <= 3; y++) {
            for (int x = -3; x <= 3; x++) {
                vec2 q = p + vec2(x, y);
                vec3 source = sample_color(first, q);
                vec3 zero_error = source - sample_color(second, q);
                vec3 motion_error = source - sample_color(second, q + vector);
                cost.x += dot(abs(zero_error), vec3(0.25)) +
                    0.25 * abs(dot(zero_error, vec3(0.2126, 0.7152, 0.0722)));
                cost.y += dot(abs(motion_error), vec3(0.25)) +
                    0.25 * abs(dot(motion_error, vec3(0.2126, 0.7152, 0.0722)));
            }
        }
        return cost / 49.0;
    }

    vec3 bidirectional_cost(sampler2D first, sampler2D second, vec2 p,
                            vec2 forward, vec2 backward)
    {
        vec3 cost = vec3(0.0);
        bool use_forward = any(notEqual(forward, vec2(0)));
        bool use_backward = any(notEqual(backward, vec2(0)));
        for (int y = -3; y <= 3; y++) {
            for (int x = -3; x <= 3; x++) {
                vec2 q = p + vec2(x, y);
                vec3 a = sample_color(first, q);
                vec3 b = sample_color(second, q);
                vec3 error = a - b;
                cost.x += dot(abs(error), vec3(0.25)) +
                    0.25 * abs(dot(error, vec3(0.2126, 0.7152, 0.0722)));
                if (use_forward) {
                    error = a - sample_color(second, q + forward);
                    cost.y += dot(abs(error), vec3(0.25)) +
                        0.25 * abs(dot(error, vec3(0.2126, 0.7152, 0.0722)));
                }
                if (use_backward) {
                    error = b - sample_color(first, q + backward);
                    cost.z += dot(abs(error), vec3(0.25)) +
                        0.25 * abs(dot(error, vec3(0.2126, 0.7152, 0.0722)));
                }
            }
        }
        return cost / 49.0;
    }

    float dense_cost(sampler2D first, sampler2D second, vec2 p, vec2 vector,
                     float limit)
    {
        float cost = 0.0;
        for (int y = -3; y <= 3; y++) {
            for (int x = -3; x <= 3; x++) {
                vec2 q = p + vec2(x, y);
                vec3 error = sample_color(first, q) -
                             sample_color(second, q + vector);
                cost += dot(abs(error), vec3(0.25)) +
                        0.25 * abs(dot(error, vec3(0.2126, 0.7152, 0.0722)));
                if (cost / 49.0 > limit)
                    return cost / 49.0;
            }
        }
        return cost / 49.0;
    }

    float patch_cost(sampler2D second, vec2 p, vec2 vector, float limit)
    {
        float cost = 0.0;
        for (int y = -3; y <= 3; y += 2) {
            for (int x = -3; x <= 3; x += 2) {
                vec2 q = p + vec2(x, y);
                vec3 error = reference_colors[((y + 3) / 2) * 4 + (x + 3) / 2] -
                             sample_color(second, q + vector);
                cost += dot(abs(error), vec3(0.25)) +
                        0.25 * abs(dot(error, vec3(0.2126, 0.7152, 0.0722)));
            }
            // Every remaining tap contributes a non-negative residual.
            if (cost / 16.0 > limit)
                return cost / 16.0;
        }
        return cost / 16.0;
    }

    float patch_cost(sampler2D second, vec2 p, vec2 vector)
    {
        return patch_cost(second, p, vector, 1e20);
    }
