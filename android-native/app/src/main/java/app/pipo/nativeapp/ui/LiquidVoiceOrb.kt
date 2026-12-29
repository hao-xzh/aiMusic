package app.pipo.nativeapp.ui

import android.animation.ValueAnimator
import android.graphics.RuntimeShader
import android.os.Build
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.voice.LiveAudioVisualFrame
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.exp
import kotlin.math.sqrt

private val VoiceMilk = Color(0xFFF8F3E9)

/** Measured PCM lifts local liquid crests; most of the circular body stays still. */
@Composable
internal fun LiquidVoiceOrb(pigment: Color, energy: Float, waveform: List<Float>, modifier: Modifier = Modifier) {
    val aboveNoise = (energy.coerceIn(0f, 1f) - 0.004f).coerceAtLeast(0f)
    val speechEnergy = aboveNoise / (aboveNoise + 0.055f)
    val samples = remember { FloatArray(LiveAudioVisualFrame.POINT_COUNT) }
    val target = remember(waveform, energy) { waveformTarget(waveform, energy) }
    val latestSamples by rememberUpdatedState(target)
    val motion = remember { mutableFloatStateOf(0f) }
    val latestEnergy by rememberUpdatedState(speechEnergy)
    // This is the active call visualizer, not a window transition. Keep its
    // interior moving even when the system's animator duration scale is zero.
    LaunchedEffect(Unit) {
        var previous = withFrameNanos { it }
        var envelope = 0f
        val velocity = FloatArray(samples.size)
        val acceleration = FloatArray(samples.size)
        var previousInput: FloatArray? = null
        var alignedPcm = FloatArray(samples.size)
        var alignedInput = FloatArray(samples.size)
        while (isActive) {
            withFrameNanos { now ->
                val delta = ((now - previous) / 1_000_000_000f).coerceIn(0f, 0.05f)
                envelope += (latestEnergy - envelope) * (1f - exp(-delta / 0.08f))
                if (latestSamples !== previousInput) {
                    // Oscilloscope-style phase alignment keeps moving PCM windows
                    // from spinning or tearing the same voiced waveform around the rim.
                    alignedPcm = alignPcmWaveform(latestSamples, alignedPcm)
                    alignedInput = localPcmCrests(alignedPcm, samples)
                    previousInput = latestSamples
                }
                // Neighbouring parts of the liquid pull on each other. Inertia
                // lifts a crest, viscosity settles it, and the base circle stays put.
                val steps = ceil(delta / 0.004f).toInt().coerceAtLeast(1)
                val step = delta / steps
                repeat(steps) {
                    for (index in samples.indices) {
                        val left = samples[(index + samples.size - 1) % samples.size]
                        val right = samples[(index + 1) % samples.size]
                        acceleration[index] = (alignedInput[index] - samples[index]) * 1800f +
                            (left + right - 2f * samples[index]) * 450f - velocity[index] * 50f
                    }
                    for (index in samples.indices) {
                        velocity[index] += acceleration[index] * step
                        samples[index] = (samples[index] + velocity[index] * step).coerceIn(-1f, 1f)
                    }
                }
                motion.floatValue += delta * (0.85f + envelope * 0.45f)
                previous = now
            }
        }
    }
    val renderer = remember {
        val result = if (Build.VERSION.SDK_INT >= 33) runCatching { LiquidShader() } else null
        DiagnosticsLogStore.record("live_voice", "orb_renderer", mapOf(
            "renderer" to if (result?.isSuccess == true) "agsl" else "canvas",
            "systemAnimatorsEnabled" to ValueAnimator.areAnimatorsEnabled(),
            "shaderError" to result?.exceptionOrNull()?.message?.take(240),
        ))
        result?.getOrNull()
    }
    val contour = remember { Path() }
    val ribbon = remember { Path() }
    Canvas(modifier.semantics { contentDescription = "边缘随声音泛起柔和波峰的封面色与乳白液态球" }) {
        val time = motion.floatValue
        updateWaveContour(contour, samples)
        if (Build.VERSION.SDK_INT >= 33 && renderer != null) {
            with(renderer) { paintOrb(pigment, time, contour) }
        } else {
            paintCanvasOrb(pigment, time, contour, ribbon)
        }
    }
}

private fun alignPcmWaveform(input: FloatArray, reference: FloatArray): FloatArray {
    var bestShift = 0
    var bestScore = -Float.MAX_VALUE
    for (shift in input.indices) {
        var score = 0f
        for (index in input.indices) score += input[(index + shift) % input.size] * reference[index]
        if (score > bestScore) {
            bestScore = score
            bestShift = shift
        }
    }
    // A circular shift of measured samples only: no random values or timed phase.
    return FloatArray(input.size) { input[(it + bestShift) % input.size] }
}

private fun waveformTarget(waveform: List<Float>, energy: Float): FloatArray {
    val count = LiveAudioVisualFrame.POINT_COUNT
    if (waveform.size != count) return FloatArray(count)
    val mean = waveform.sum() / count
    val gate = ((energy - 0.004f) / 0.006f).coerceIn(0f, 1f)
    return FloatArray(count) { index ->
        val sample = (waveform[index] - mean).coerceIn(-1f, 1f)
        // Fixed gain, not per-frame normalization: quiet sounds stay quiet.
        sample / (abs(sample) + 0.05f) * gate
    }
}

private fun localPcmCrests(input: FloatArray, reference: FloatArray): FloatArray {
    val count = input.size
    val result = FloatArray(count)
    fun distance(a: Int, b: Int): Int {
        val direct = abs(a - b)
        return minOf(direct, count - direct)
    }
    // Pick measured positive crests, with a small preference for the currently
    // raised area. A new PCM window must not scatter bumps around the whole rim.
    val candidates = input.indices.filter { index ->
        input[index] > 0.025f && input[index] >= input[(index + count - 1) % count] &&
            input[index] > input[(index + 1) % count]
    }.sortedByDescending { input[it] + reference[it].coerceAtLeast(0f) * 0.24f }
    val primary = candidates.firstOrNull() ?: return result
    val secondary = candidates.firstOrNull {
        distance(it, primary) >= 14 && input[it] >= input[primary] * 0.80f
    }
    for (peak in listOfNotNull(primary, secondary)) {
        val height = input[peak]
        var left = 1
        var right = 1
        while (left < 5 && input[(peak + count - left) % count] > height * 0.35f) left++
        while (right < 5 && input[(peak + right) % count] > height * 0.35f) right++
        // Narrower/wider measured crests retain that difference. Compact support
        // leaves the rest of the body circular, instead of wrapping PCM all around it.
        val reach = (2.5f + (left + right) * 0.25f).coerceIn(3f, 5f)
        for (index in input.indices) {
            val q = distance(index, peak) / reach
            if (q >= 1f) continue
            val shoulder = 1f - q
            // C2 compact curve: rounded pointed top and a liquid join into the body.
            val crest = shoulder * shoulder * shoulder * shoulder * (1f + 4f * q)
            result[index] = maxOf(result[index], height * crest)
        }
    }
    return result
}

private fun DrawScope.updateWaveContour(contour: Path, samples: FloatArray) {
    val count = samples.size
    val unit = size.minDimension * 0.5f
    val angleStep = 2f * PI.toFloat() / count
    val radii = FloatArray(count) { index ->
        val wave = samples[index]
        val crest = wave * sqrt(abs(wave))
        unit * (0.78f + crest * if (crest >= 0f) 0.20f else 0.065f)
    }
    fun slope(index: Int): Float {
        val left = radii[index] - radii[(index + count - 1) % count]
        val right = radii[(index + 1) % count] - radii[index]
        // A shape-preserving tangent meets at each real peak without clipping
        // a plateau into it or adding an overshooting peak between samples.
        return if (left * right <= 0f) 0f else 2f * left * right / (left + right)
    }
    contour.reset()
    for (index in 0 until count) {
        val next = (index + 1) % count
        val angle = index * angleStep
        val nextAngle = next * angleStep
        val radial = Offset(cos(angle), sin(angle))
        val nextRadial = Offset(cos(nextAngle), sin(nextAngle))
        val point = center + radial * radii[index]
        val nextPoint = center + nextRadial * radii[next]
        val tangent = radial * slope(index) + Offset(-radial.y, radial.x) * (radii[index] * angleStep)
        val nextTangent = nextRadial * slope(next) +
            Offset(-nextRadial.y, nextRadial.x) * (radii[next] * angleStep)
        val control1 = point + tangent / 3f
        val control2 = nextPoint - nextTangent / 3f
        if (index == 0) contour.moveTo(point.x, point.y)
        // Joined cubic curves share their tangents, including at the seam.
        // No line segments: the taller, narrower PCM peaks keep rounded tips.
        contour.cubicTo(control1.x, control1.y, control2.x, control2.y, nextPoint.x, nextPoint.y)
    }
    contour.close()
}

@RequiresApi(33)
private class LiquidShader {
    private val shader = RuntimeShader(LIQUID_SHADER)
    private val brush = ShaderBrush(shader)

    fun DrawScope.paintOrb(pigment: Color, time: Float, contour: Path) {
        shader.setFloatUniform("resolution", size.width, size.height)
        shader.setFloatUniform("time", time)
        shader.setColorUniform("pigment", pigment.toArgb())
        shader.setColorUniform("milk", VoiceMilk.toArgb())
        drawPath(contour, brush)
    }
}

/** API 26–32 fallback keeps opaque pigment folds and fine strands, without blur. */
private fun DrawScope.paintCanvasOrb(
    pigment: Color, time: Float, contour: Path, ribbon: Path,
) {
    val center = center
    val unit = size.minDimension * 0.5f
    val radius = unit * 0.78f
    clipPath(contour) {
        drawRect(Brush.linearGradient(listOf(lerp(pigment, VoiceMilk, 0.12f), pigment),
            Offset(center.x - radius, center.y - radius), Offset(center.x + radius, center.y + radius)))
        for (layer in 0..3) {
            val offset = (layer - 1.5f) * 0.36f + sin(time * 0.48f + layer * 1.7f) * 0.20f
            val drift = sin(time * 0.72f + layer * 1.25f) * 0.42f
            ribbon.reset()
            ribbon.moveTo(center.x - radius * 1.3f, center.y + radius * (offset - 0.65f))
            ribbon.cubicTo(center.x + radius * (0.90f + drift), center.y + radius * (offset - 0.90f),
                center.x - radius * (0.90f - drift), center.y + radius * (offset + 0.35f),
                center.x + radius * 0.20f, center.y + radius * (offset + 0.45f))
            ribbon.cubicTo(center.x + radius * (0.85f + drift), center.y + radius * (offset + 0.60f),
                center.x + radius * (0.60f - drift), center.y + radius * (offset - 0.40f),
                center.x + radius * 1.3f, center.y + radius * (offset + 0.20f))
            val width = radius * (if (layer % 2 == 0) 0.25f else 0.12f) *
                (1f + 0.35f * sin(time * 0.65f + layer * 1.6f))
            drawPath(ribbon, VoiceMilk, style = Stroke(width))
            drawPath(ribbon, lerp(pigment, VoiceMilk, 0.35f), style = Stroke(width * 0.12f))
        }
        drawRect(Brush.radialGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.07f)),
            center + Offset(-radius * 0.22f, -radius * 0.25f), radius * 1.5f))
    }
}

private const val LIQUID_SHADER = """
uniform float2 resolution;
uniform float time;
layout(color) uniform half4 pigment;
layout(color) uniform half4 milk;

float2 rotateFlow(float2 p, float angle) {
    float s = sin(angle);
    float c = cos(angle);
    return float2(c * p.x - s * p.y, s * p.x + c * p.y);
}

// Smooth advection stretches both pigment masses and their fine contact strands.
void advect(inout float2 p, inout float2 dx, inout float2 dy, float2 center, float turn, float radius) {
    float2 delta = p - center;
    float angle = turn * exp(-dot(delta, delta) / (radius * radius));
    float2 rotated = rotateFlow(delta, angle);
    float2 tangent = float2(-rotated.y, rotated.x);
    float2 gradient = (-2.0 * angle / (radius * radius)) * delta;
    // Carry the pixel footprint through the flow so stretched fine strands
    // fade smoothly at small sizes instead of turning into sparkling broken lines.
    dx = rotateFlow(dx, angle) + tangent * dot(gradient, dx);
    dy = rotateFlow(dy, angle) + tangent * dot(gradient, dy);
    p = center + rotated;
}

float pigmentSeed(float2 p) {
    float3 h = fract(float3(p.x, p.y, p.x) * 0.1031);
    h += dot(h, h.yzx + 33.33);
    return fract((h.x + h.y) * h.z);
}

// Low-frequency pigment variation, with an analytic gradient for edge filtering.
float3 pigmentFlow(float2 p) {
    float2 cell = floor(p);
    float2 f = fract(p);
    float2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    float2 du = 30.0 * f * f * (f * (f - 2.0) + 1.0);
    float a = pigmentSeed(cell);
    float b = pigmentSeed(cell + float2(1.0, 0.0));
    float c = pigmentSeed(cell + float2(0.0, 1.0));
    float d = pigmentSeed(cell + float2(1.0, 1.0));
    float crossTerm = a - b - c + d;
    return float3(a + (b - a) * u.x + (c - a) * u.y + crossTerm * u.x * u.y,
        ((b - a) + crossTerm * u.y) * du.x,
        ((c - a) + crossTerm * u.x) * du.y);
}

half4 main(float2 position) {
    float2 uv = (position - resolution * 0.5) / (min(resolution.x, resolution.y) * 0.5);
    float feather = 2.0 / min(resolution.x, resolution.y);
    // The shared PCM contour supplies the antialiased boundary on both renderers.
    // The material itself has no animated outline or angular oscillators.
    float2 p = uv / 0.78;
    float depth = sqrt(max(0.0, 1.0 - dot(p, p)));
    float t = time * 0.75;
    float2 q = p;
    float2 dx = float2(feather / 0.78, 0.0);
    float2 dy = float2(0.0, feather / 0.78);
    // Several unequal moving currents stretch and fold the pigment locally;
    // there is no rigid rotation of a fixed striped texture.
    advect(q, dx, dy, float2(-0.28 + 0.20 * sin(t * 0.73), 0.22 * cos(t * 0.61)),
        2.3 + 1.1 * sin(t * 0.57), 1.05);
    advect(q, dx, dy, float2(0.44 + 0.14 * cos(t * 0.67), -0.30 + 0.20 * sin(t * 0.49)),
        -2.5 + 0.95 * cos(t * 0.63), 0.78);
    advect(q, dx, dy, float2(-0.25 + 0.18 * sin(t * 0.41), 0.49 + 0.12 * cos(t * 0.83)),
        1.8 + 0.85 * sin(t * 0.71), 0.62);
    float2 drift = float2(t * 0.11, -t * 0.08);
    float3 broadFlow = pigmentFlow(q * 2.6 + float2(4.7, 2.3) + drift);
    float3 smallFlow = pigmentFlow(q * 5.1 + float2(8.2, 5.1) + drift * 0.7);
    float field = broadFlow.x * 0.74 + smallFlow.x * 0.26;
    float2 fieldGradient = broadFlow.yz * 1.924 + smallFlow.yz * 1.326;
    float footprint = abs(dot(fieldGradient, dx)) + abs(dot(fieldGradient, dy));
    float diffusion = 0.035 + min(0.10, footprint * 0.55);
    // Most of each pigment stays opaque. Only a narrow contact zone diffuses;
    // thin, stretched veins share the same flow instead of floating over a blur.
    float mixture = smoothstep(0.54 - diffusion, 0.54 + diffusion, field);
    float contact = 1.0 - smoothstep(0.025, 0.12, abs(field - 0.54));
    float strandPhase = field * 95.0 + broadFlow.x * 6.0;
    float strandWidth = min(0.35, footprint * 45.0);
    float strands = smoothstep(0.82 - strandWidth, 0.96 + strandWidth,
        sin(strandPhase));
    strands *= 1.0 - smoothstep(0.008, 0.028, footprint);
    mixture = mix(mixture, 1.0 - mixture, strands * contact * 0.55);
    float pigmentDensity = 0.88 + 0.12 * smallFlow.x;
    float milkDensity = 0.94 + 0.06 * broadFlow.x;
    float3 pigmentLinear = pow(max(float3(pigment.rgb) * pigmentDensity, float3(0.0)), float3(2.2));
    float3 milkLinear = pow(float3(milk.rgb) * milkDensity, float3(2.2));
    float3 color = pow(mix(pigmentLinear, milkLinear, mixture), float3(1.0 / 2.2));
    float light = 0.78 + depth * 0.22 - p.x * 0.018 - p.y * 0.025;
    color *= light;
    float glint = pow(max(0.0, dot(float3(p, depth), normalize(float3(-0.35, -0.45, 0.82)))), 24.0);
    color = mix(color, float3(milk.rgb), glint * 0.15);
    return half4(color, 1.0);
}
"""
