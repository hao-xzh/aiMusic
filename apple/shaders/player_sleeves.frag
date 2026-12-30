#include <flutter/runtime_effect.glsl>

uniform vec4 uFrame;
uniform vec3 uSurface;
// Keep sampler declaration and first-use order identical across backends.
uniform sampler2D uCurrent;
uniform sampler2D uPrevious;

out vec4 fragColor;

vec2 turn(vec2 point, float angle) {
    float c = cos(angle);
    float s = sin(angle);
    return vec2(c * point.x - s * point.y, s * point.x + c * point.y);
}

bool outsideSleeve(vec2 uv) {
    vec2 distanceToCentre = abs(uv - 0.5);
    return max(distanceToCentre.x, distanceToCentre.y) > 0.5;
}

void main() {
    vec2 uv = FlutterFragCoord().xy / uSurface.xy;
    vec2 v = (uv - 0.5) * uFrame.xy;
    float reach = clamp(1.0 - length(v) / 900.0, 0.0, 1.0);
    v = turn(v, -3.25 * reach * reach);
    float t = uFrame.z;
    float span = max(uFrame.x, uFrame.y * 0.9);
    vec2 orbit = vec2(0.25 * span, 0.0);

    // Resolve the topmost sleeve in logical coordinates before sampling.
    vec2 origin = turn(orbit, 0.09 * t) + vec2(0.05 * span);
    vec2 texel = turn(v - origin, 0.12 * t) / (0.25 * span) + 0.5;
    if (outsideSleeve(texel)) {
        origin = turn(orbit, -0.135 * t);
        texel = turn(v - origin, -0.18 * t) / (0.5 * span) + 0.5;
        if (outsideSleeve(texel)) {
            texel = turn(v + 0.1 * uFrame.xy, 0.24 * t) / (0.8 * span) + 0.5;
            if (outsideSleeve(texel)) {
                texel = turn(v, -0.09 * t) / (1.25 * span) + 0.5;
            }
        }
    }

    texel = clamp(texel, 0.0, 1.0);
    vec4 pixel = texture(uCurrent, texel);
    if (uFrame.w < 1.0) {
#ifdef IMPELLER_TARGET_OPENGLES
        // Only the intermediate sleeve of an interrupted fade is rendered
        // into a framebuffer. Uploaded covers use top-left coordinates.
        if (uSurface.z > 0.5) texel.y = 1.0 - texel.y;
#endif
        pixel = mix(texture(uPrevious, texel), pixel, uFrame.w);
    }
    // Flutter images already carry premultiplied RGB.
    fragColor = vec4(pixel.rgb + vec3(0.4) * (1.0 - pixel.a), 1.0);
}
