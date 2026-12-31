#include <flutter/runtime_effect.glsl>

uniform vec4 uAmbient;
uniform vec2 uSize;
uniform sampler2D uBlurred;

out vec4 fragColor;

vec3 linearRGB(vec3 srgb) {
    vec3 high = pow((srgb + 0.055) / 1.055, vec3(2.4));
    return mix(high, srgb / 12.92, step(srgb, vec3(0.04045)));
}

void main() {
    vec2 uv = FlutterFragCoord().xy / uSize;
#ifdef IMPELLER_TARGET_OPENGLES
    // The blur always comes from a framebuffer, not an uploaded image.
    uv.y = 1.0 - uv.y;
#endif
    vec3 rgb = texture(uBlurred, uv).rgb;
    const vec3 luma = vec3(0.2126, 0.7152, 0.0722);
    float grey = dot(rgb, luma);
    vec3 chroma = grey + (rgb - grey) * 2.75;
    vec3 developed = (0.5 + (chroma - 0.5) * 1.9) * 0.7;
    vec3 colour = mix(0.05 + 0.51 * clamp(developed, 0.0, 1.0),
                      0.09 + 0.62 * rgb, 0.23);
    float low = 1.0 - smoothstep(0.09, 0.39, max(colour.r, max(colour.g, colour.b)));
    colour += low * (0.048 + 0.31 * uAmbient.rgb);

    // Keep the centre dark enough for the lyrics and transport.
    // sRGB 0.44 converts to less than 0.163 in linear light. When every
    // channel is below it the original limiter (minimum 0.166) is exactly 1.
    if (max(colour.r, max(colour.g, colour.b)) > 0.44) {
        float light = dot(linearRGB(colour), luma);
        float x = abs(uv.x - 0.5);
        float limit = mix(0.166, 0.255, smoothstep(uAmbient.w, 0.5, x));
        if (light > limit) colour *= pow(limit / light, 0.46);
    }
    fragColor = vec4(colour, 1.0);
}
