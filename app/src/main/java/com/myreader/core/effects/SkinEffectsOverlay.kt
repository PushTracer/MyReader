package com.myreader.core.effects

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.graphics.RuntimeShader
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.myreader.core.skin.EffectType
import com.myreader.core.skin.SkinConfig
import com.myreader.core.skin.argb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Wraps any screen with the active Skin's background color, optional custom image (with blur & dim scrim),
 * and the zero-allocation visual effects overlay.
 */
@Composable
fun SkinBackgroundScaffold(
    skin: SkinConfig,
    isReadingSurface: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val bgBitmap by produceState<ImageBitmap?>(initialValue = null, skin.backgroundImagePath) {
        val path = skin.backgroundImagePath?.takeIf { it.isNotBlank() }
        if (path == null) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            runCatching {
                val file = File(path)
                if (file.exists() && file.isFile) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, bounds)
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        var sample = 1
                        val maxSide = 1600
                        while (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide) {
                            sample *= 2
                        }
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                        }
                        BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
                    } else null
                } else null
            }.getOrNull()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(argb(skin.backgroundColor))
    ) {
        bgBitmap?.let { activeBgBitmap ->
            Image(
                bitmap = activeBgBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (skin.backgroundBlurDp > 0.5f) Modifier.blur(skin.backgroundBlurDp.dp)
                        else Modifier
                    )
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(argb(skin.backgroundColor).copy(alpha = skin.backgroundDimAlpha.coerceIn(0f, 0.92f)))
            )
        }

        val showEffect = skin.effectType != EffectType.NONE &&
            (!isReadingSurface || !skin.pauseEffectInReader || skin.effectType == EffectType.PAPER_GRAIN)

        if (showEffect) {
            SkinEffectsLayer(
                effectType = skin.effectType,
                intensity = if (isReadingSurface) skin.effectIntensity * 0.45f else skin.effectIntensity,
                speed = skin.effectSpeed,
                isDark = skin.isDark,
                accentColor = skin.effectColorOverride?.let { argb(it) } ?: argb(skin.primaryColor),
                secondaryColor = argb(skin.secondaryColor),
                modifier = Modifier.fillMaxSize()
            )
        }

        content()
    }
}

private const val MAX_PARTICLES = 64

private class ParticlePool(seed: Int = 42) {
    val x = FloatArray(MAX_PARTICLES)
    val y = FloatArray(MAX_PARTICLES)
    val size = FloatArray(MAX_PARTICLES)
    val speedY = FloatArray(MAX_PARTICLES)
    val driftX = FloatArray(MAX_PARTICLES)
    val phase = FloatArray(MAX_PARTICLES)
    val angle = FloatArray(MAX_PARTICLES)
    val spin = FloatArray(MAX_PARTICLES)
    val alpha = FloatArray(MAX_PARTICLES)

    init {
        val rng = Random(seed)
        for (i in 0 until MAX_PARTICLES) {
            x[i] = rng.nextFloat()
            y[i] = rng.nextFloat()
            size[i] = 0.45f + rng.nextFloat() * 0.95f
            speedY[i] = 0.025f + rng.nextFloat() * 0.055f
            driftX[i] = (rng.nextFloat() - 0.5f) * 0.04f
            phase[i] = rng.nextFloat() * (2f * PI.toFloat())
            angle[i] = rng.nextFloat() * 360f
            spin[i] = (rng.nextFloat() - 0.5f) * 65f
            alpha[i] = 0.35f + rng.nextFloat() * 0.65f
        }
    }

    fun step(dtSec: Float, speedScale: Float, upward: Boolean) {
        val step = dtSec * (0.35f + speedScale * 1.4f)
        for (i in 0 until MAX_PARTICLES) {
            phase[i] += step * 1.6f
            angle[i] = (angle[i] + spin[i] * step) % 360f
            val sway = sin(phase[i]) * 0.015f * step
            x[i] = (x[i] + driftX[i] * step + sway + 1f) % 1f
            if (upward) {
                y[i] -= speedY[i] * step * 0.65f
                if (y[i] < -0.05f) y[i] = 1.05f
            } else {
                y[i] += speedY[i] * step
                if (y[i] > 1.05f) y[i] = -0.05f
            }
        }
    }
}

private const val AURORA_AGSL_SHADER = """
    uniform float2 uResolution;
    uniform float uTime;
    uniform float uIntensity;
    uniform float4 uColorA;
    uniform float4 uColorB;

    half4 main(float2 fragCoord) {
        float2 uv = fragCoord / max(uResolution, float2(1.0, 1.0));
        float wave1 = sin(uv.x * 3.8 + uTime * 0.65) * 0.14 + cos(uv.x * 2.1 - uTime * 0.4) * 0.08;
        float band1 = exp(-pow((uv.y - (0.24 + wave1)) * 4.2, 2.0));
        float wave2 = cos(uv.x * 4.5 - uTime * 0.52) * 0.12 + sin(uv.x * 1.7 + uTime * 0.35) * 0.09;
        float band2 = exp(-pow((uv.y - (0.48 + wave2)) * 3.6, 2.0));

        float a1 = band1 * 0.42 * uIntensity;
        float a2 = band2 * 0.35 * uIntensity;
        float3 rgb = uColorA.rgb * a1 + uColorB.rgb * a2;
        float alpha = clamp(a1 + a2, 0.0, 1.0);
        return half4(half3(rgb), half(alpha));
    }
"""

@Composable
fun SkinEffectsLayer(
    effectType: EffectType,
    intensity: Float,
    speed: Float,
    isDark: Boolean,
    accentColor: Color,
    secondaryColor: Color,
    modifier: Modifier = Modifier
) {
    val clampedIntensity = intensity.coerceIn(0.05f, 1f)
    val clampedSpeed = speed.coerceIn(0.1f, 1.5f)
    val pool = remember(effectType) { ParticlePool(effectType.ordinal * 97 + 13) }
    val grainDots = remember {
        val rng = Random(2026)
        FloatArray(360) { rng.nextFloat() }
    }
    var elapsedSec by remember(effectType) { mutableFloatStateOf(0f) }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var isPowerSaveMode by remember {
        mutableStateOf(
            runCatching {
                (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
            }.getOrDefault(false)
        )
    }
    var isLifecycleStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    DisposableEffect(context) {
        val powerManager = runCatching { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }.getOrNull()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                isPowerSaveMode = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
            }
        }
        val registered = runCatching {
            val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
            true
        }.getOrDefault(false)
        onDispose {
            if (registered) {
                runCatching { context.unregisterReceiver(receiver) }
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isLifecycleStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val animated = effectType != EffectType.NONE &&
        effectType != EffectType.PAPER_GRAIN &&
        !isPowerSaveMode &&
        isLifecycleStarted
    LaunchedEffect(effectType, clampedSpeed, animated) {
        if (!animated) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    elapsedSec += dt
                    val upward = effectType == EffectType.FIREFLIES || effectType == EffectType.STARLIGHT
                    pool.step(dt, clampedSpeed, upward)
                }
                lastNanos = frameNanos
            }
        }
    }

    val auroraShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(AURORA_AGSL_SHADER) }.getOrNull()
        } else null
    }

    val petalPath = remember { Path() }

    Canvas(modifier = modifier.graphicsLayer { }) {
        // Read elapsedSec inside DrawScope so ONLY draw phase invalidates (zero recomposition!)
        val tick = elapsedSec
        if (size.width < 1f || size.height < 1f) return@Canvas
        val activeCount = (10 + (MAX_PARTICLES - 10) * clampedIntensity).toInt().coerceIn(8, MAX_PARTICLES)
        runCatching {
            when (effectType) {
                EffectType.NONE -> Unit
                EffectType.PAPER_GRAIN -> drawPaperGrain(grainDots, isDark, clampedIntensity)
                EffectType.SAKURA -> drawSakura(pool, activeCount, petalPath, accentColor, clampedIntensity)
                EffectType.SNOW -> drawSnow(pool, activeCount, isDark, clampedIntensity)
                EffectType.FIREFLIES -> drawFireflies(pool, activeCount, accentColor, clampedIntensity)
                EffectType.STARLIGHT -> drawStarlight(pool, activeCount, accentColor, secondaryColor, isDark, clampedIntensity)
                EffectType.AURORA -> drawAurora(auroraShader, tick, clampedSpeed, clampedIntensity, accentColor, secondaryColor)
                EffectType.INK_MIST -> drawInkMist(pool, activeCount.coerceAtMost(12), isDark, accentColor, clampedIntensity)
            }
        }
    }
}

private fun DrawScope.drawPaperGrain(dots: FloatArray, isDark: Boolean, intensity: Float) {
    val tint = if (isDark) Color.White else Color(0xFF5A4632)
    val baseAlpha = (if (isDark) 0.04f else 0.055f) * intensity
    var i = 0
    while (i + 2 < dots.size) {
        val cx = dots[i] * size.width
        val cy = dots[i + 1] * size.height
        val r = 0.8f + dots[i + 2] * 2.1f
        drawCircle(
            color = tint.copy(alpha = baseAlpha * (0.5f + dots[i + 2])),
            radius = r,
            center = Offset(cx, cy)
        )
        i += 3
    }
    // Editorial warm corner vignette
    drawRect(
        brush = Brush.radialGradient(
            colors = listOf(Color.Transparent, tint.copy(alpha = 0.09f * intensity)),
            center = Offset(size.width * 0.5f, size.height * 0.45f),
            radius = maxOf(size.width, size.height) * 0.82f
        )
    )
}

private fun DrawScope.drawSakura(
    pool: ParticlePool,
    count: Int,
    petalPath: Path,
    accent: Color,
    intensity: Float
) {
    val petalBase = Color(0xFFFFB7C5)
    for (i in 0 until count) {
        val cx = pool.x[i] * size.width
        val cy = pool.y[i] * size.height
        val r = (7f + pool.size[i] * 8f) * (0.75f + intensity * 0.35f)
        val squash = 0.45f + 0.55f * kotlin.math.abs(cos(pool.phase[i]))
        val col = if (i % 3 == 0) accent.copy(alpha = pool.alpha[i] * 0.45f * intensity)
        else petalBase.copy(alpha = pool.alpha[i] * 0.65f * intensity)

        rotate(degrees = pool.angle[i], pivot = Offset(cx, cy)) {
            petalPath.reset()
            petalPath.moveTo(cx, cy - r)
            petalPath.cubicTo(
                cx + r * 0.9f * squash, cy - r * 0.4f,
                cx + r * 0.8f * squash, cy + r * 0.6f,
                cx, cy + r
            )
            petalPath.cubicTo(
                cx - r * 0.8f * squash, cy + r * 0.6f,
                cx - r * 0.9f * squash, cy - r * 0.4f,
                cx, cy - r
            )
            drawPath(petalPath, color = col)
        }
    }
}

private fun DrawScope.drawSnow(pool: ParticlePool, count: Int, isDark: Boolean, intensity: Float) {
    val snowColor = if (isDark) Color(0xFFEAF3FF) else Color(0xFFA8C5E2)
    // Zero-allocation dual-circle soft glow (no per-frame Shader/Brush allocation!)
    for (i in 0 until count) {
        val cx = pool.x[i] * size.width
        val cy = pool.y[i] * size.height
        val r = 2.4f + pool.size[i] * 4.8f
        val a = pool.alpha[i] * (if (isDark) 0.55f else 0.45f) * intensity
        val center = Offset(cx, cy)
        drawCircle(color = snowColor.copy(alpha = a * 0.28f), radius = r * 1.9f, center = center)
        drawCircle(color = snowColor.copy(alpha = a), radius = r * 0.85f, center = center)
    }
}

private fun DrawScope.drawFireflies(pool: ParticlePool, count: Int, accent: Color, intensity: Float) {
    val glow = Color(0xFFFFDE7A)
    // Zero-allocation triple-halo glow for silky 120fps rendering
    for (i in 0 until count) {
        val cx = pool.x[i] * size.width
        val cy = pool.y[i] * size.height
        val pulse = 0.35f + 0.65f * ((sin(pool.phase[i] * 1.4f) + 1f) * 0.5f)
        val r = 4.5f + pool.size[i] * 9.5f
        val coreColor = if (i % 4 == 0) accent else glow
        val center = Offset(cx, cy)
        val pAlpha = pulse * intensity
        drawCircle(color = coreColor.copy(alpha = 0.12f * pAlpha), radius = r * 2.1f, center = center)
        drawCircle(color = coreColor.copy(alpha = 0.28f * pAlpha), radius = r * 1.15f, center = center)
        drawCircle(color = coreColor.copy(alpha = 0.72f * pAlpha), radius = r * 0.45f, center = center)
    }
}

private fun DrawScope.drawStarlight(
    pool: ParticlePool,
    count: Int,
    accent: Color,
    secondary: Color,
    isDark: Boolean,
    intensity: Float
) {
    val base = if (isDark) Color.White else accent
    for (i in 0 until count) {
        val cx = pool.x[i] * size.width
        val cy = pool.y[i] * size.height
        val twinkle = 0.25f + 0.75f * ((sin(pool.phase[i] * 2.1f) + 1f) * 0.5f)
        val r = 1.5f + pool.size[i] * 3.5f
        val col = when (i % 3) {
            0 -> accent
            1 -> secondary
            else -> base
        }.copy(alpha = twinkle * 0.7f * intensity)

        drawCircle(color = col, radius = r * 0.6f, center = Offset(cx, cy))
        if (i % 4 == 0) {
            val ray = r * 3.2f * twinkle
            drawLine(col, Offset(cx - ray, cy), Offset(cx + ray, cy), strokeWidth = 1.2f)
            drawLine(col, Offset(cx, cy - ray), Offset(cx, cy + ray), strokeWidth = 1.2f)
        }
    }
}

private fun DrawScope.drawAurora(
    shader: RuntimeShader?,
    elapsedSec: Float,
    speed: Float,
    intensity: Float,
    accent: Color,
    secondary: Color
) {
    val shaderDrawn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && shader != null && size.width > 1f && size.height > 1f) {
        runCatching {
            shader.setFloatUniform("uResolution", size.width, size.height)
            shader.setFloatUniform("uTime", elapsedSec * (0.5f + speed))
            shader.setFloatUniform("uIntensity", intensity)
            shader.setFloatUniform("uColorA", accent.red, accent.green, accent.blue, 1f)
            shader.setFloatUniform("uColorB", secondary.red, secondary.green, secondary.blue, 1f)
            drawRect(brush = ShaderBrush(shader), size = Size(size.width, size.height))
            true
        }.getOrDefault(false)
    } else false

    if (!shaderDrawn) {
        val t = elapsedSec * (0.4f + speed * 0.6f)
        val c1 = Offset(size.width * (0.3f + 0.22f * sin(t)), size.height * (0.22f + 0.08f * cos(t * 0.8f)))
        val c2 = Offset(size.width * (0.72f + 0.2f * cos(t * 0.7f)), size.height * (0.42f + 0.1f * sin(t * 0.9f)))
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(accent.copy(alpha = 0.28f * intensity), Color.Transparent),
                center = c1,
                radius = maxOf(size.width, size.height) * 0.65f
            )
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(secondary.copy(alpha = 0.24f * intensity), Color.Transparent),
                center = c2,
                radius = maxOf(size.width, size.height) * 0.6f
            )
        )
    }
}

private fun DrawScope.drawInkMist(
    pool: ParticlePool,
    count: Int,
    isDark: Boolean,
    accent: Color,
    intensity: Float
) {
    val mistColor = if (isDark) accent else Color(0xFF5D4B3B)
    // Zero-allocation layered watercolor puffs
    for (i in 0 until count) {
        val cx = pool.x[i] * size.width
        val cy = pool.y[i] * size.height
        val r = 80f + pool.size[i] * 120f
        val center = Offset(cx, cy)
        drawCircle(color = mistColor.copy(alpha = 0.022f * intensity), radius = r, center = center)
        drawCircle(color = mistColor.copy(alpha = 0.028f * intensity), radius = r * 0.62f, center = center)
    }
}
