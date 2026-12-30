#include <metal_stdlib>
using namespace metal;

// Work in logical window coordinates so that a resize never stretches the art.
// The texture contains only the player's low-resolution, cached sleeve sample.
static float2 turn(float2 point, float angle) {
    float c;
    float s = sincos(angle, c);
    return float2(c * point.x - s * point.y, s * point.x + c * point.y);
}

kernel void pipoSleeves(texture2d<half, access::sample> previous [[texture(0)]],
                        texture2d<half, access::sample> current [[texture(1)]],
                        texture2d<half, access::write> light [[texture(2)]],
                        constant float4 &frame [[buffer(0)]],
                        uint2 p [[thread_position_in_grid]]) {
    float2 uv = (float2(p) + .5f) / float2(light.get_width(), light.get_height());
    float2 v = (uv - .5f) * frame.xy;
    float reach = saturate(1.f - length(v) / 900.f);
    v = turn(v, -3.25f * reach * reach);
    float t = frame.z;
    float span = max(frame.x, frame.y * .9f);
    float2 orbit = float2(.25f * span, 0);
    float2 origins[4] = {float2(0), -.1f * frame.xy, turn(orbit, -.135f * t),
                         turn(orbit, .09f * t) + float2(.05f * span)};
    float4 rates = float4(.09f, -.24f, .18f, -.12f);
    float4 sides = float4(1.25f, .8f, .5f, .25f) * span;
    constexpr sampler linearEdge(coord::normalized, address::clamp_to_edge, filter::linear);
    // All layers share one opaque print. Resolve the topmost projected sheet
    // before sampling, including at the very edges of a portrait window.
    float2 texel = float2(.5f);
    for (int i = 3; i >= 0; --i) {
        texel = turn(v - origins[i], -t * rates[i]) / sides[i] + .5f;
        if (all(abs(texel - .5f) <= .5f)) break;
    }
    half4 pixel = current.sample(linearEdge, texel);
    if (frame.w < 1.f) {
        pixel = mix(previous.sample(linearEdge, texel), pixel, half(frame.w));
    }
    light.write(half4(mix(half3(.4h), pixel.rgb, pixel.a), 1.h), p);
}

// Only on an interrupted fade. Keep the same straight-alpha, normalized
// sampling as pipoSleeves, before motion, blur, grading or EDR.
kernel void pipoSleeveBlend(texture2d<half, access::sample> previous [[texture(0)]],
                            texture2d<half, access::sample> current [[texture(1)]],
                            texture2d<half, access::write> output [[texture(2)]],
                            constant float4 &frame [[buffer(0)]],
                            uint2 p [[thread_position_in_grid]]) {
    constexpr sampler linearEdge(coord::normalized, address::clamp_to_edge, filter::linear);
    float2 uv = (float2(p) + .5f) / float2(output.get_width(), output.get_height());
    output.write(mix(previous.sample(linearEdge, uv), current.sample(linearEdge, uv),
                     half(frame.w)), p);
}

static float3 linearRGB(float3 srgb) {
    return select(srgb / 12.92f, pow((srgb + .055f) / 1.055f, float3(2.4f)),
                  srgb > .04045f);
}

kernel void pipoColour(texture2d<half, access::read> blurred [[texture(0)]],
                       texture2d<half, access::write> output [[texture(1)]],
                       constant float4 &ambient [[buffer(0)]],
                       uint2 p [[thread_position_in_grid]]) {
    float3 rgb = float3(blurred.read(p).rgb);
    const float3 luma = float3(.2126f, .7152f, .0722f);
    float grey = dot(rgb, luma);
    float3 chroma = grey + (rgb - grey) * 2.75f;
    float3 developed = (.5f + (chroma - .5f) * 1.9f) * .7f;
    // Retain the chroma of the ungraded image in deep shadows and soft whites.
    float3 colour = mix(.05f + .51f * saturate(developed), .09f + .62f * rgb, .23f);
    float low = 1.f - smoothstep(.09f, .39f, max3(colour.r, colour.g, colour.b));
    colour += low * (.048f + .31f * ambient.rgb);
    float light = dot(linearRGB(colour), luma);
    float x = abs((float(p.x) + .5f) / float(output.get_width()) - .5f);
    float limit = mix(.166f, .255f, smoothstep(ambient.w, .5f, x));
    colour *= min(1.f, pow(limit / max(.0001f, light), .46f));
    output.write(half4(half3(colour), 1.h), p);
}

// Only the side light is extended. The central lyrics, projected CD and
// transport have their own compositing and must remain completely uncovered.
kernel void pipoSideLight(texture2d<half, access::read> colour [[texture(0)]],
                          texture2d<half, access::write> high [[texture(1)]],
                          constant float4 &bounds [[buffer(0)]],
                          uint2 p [[thread_position_in_grid]]) {
    float2 uv = (float2(p) + .5f) / float2(high.get_width(), high.get_height());
    float edge = smoothstep(bounds.x, .5f, abs(uv.x - .5f));
    edge *= smoothstep(bounds.w, bounds.w + .08f, uv.y);
    edge *= 1.f - smoothstep(bounds.y - .18f, bounds.y, uv.y);
    float3 base = linearRGB(float3(colour.read(p).rgb));
    float brightest = max3(base.r, base.g, base.b);
    float peak = min(1.62f, bounds.z);
    float strength = smoothstep(.115f, .285f, brightest) * edge;
    strength *= smoothstep(1.f, 1.28f, peak);
    float3 radiance = base * (peak / max(brightest, .001f));
    high.write(half4(half3(radiance * strength), half(strength)), p);
}
