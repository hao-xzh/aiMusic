#include <flutter/runtime_effect.glsl>

uniform vec4 uFrame;    // viewport, previous image orientation, blend
uniform vec4 uOrbit;    // two orbit directions
uniform vec4 uTurns;    // first and second sleeve directions
uniform vec4 uSurface;  // texture size, third sleeve direction
// Keep sampler declaration and first-use order identical across backends.
uniform sampler2D uCurrent;
uniform sampler2D uPrevious;

out vec4 fragColor;

vec2 turn(vec2 point, vec2 direction) {
    float c = direction.x;
    float s = direction.y;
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
    float bend = -3.25 * reach * reach;
    v = turn(v, vec2(cos(bend), sin(bend)));
    float span = max(uFrame.x, uFrame.y * 0.9);
    float orbit = 0.25 * span;

    // Only the bend varies by fragment. The same orbit and sleeve rotations
    // apply to every fragment of this frame.
    vec2 origin = orbit * uOrbit.xy + vec2(0.05 * span);
    vec2 texel = turn(v - origin, uTurns.xy) / orbit + 0.5;
    if (outsideSleeve(texel)) {
        origin = orbit * uOrbit.zw;
        texel = turn(v - origin, uTurns.zw) / (0.5 * span) + 0.5;
        if (outsideSleeve(texel)) {
            texel = turn(v + 0.1 * uFrame.xy, uSurface.zw) / (0.8 * span) + 0.5;
            if (outsideSleeve(texel)) {
                texel = turn(v, vec2(uOrbit.x, -uOrbit.y)) / (1.25 * span) + 0.5;
            }
        }
    }

    texel = clamp(texel, 0.0, 1.0);
    vec4 pixel = texture(uCurrent, texel);
    if (uFrame.w < 1.0) {
#ifdef IMPELLER_TARGET_OPENGLES
        // Only the intermediate sleeve of an interrupted fade is rendered
        // into a framebuffer. Uploaded covers use top-left coordinates.
        if (uFrame.z > 0.5) texel.y = 1.0 - texel.y;
#endif
        pixel = mix(texture(uPrevious, texel), pixel, uFrame.w);
    }
    // Flutter images already carry premultiplied RGB.
    fragColor = vec4(pixel.rgb + vec3(0.4) * (1.0 - pixel.a), 1.0);
}
