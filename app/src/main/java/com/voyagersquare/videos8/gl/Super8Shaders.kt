package com.voyagersquare.videos8.gl

/**
 * Multi-pass OpenGL ES 3.00 shaders for physically inspired Super 8 film emulation.
 *
 * Calibrated directly against quantitative measurements from 12 original Super 8
 * reference frames (1976 Kodachrome 40, Kodak Vision3 50D, and Vision3 200T/500T NY):
 * - Pass 1 (OPTICS): 4:3 center crop, per-frame gate weave, lateral chromatic aberration,
 *   and radial spherical optical softness (center soft-focus + corner MTF falloff).
 * - Pass 2A & 2B (HALATION): Two-stage separable 13-tap Gaussian highlight scatter.
 * - Pass 3 (FILM GRADE): Emulsion exposure & micro-flicker, warm red-orange halation +
 *   milky bloom, 3-zone color grading & tone curve (lifted toe + soft shoulder),
 *   spatially clumped luminance-dependent film grain (80% luma / 20% chroma dye clouds),
 *   optical vignette, and optional authentic Super 8 overscan gate with left sprocket.
 */
object Super8Shaders {

    const val FULLSCREEN_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
out vec2 vUv;
void main() {
    vUv = aTexCoord;
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

    /**
     * Pass 1: Camera OES input -> Optical Lens Emulation FBO (1440x1080)
     * Removes harsh digital smartphone sharpness via gentle center spherical blur +
     * progressive corner softness and subtle lateral R/B chromatic aberration.
     */
    const val OPTICS_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform mat4 uStMatrix;
uniform mat4 uCropMatrix;
uniform vec2 uTexelSize;         // (1.0 / 1440.0, 1.0 / 1080.0)
uniform float uLensSoftness;     // 0.0 .. 1.0
uniform float uChromaticAberration; // 0.0 .. 1.0
uniform vec2 uGateWeaveOffset;   // subtle per-film-frame XY gate jitter

vec3 sampleCamera(vec2 uv) {
    vec2 clamped = clamp(uv, vec2(0.001), vec2(0.999));
    vec4 cropUv = uCropMatrix * vec4(clamped, 0.0, 1.0);
    vec4 finalUv = uStMatrix * vec4(cropUv.xy, 0.0, 1.0);
    return texture(uCameraTex, clamp(finalUv.xy, vec2(0.001), vec2(0.999))).rgb;
}

void main() {
    // Apply subtle Super 8 mechanical gate weave
    vec2 uv = vUv + uGateWeaveOffset;

    // Aspect-corrected radial distance from optical center (0 at center, ~1 at corners)
    vec2 centered = uv - vec2(0.5);
    vec2 radialVec = vec2(centered.x * 1.3333, centered.y);
    float r2 = dot(radialVec, radialVec);
    float r = sqrt(r2);

    // Super 8 lens MTF profile: slight optical softness even at center,
    // increasing progressively toward corners (matching measured Edge/Center ~0.72-0.84)
    float baseBlurPx = mix(0.25, 1.35, uLensSoftness);
    float edgeBlurPx = mix(0.35, 3.20, uLensSoftness) * smoothstep(0.18, 0.92, r);
    float blurPx = baseBlurPx + edgeBlurPx;
    vec2 stepUv = uTexelSize * blurPx;

    // 9-tap circular optical PSF (weighted center + ring for natural spherical bokeh softness)
    vec3 acc = sampleCamera(uv) * 0.28;
    acc += sampleCamera(uv + vec2( stepUv.x,  0.0))       * 0.11;
    acc += sampleCamera(uv + vec2(-stepUv.x,  0.0))       * 0.11;
    acc += sampleCamera(uv + vec2( 0.0,  stepUv.y))       * 0.11;
    acc += sampleCamera(uv + vec2( 0.0, -stepUv.y))       * 0.11;
    acc += sampleCamera(uv + vec2( stepUv.x,  stepUv.y) * 0.78) * 0.07;
    acc += sampleCamera(uv + vec2(-stepUv.x,  stepUv.y) * 0.78) * 0.07;
    acc += sampleCamera(uv + vec2( stepUv.x, -stepUv.y) * 0.78) * 0.07;
    acc += sampleCamera(uv + vec2(-stepUv.x, -stepUv.y) * 0.78) * 0.07;

    // Subtle lateral chromatic aberration (vintage C-mount / Super 8 zoom dispersion at corners)
    float caPx = uChromaticAberration * (0.45 + 0.55 * uLensSoftness) * 2.2 * r2;
    if (caPx > 0.08) {
        vec2 caDir = normalize(centered + vec2(1e-5)) * uTexelSize * caPx;
        float rCh = sampleCamera(uv + caDir).r;
        float bCh = sampleCamera(uv - caDir).b;
        acc.r = mix(acc.r, rCh, 0.65);
        acc.b = mix(acc.b, bCh, 0.65);
    }

    fragColor = vec4(acc, 1.0);
}
"""

    /**
     * Pass 2A: Highlight extraction + horizontal wide Gaussian blur (half-res 720x540).
     */
    const val HALATION_EXTRACT_H_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSourceTex;
uniform vec2 uTexelSize; // (1.0 / 720.0, 1.0 / 540.0)

vec3 extractBright(vec2 uv) {
    vec3 c = texture(uSourceTex, clamp(uv, vec2(0.002), vec2(0.998))).rgb;
    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
    // Smooth threshold captures bright skies, headlights, white shirts, and strong edge reflections
    float mask = smoothstep(0.62, 0.96, luma);
    return c * mask;
}

void main() {
    float weights[7] = float[](0.19648, 0.17571, 0.12170, 0.06598, 0.02800, 0.00930, 0.00242);
    vec3 sum = extractBright(vUv) * weights[0];
    for (int i = 1; i < 7; i++) {
        vec2 off = vec2(float(i) * 2.15 * uTexelSize.x, 0.0);
        sum += extractBright(vUv + off) * weights[i];
        sum += extractBright(vUv - off) * weights[i];
    }
    fragColor = vec4(sum, 1.0);
}
"""

    /**
     * Pass 2B: Vertical wide Gaussian blur to complete 2D isotropic halation scatter.
     */
    const val HALATION_BLUR_V_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uHorizTex;
uniform vec2 uTexelSize; // (1.0 / 720.0, 1.0 / 540.0)

void main() {
    float weights[7] = float[](0.19648, 0.17571, 0.12170, 0.06598, 0.02800, 0.00930, 0.00242);
    vec3 sum = texture(uHorizTex, vUv).rgb * weights[0];
    for (int i = 1; i < 7; i++) {
        vec2 off = vec2(0.0, float(i) * 2.15 * uTexelSize.y);
        sum += texture(uHorizTex, clamp(vUv + off, vec2(0.002), vec2(0.998))).rgb * weights[i];
        sum += texture(uHorizTex, clamp(vUv - off, vec2(0.002), vec2(0.998))).rgb * weights[i];
    }
    fragColor = vec4(sum, 1.0);
}
"""

    /**
     * Pass 3: Photochemical Emulsion Grading, Clumped Silver-Halide Film Grain,
     * Exposure Flicker, Optical Vignette, and Optional Super 8 Overscan Gate.
     */
    const val FILM_GRADE_FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uOpticsTex;
uniform sampler2D uHalationTex;

uniform vec2 uResolution;      // (1440.0, 1080.0)
uniform float uFilmFrameIndex; // increments strictly at 18 fps or 24 fps
uniform float uExposureGain;   // 2^EV * microFlicker

// Stock color science uniforms
uniform float uBlackFloor;
uniform float uWhiteCeiling;
uniform float uContrast;
uniform float uSaturation;
uniform vec3 uShadowTint;
uniform vec3 uMidtoneTint;
uniform vec3 uHighlightTint;
uniform float uWarmPop;

// Film grain & halation uniforms
uniform float uGrainAmount;     // 0.0 .. 1.0
uniform float uGrainCellScale;  // ~1.65 .. 2.05 px clump size
uniform float uHalationAmount;  // 0.0 .. 1.0
uniform float uHalationWarmth;  // 0.0 (milky bloom) .. 1.0 (warm red-orange halation)
uniform float uVignetteStrength;
uniform int uGateMode;          // 0 = CLEAN_4_3, 1 = SUPER8_OVERSCAN

// Fast, artifact-free 2D hash returning [0, 1)
float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

// Smooth value noise for organic spatially correlated film dye clouds
float valueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

// Rounded rectangle signed distance field (negative inside, positive outside)
float sdRoundedBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + vec2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

// Photographic film characteristic S-curve with soft highlight shoulder roll-off
vec3 applyFilmCurve(vec3 x, float contrast, float blackFloor, float whiteCeiling) {
    // Soft highlight shoulder compression (prevents harsh digital white clipping)
    vec3 compressed = x / (vec3(1.0) + max(x - vec3(0.72), vec3(0.0)) * 0.55);
    // Gentle S-curve pivoted around 0.42 film mid-grey
    vec3 pivot = vec3(0.42);
    vec3 s = (compressed - pivot) * contrast + pivot;
    // Smooth toe & shoulder clamp
    s = clamp(s, 0.0, 1.0);
    // Smooth soft-knee shoulder into stock white ceiling & toe lift into stock black floor
    vec3 shoulder = s - 0.14 * s * s * s;
    shoulder = shoulder / (1.0 - 0.14);
    return mix(vec3(blackFloor), vec3(whiteCeiling), clamp(shoulder, 0.0, 1.0));
}

void main() {
    vec2 uv = vUv;

    // 1. Sample optically softened camera image & halation scatter
    vec3 base = texture(uOpticsTex, uv).rgb;
    vec3 halo = texture(uHalationTex, uv).rgb;

    // Apply exposure EV and subtle rotary-shutter exposure breathing
    base = clamp(base * uExposureGain, 0.0, 1.35);

    // 2. Add Super 8 emulsion halation (red-orange base bounce) + vintage milky bloom
    if (uHalationAmount > 0.001) {
        vec3 redOrangeTint = vec3(1.00, 0.30, 0.10);
        vec3 milkyTint = vec3(1.00, 0.96, 0.90);
        vec3 halationColor = mix(milkyTint, redOrangeTint, uHalationWarmth);
        // Stronger halation where bright light leaks onto darker adjacent edges
        float baseLuma = dot(base, vec3(0.2126, 0.7152, 0.0722));
        float edgeAffinity = mix(1.15, 0.60, smoothstep(0.35, 0.95, baseLuma));
        base += halo * halationColor * (uHalationAmount * 0.62 * edgeAffinity);
        // Soft subtle overall milky bloom on bright areas (especially Kodachrome '76)
        base += halo * milkyTint * (uHalationAmount * (1.0 - uHalationWarmth * 0.55) * 0.24);
    }

    // 3. 3-Zone Photochemical Color Split-Toning (Shadows / Midtones / Highlights)
    float luma0 = dot(clamp(base, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
    float wShadow = 1.0 - smoothstep(0.05, 0.44, luma0);
    float wHighlight = smoothstep(0.54, 0.92, luma0);
    float wMid = max(0.0, 1.0 - wShadow - wHighlight);

    vec3 zoneGain = uShadowTint * wShadow + uMidtoneTint * wMid + uHighlightTint * wHighlight;
    vec3 graded = base * zoneGain;

    // 4. Selective film dye response: Kodachrome punchy yellows & vermilion/brick reds
    //    while keeping foliage greens organic and non-neon
    float maxC = max(graded.r, max(graded.g, graded.b));
    float minC = min(graded.r, min(graded.g, graded.b));
    float chroma = maxC - minC;
    if (uWarmPop > 0.001 && chroma > 0.04) {
        // Warm yellow/red detector: R strong, B low
        float warmMask = smoothstep(0.05, 0.35, graded.r - graded.b) * smoothstep(0.04, 0.25, chroma);
        float l = dot(graded, vec3(0.2126, 0.7152, 0.0722));
        graded = mix(graded, vec3(l) + (graded - vec3(l)) * (1.0 + uWarmPop * 0.85), warmMask);
        // Subtle green-to-olive naturalization (removes digital phone neon greens)
        float greenMask = smoothstep(0.04, 0.24, graded.g - max(graded.r, graded.b));
        graded.r += greenMask * 0.028 * graded.g;
        graded.b -= greenMask * 0.022 * graded.g;
    }

    // 5. Film characteristic tone curve (S-contrast, toe lift, soft highlight shoulder)
    graded = applyFilmCurve(graded, uContrast, uBlackFloor, uWhiteCeiling);

    // Overall stock saturation
    float luma1 = dot(graded, vec3(0.2126, 0.7152, 0.0722));
    graded = mix(vec3(luma1), graded, uSaturation);

    // 6. Organic Clumped Super 8 Film Grain
    //    - Spatially correlated (~1.7-2.1 px dye clouds, matching 2pxCorr ~0.45-0.65)
    //    - Luminance bell-curve envelope (peaks in midtones, quieter in blacks & highlights)
    //    - ~80% luminance grain + ~20% warm/cool chroma dye variation
    //    - Seeded strictly by uFilmFrameIndex (updates at 18 fps or 24 fps)
    if (uGrainAmount > 0.001) {
        vec2 px = uv * uResolution;
        // Per-frame decorrelated offset
        vec2 frameSeed = vec2(
            fract(uFilmFrameIndex * 0.1731) * 517.3,
            fract(uFilmFrameIndex * 0.2917) * 431.9
        );

        // Two-octave organic dye-cloud noise (clumped primary + fine silver sub-grain)
        vec2 gCoord = px / uGrainCellScale + frameSeed;
        float nCoarse = valueNoise(gCoord) - 0.5;
        float nFine = valueNoise(gCoord * 1.95 + vec2(37.2, 19.7)) - 0.5;
        float lumaNoise = nCoarse * 0.70 + nFine * 0.30;

        // Subtle chroma dye-cloud variation (~20% of luma grain)
        float nChromaR = valueNoise(gCoord * 0.82 + vec2(91.4, 13.1)) - 0.5;
        float nChromaB = valueNoise(gCoord * 0.82 + vec2(17.9, 83.6)) - 0.5;
        vec3 grainVec = vec3(lumaNoise) + vec3(nChromaR, -0.35 * (nChromaR + nChromaB), nChromaB) * 0.24;

        // Bell-curve density response: strongest in midtones (0.25..0.72), softer in blacks & whites
        float midBell = 0.30 + 0.70 * smoothstep(0.02, 0.30, luma1) * (1.0 - 0.62 * smoothstep(0.68, 0.96, luma1));
        float grainStrength = uGrainAmount * 0.165 * midBell;
        graded += grainVec * grainStrength;
    }

    // 7. Optical Vignetting (natural vintage Super 8 lens corner falloff)
    vec2 vigVec = (uv - vec2(0.5)) * vec2(1.18, 1.0);
    float vigDist = dot(vigVec, vigVec);
    float vig = 1.0 - smoothstep(0.18, 0.92, vigDist) * uVignetteStrength;
    graded *= vig;

    // 8. Optional Authentic Super 8 Overscan Gate Mask (modeled on Screenshots 434-439)
    if (uGateMode == 1) {
        // Subtle film-gate jitter synced with film frame
        float jitterX = (hash12(vec2(uFilmFrameIndex, 1.7)) - 0.5) * 0.0022;
        float jitterY = (hash12(vec2(uFilmFrameIndex, 4.3)) - 0.5) * 0.0032;
        vec2 gateUv = uv + vec2(jitterX, jitterY);

        // Main Super 8 aperture window shifted slightly right to make room for left sprocket margin
        vec2 apertureCenter = vec2(0.532, 0.500);
        vec2 apertureHalf = vec2(0.422, 0.464);
        float dAperture = sdRoundedBox(gateUv - apertureCenter, apertureHalf, 0.028);

        // Soft optical feathered gate edge (real projected/scanned Super 8 gate is slightly soft)
        float apertureMask = 1.0 - smoothstep(-0.004, 0.008, dAperture);

        // Faint top & bottom adjacent-frame bleed glimpse at extreme top/bottom strip (like 434-436)
        float adjTop = 1.0 - smoothstep(-0.004, 0.009,
            sdRoundedBox(gateUv - vec2(0.532, 1.005), vec2(0.422, 0.032), 0.020));
        float adjBot = 1.0 - smoothstep(-0.004, 0.009,
            sdRoundedBox(gateUv - vec2(0.532, -0.005), vec2(0.422, 0.032), 0.020));
        float adjBleed = max(adjTop, adjBot) * 0.42;

        // Combine image with matte-black film base
        vec3 filmBase = vec3(0.012, 0.011, 0.011);
        vec3 adjColor = texture(uOpticsTex, vec2(uv.x, fract(uv.y + 0.85))).rgb * 0.45;
        vec3 composed = mix(filmBase, graded, apertureMask);
        composed = mix(composed, adjColor, adjBleed * (1.0 - apertureMask));

        // Iconic Left-Side Super 8 Sprocket Perforation (modeled on Screenshots 434-439)
        // Centered vertically at y=0.50, tucked into left film margin (x ~ 0.00..0.068)
        vec2 sprocketCenter = vec2(0.012, 0.500);
        vec2 sprocketHalf = vec2(0.056, 0.145);
        float dSprocket = sdRoundedBox(gateUv - sprocketCenter, sprocketHalf, 0.018);

        // Deep black cutout inside sprocket hole
        float sprocketInside = 1.0 - smoothstep(-0.002, 0.002, dSprocket);
        composed = mix(composed, vec3(0.004, 0.003, 0.003), sprocketInside);

        // Signature warm orange-red optical edge reflection along sprocket rim (seen in 434-439)
        float sprocketRim = smoothstep(0.008, 0.001, abs(dSprocket)) * smoothstep(-0.01, 0.02, gateUv.x);
        vec3 rimGlow = vec3(0.92, 0.36, 0.16) * (0.65 + 0.35 * luma1);
        composed += rimGlow * sprocketRim * 0.72;

        graded = composed;
    }

    fragColor = vec4(clamp(graded, 0.0, 1.0), 1.0);
}
"""
}
