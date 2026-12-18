package com.voyagersquare.videos8.gl

/**
 * Multi-pass OpenGL ES 3.00 shaders for authentic vintage Super 8 plastic-lens
 * & overscanned film-strip emulation.
 *
 * Pipeline:
 * - Pass 1A (OPTICS_H): 4:3 crop, plastic-lens barrel curve, 13-tap radial horizontal optical blur.
 * - Pass 1B (OPTICS_V): 13-tap radial vertical optical blur + unachromatic plastic-lens R/B lateral CA -> 3-frame ring buffer.
 * - Pass 2A & 2B (HALATION): Wide 13-tap separable uncoated-lens veiling glare & emulsion halation scatter.
 * - Pass 3 (FILM_GRADE): Full-resolution (1440x1080) crisp organic clumped Super 8 grain sitting OVER
 *   soft plastic-lens optics, 3-zone photochemical color science, living walking/color-shifting left sprocket hole,
 *   and physically accurate previous-frame bottom (top strip) & next-frame top (bottom strip) film borders!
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
     * Pass 1A: Camera OES -> Horizontal Plastic-Lens Optical Low-Pass FBO (1440x1080).
     * Emulates vintage uncoated plastic Super 8 camera optics (~480-540 TV lines center MTF,
     * strongly softening toward edges & corners) BEFORE crisp film grain is added in Pass 3.
     */
    const val OPTICS_H_FRAGMENT_SHADER = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform samplerExternalOES uCameraTex;
uniform mat4 uStMatrix;
uniform mat4 uCropMatrix;
uniform vec2 uTexelSize;     // (1.0 / 1440.0, 1.0 / 1080.0)
uniform float uLensSoftness; // 0.0 .. 1.0

vec3 sampleCamera(vec2 uv) {
    vec2 clamped = clamp(uv, vec2(0.001), vec2(0.999));
    vec4 cropUv = uCropMatrix * vec4(clamped, 0.0, 1.0);
    vec4 finalUv = uStMatrix * vec4(cropUv.xy, 0.0, 1.0);
    return texture(uCameraTex, clamp(finalUv.xy, vec2(0.001), vec2(0.999))).rgb;
}

void main() {
    // Subtle vintage plastic wide-angle barrel distortion
    vec2 c = vUv - vec2(0.5);
    vec2 radial = vec2(c.x * 1.3333, c.y);
    float r2 = dot(radial, radial);
    float r = sqrt(r2);
    float barrel = 1.0 + (0.026 * uLensSoftness) * r2;
    vec2 uv = vec2(0.5) + c * barrel;

    // Plastic-lens optical blur radius (pixels on 1440x1080 canvas):
    // Center: ~0.45 px (min) -> ~2.6 px (typical 0.70) -> ~4.2 px (max lo-fi plastic)
    // Corners: additional spherical coma falloff up to +6.5 px at extreme corners
    float centerRadius = mix(0.45, 4.20, uLensSoftness * uLensSoftness * 0.45 + uLensSoftness * 0.55);
    float cornerExtra  = mix(0.60, 6.80, uLensSoftness) * smoothstep(0.14, 0.90, r);
    float stepX = (centerRadius + cornerExtra) * uTexelSize.x * 0.36;

    // 13-tap Gaussian-disk optical kernel (horizontal)
    float w[7] = float[](0.184, 0.165, 0.120, 0.071, 0.034, 0.013, 0.005);
    vec3 acc = sampleCamera(uv) * w[0];
    for (int i = 1; i < 7; i++) {
        float off = float(i) * stepX;
        acc += sampleCamera(uv + vec2(off, 0.0)) * w[i];
        acc += sampleCamera(uv - vec2(off, 0.0)) * w[i];
    }

    fragColor = vec4(acc, 1.0);
}
"""

    /**
     * Pass 1B: Horizontal FBO -> Vertical Plastic-Lens Optical Blur + Lateral Chromatic Aberration
     * into the 3-frame optical ring buffer (1440x1080).
     */
    const val OPTICS_V_FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uHorizOpticsTex;
uniform vec2 uTexelSize;            // (1.0 / 1440.0, 1.0 / 1080.0)
uniform float uLensSoftness;        // 0.0 .. 1.0
uniform float uChromaticAberration; // 0.0 .. 1.0

void main() {
    vec2 c = vUv - vec2(0.5);
    vec2 radial = vec2(c.x * 1.3333, c.y);
    float r2 = dot(radial, radial);
    float r = sqrt(r2);

    float centerRadius = mix(0.45, 4.20, uLensSoftness * uLensSoftness * 0.45 + uLensSoftness * 0.55);
    float cornerExtra  = mix(0.60, 6.80, uLensSoftness) * smoothstep(0.14, 0.90, r);
    float stepY = (centerRadius + cornerExtra) * uTexelSize.y * 0.36;

    float w[7] = float[](0.184, 0.165, 0.120, 0.071, 0.034, 0.013, 0.005);
    vec3 acc = texture(uHorizOpticsTex, vUv).rgb * w[0];
    for (int i = 1; i < 7; i++) {
        float off = float(i) * stepY;
        acc += texture(uHorizOpticsTex, clamp(vUv + vec2(0.0, off), vec2(0.001), vec2(0.999))).rgb * w[i];
        acc += texture(uHorizOpticsTex, clamp(vUv - vec2(0.0, off), vec2(0.001), vec2(0.999))).rgb * w[i];
    }

    // Authentic unachromatic plastic-lens lateral chromatic aberration (strongest near corners)
    float caPx = uChromaticAberration * (0.40 + 0.85 * uLensSoftness) * 4.6 * r2;
    if (caPx > 0.15) {
        vec2 caDir = normalize(c + vec2(1e-5)) * uTexelSize * caPx;
        float rShift = texture(uHorizOpticsTex, clamp(vUv + caDir, vec2(0.001), vec2(0.999))).r;
        float bShift = texture(uHorizOpticsTex, clamp(vUv - caDir, vec2(0.001), vec2(0.999))).b;
        acc.r = mix(acc.r, rShift, 0.72);
        acc.b = mix(acc.b, bShift, 0.72);
    }

    fragColor = vec4(acc, 1.0);
}
"""

    /**
     * Pass 2A: Wide uncoated plastic-lens veiling glare & highlight extraction + horizontal blur (720x540).
     */
    const val HALATION_EXTRACT_H_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uSourceTex;
uniform vec2 uTexelSize; // (1.0 / 720.0, 1.0 / 540.0)

vec4 extractScatter(vec2 uv) {
    vec3 c = texture(uSourceTex, clamp(uv, vec2(0.002), vec2(0.998))).rgb;
    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
    // RGB carries wide highlight scatter (for both milky veiling glare & red-orange halation)
    float brightMask = smoothstep(0.42, 0.94, luma);
    // Alpha carries broad full-frame optical veiling luminance for misty plastic-lens contrast lift
    return vec4(c * brightMask, luma);
}

void main() {
    float weights[7] = float[](0.19648, 0.17571, 0.12170, 0.06598, 0.02800, 0.00930, 0.00242);
    vec4 sum = extractScatter(vUv) * weights[0];
    for (int i = 1; i < 7; i++) {
        vec2 off = vec2(float(i) * 3.10 * uTexelSize.x, 0.0);
        sum += extractScatter(vUv + off) * weights[i];
        sum += extractScatter(vUv - off) * weights[i];
    }
    fragColor = sum;
}
"""

    /**
     * Pass 2B: Vertical wide Gaussian scatter completing 2D isotropic veiling glare & halation.
     */
    const val HALATION_BLUR_V_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uHorizTex;
uniform vec2 uTexelSize; // (1.0 / 720.0, 1.0 / 540.0)

void main() {
    float weights[7] = float[](0.19648, 0.17571, 0.12170, 0.06598, 0.02800, 0.00930, 0.00242);
    vec4 sum = texture(uHorizTex, vUv) * weights[0];
    for (int i = 1; i < 7; i++) {
        vec2 off = vec2(0.0, float(i) * 3.10 * uTexelSize.y);
        sum += texture(uHorizTex, clamp(vUv + off, vec2(0.002), vec2(0.998))) * weights[i];
        sum += texture(uHorizTex, clamp(vUv - off, vec2(0.002), vec2(0.998))) * weights[i];
    }
    fragColor = sum;
}
"""

    /**
     * Pass 3: Photochemical Emulsion Grading, Full-Res Crisp Clumped Super 8 Grain,
     * Uncoated Plastic-Lens Veiling Glare, Living Walking & Color-Shifting Sprocket Hole,
     * and True Previous/Next Adjacent Film Frames in Top & Bottom Overscan Strips.
     */
    const val FILM_GRADE_FRAGMENT_SHADER = """#version 300 es
precision highp float;

in vec2 vUv;
out vec4 fragColor;

uniform sampler2D uCurrTex;     // Real Frame N (optically softened)
uniform sampler2D uPrevTex;     // Real Frame N-1 (shown at top border strip!)
uniform sampler2D uNextTex;     // Real Frame N+1 (shown at bottom border strip!)
uniform sampler2D uHalationTex; // Wide veiling glare & highlight scatter for Frame N

uniform vec2 uResolution;       // (1440.0, 1080.0)
uniform float uFilmFrameIndex;  // increments strictly at 18 fps or 24 fps
uniform float uExposureGain;    // 2^EV * microFlicker

// Stock color science uniforms
uniform float uBlackFloor;
uniform float uWhiteCeiling;
uniform float uContrast;
uniform float uSaturation;
uniform vec3 uShadowTint;
uniform vec3 uMidtoneTint;
uniform vec3 uHighlightTint;
uniform float uWarmPop;

// Film grain, optics & gate uniforms
uniform float uLensSoftness;    // 0.0 .. 1.0 (also drives uncoated plastic-lens veiling glare)
uniform float uGrainAmount;     // 0.0 .. 1.0
uniform float uGrainCellScale;  // ~1.68 .. 2.22 px clump size
uniform float uHalationAmount;  // 0.0 .. 1.0
uniform float uHalationWarmth;  // 0.0 (milky bloom) .. 1.0 (warm red-orange halation)
uniform float uVignetteStrength;
uniform float uGateWeaveAmount; // 0.0 .. 1.0
uniform float uDustScratchesAmount; // 0.0 .. 1.0
uniform int uGateMode;          // 0 = CLEAN_4_3, 1 = SUPER8_OVERSCAN

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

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

float sdRoundedBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + vec2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

vec3 applyFilmCurve(vec3 x, float contrast, float blackFloor, float whiteCeiling) {
    vec3 compressed = x / (vec3(1.0) + max(x - vec3(0.70), vec3(0.0)) * 0.58);
    vec3 pivot = vec3(0.42);
    vec3 s = clamp((compressed - pivot) * contrast + pivot, 0.0, 1.0);
    vec3 shoulder = (s - 0.14 * s * s * s) / (1.0 - 0.14);
    return mix(vec3(blackFloor), vec3(whiteCeiling), clamp(shoulder, 0.0, 1.0));
}

// Reusable Super 8 emulsion grading + full-res crisp clumped film grain
vec3 gradeEmulsion(vec3 rawBase, vec4 haloSample, vec2 pixelUv, vec2 vigUv) {
    vec3 base = clamp(rawBase * uExposureGain, 0.0, 1.35);

    // 1. Uncoated plastic-lens spherical veiling glare (lowers digital micro-contrast naturally)
    vec3 haloRgb = haloSample.rgb;
    float veilStrength = uLensSoftness * 0.24;
    vec3 veilTint = mix(vec3(0.95, 0.97, 1.00), vec3(1.00, 0.96, 0.90), uHalationWarmth);
    base = mix(base, max(base, haloRgb * veilTint * 1.15), veilStrength);

    // 2. Super 8 emulsion halation (red-orange base bounce) + milky highlight bloom
    if (uHalationAmount > 0.001) {
        vec3 redOrangeTint = vec3(1.00, 0.28, 0.09);
        vec3 milkyTint = vec3(1.00, 0.96, 0.90);
        vec3 halationColor = mix(milkyTint, redOrangeTint, uHalationWarmth);
        float baseLuma = dot(base, vec3(0.2126, 0.7152, 0.0722));
        float edgeAffinity = mix(1.18, 0.55, smoothstep(0.32, 0.94, baseLuma));
        base += haloRgb * halationColor * (uHalationAmount * 0.58 * edgeAffinity);
        base += haloRgb * milkyTint * (uHalationAmount * (1.0 - uHalationWarmth * 0.45) * 0.28);
    }

    // 3. 3-Zone Photochemical Color Split-Toning
    float luma0 = dot(clamp(base, 0.0, 1.0), vec3(0.2126, 0.7152, 0.0722));
    float wShadow = 1.0 - smoothstep(0.05, 0.44, luma0);
    float wHighlight = smoothstep(0.54, 0.92, luma0);
    float wMid = max(0.0, 1.0 - wShadow - wHighlight);
    vec3 graded = base * (uShadowTint * wShadow + uMidtoneTint * wMid + uHighlightTint * wHighlight);

    // 4. Selective film dye response (punchy yellows/reds, organic olive-greens)
    float maxC = max(graded.r, max(graded.g, graded.b));
    float minC = min(graded.r, min(graded.g, graded.b));
    float chroma = maxC - minC;
    if (uWarmPop > 0.001 && chroma > 0.04) {
        float warmMask = smoothstep(0.05, 0.35, graded.r - graded.b) * smoothstep(0.04, 0.25, chroma);
        float l = dot(graded, vec3(0.2126, 0.7152, 0.0722));
        graded = mix(graded, vec3(l) + (graded - vec3(l)) * (1.0 + uWarmPop * 0.85), warmMask);
        float greenMask = smoothstep(0.04, 0.24, graded.g - max(graded.r, graded.b));
        graded.r += greenMask * 0.028 * graded.g;
        graded.b -= greenMask * 0.022 * graded.g;
    }

    // 5. Film characteristic tone curve & stock saturation
    graded = applyFilmCurve(graded, uContrast, uBlackFloor, uWhiteCeiling);
    float luma1 = dot(graded, vec3(0.2126, 0.7152, 0.0722));
    graded = mix(vec3(luma1), graded, uSaturation);

    // 6. Crisp full-resolution organic clumped Super 8 film grain ON TOP of soft plastic optics!
    if (uGrainAmount > 0.001) {
        vec2 px = pixelUv * uResolution;
        vec2 frameSeed = vec2(
            fract(uFilmFrameIndex * 0.1731) * 517.3,
            fract(uFilmFrameIndex * 0.2917) * 431.9
        );
        vec2 gCoord = px / uGrainCellScale + frameSeed;
        float nCoarse = valueNoise(gCoord) - 0.5;
        float nFine = valueNoise(gCoord * 1.95 + vec2(37.2, 19.7)) - 0.5;
        float lumaNoise = nCoarse * 0.70 + nFine * 0.30;

        float nChromaR = valueNoise(gCoord * 0.82 + vec2(91.4, 13.1)) - 0.5;
        float nChromaB = valueNoise(gCoord * 0.82 + vec2(17.9, 83.6)) - 0.5;
        vec3 grainVec = vec3(lumaNoise) + vec3(nChromaR, -0.35 * (nChromaR + nChromaB), nChromaB) * 0.24;

        float midBell = 0.32 + 0.68 * smoothstep(0.02, 0.28, luma1) * (1.0 - 0.58 * smoothstep(0.68, 0.96, luma1));
        graded += grainVec * (uGrainAmount * 0.185 * midBell);
    }

    // 7. Optical vignetting
    vec2 vigVec = (vigUv - vec2(0.5)) * vec2(1.18, 1.0);
    float vig = 1.0 - smoothstep(0.16, 0.90, dot(vigVec, vigVec)) * uVignetteStrength;
    vec3 outCol = graded * vig;

    // 8. Discrete Super 8 celluloid scratches, single-frame dust specks & subtle corner gate hair
    if (uDustScratchesAmount > 0.005) {
        float ds = uDustScratchesAmount;
        float tf = uFilmFrameIndex;

        // (a) Fine vertical celluloid tramline scratches (slowly drifting, intermittently visible)
        float sc1Active = step(1.0 - ds * 0.58, hash12(vec2(floor(tf * 0.25), 3.1)));
        float sc1X = fract(0.27 + sin(tf * 0.031) * 0.14 + hash12(vec2(floor(tf * 0.12), 11.4)) * 0.04);
        float sc1Dist = abs(vigUv.x - sc1X);
        float sc1Line = smoothstep(0.0014, 0.0002, sc1Dist) * sc1Active *
                        (0.45 + 0.55 * valueNoise(vec2(vigUv.y * 18.0, tf * 0.7)));
        // Dark emulsion scratch
        outCol = mix(outCol, outCol * 0.35, sc1Line * (0.28 + 0.42 * ds));

        float sc2Active = step(1.0 - ds * 0.40, hash12(vec2(floor(tf * 0.33), 8.7)));
        float sc2X = fract(0.71 + cos(tf * 0.023) * 0.16);
        float sc2Dist = abs(vigUv.x - sc2X);
        float sc2Line = smoothstep(0.0012, 0.0002, sc2Dist) * sc2Active *
                        (0.4 + 0.6 * valueNoise(vec2(vigUv.y * 24.0, tf * 1.3)));
        // Faint bright base scratch
        outCol += vec3(0.24, 0.22, 0.19) * sc2Line * (0.22 + 0.38 * ds);

        // (b) Sparse single-frame organic dust specks (1 film frame lifetime)
        vec2 dustGrid = vec2(16.0, 12.0);
        vec2 cellId = floor(vigUv * dustGrid);
        vec2 cellF = fract(vigUv * dustGrid);
        float cellRand = hash12(cellId + vec2(fract(tf * 0.137) * 97.3, fract(tf * 0.219) * 83.1));
        if (cellRand > 1.0 - ds * 0.028) {
            vec2 speckCenter = vec2(
                0.2 + 0.6 * hash12(cellId + vec2(tf, 1.3)),
                0.2 + 0.6 * hash12(cellId + vec2(tf, 5.9))
            );
            vec2 d = (cellF - speckCenter) * vec2(1.0, 0.75 + 0.6 * hash12(cellId + vec2(tf, 9.1)));
            float radius = 0.022 + 0.036 * hash12(cellId + vec2(tf, 14.7));
            float speck = 1.0 - smoothstep(radius * 0.35, radius, length(d));
            bool isDarkSpeck = hash12(cellId + vec2(tf, 21.4)) > 0.32;
            if (isDarkSpeck) {
                outCol = mix(outCol, vec3(0.03, 0.028, 0.025), speck * 0.78);
            } else {
                outCol = mix(outCol, vec3(0.92, 0.89, 0.82), speck * 0.65);
            }
        }

        // (c) Classic tiny curved gate hair near bottom-right corner (inspired by 1976 NY frames 430 & 433)
        if (ds > 0.30) {
            float hairVis = smoothstep(0.30, 0.75, ds);
            vec2 hBase = vigUv - vec2(0.935 + sin(tf * 1.9) * 0.0012, 0.085 + cos(tf * 2.3) * 0.0016);
            float hArc = abs(length(hBase * vec2(1.33, 1.0)) - 0.052);
            float hAngle = step(0.0, -hBase.x) * step(-0.02, hBase.y);
            float hairMask = smoothstep(0.0022, 0.0005, hArc) * hAngle * smoothstep(0.06, 0.01, length(hBase));
            outCol = mix(outCol, vec3(0.04, 0.035, 0.03), hairMask * 0.52 * hairVis);
        }
    }

    return clamp(outCol, 0.0, 1.0);
}

void main() {
    float t = uFilmFrameIndex;
    float wAmt = uGateWeaveAmount;

    if (uGateMode == 0) {
        // CLEAN 4:3 MODE: subtle gate weave + full-frame plastic-lens Super 8 look
        float wx = (sin(t * 2.17) * 0.45 + (hash12(vec2(t, 1.7)) - 0.5)) * 0.0014 * wAmt;
        float wy = (sin(t * 3.11) * 0.45 + (hash12(vec2(t, 4.3)) - 0.5)) * 0.0030 * wAmt;
        vec2 uv = clamp(vUv + vec2(wx, wy), vec2(0.001), vec2(0.999));
        vec3 base = texture(uCurrTex, uv).rgb;
        vec4 halo = texture(uHalationTex, uv);
        fragColor = vec4(gradeEmulsion(base, halo, vUv, uv), 1.0);
        return;
    }

    // =========================================================================
    // SUPER 8 OVERSCAN FILM-STRIP MODE (modeled directly on Video 2 500T & 434-439)
    // - Walking vertical film-strip drift + mechanical claw pull-down jitter
    // - Top border strip: REAL BOTTOM edge of PREVIOUS frame (Frame N-1)
    // - Bottom border strip: REAL TOP edge of NEXT frame (Frame N+1)
    // - Left Super 8 sprocket hole: walks vertically & dynamically shifts rim color!
    // =========================================================================

    // Organic walking vertical celluloid transport drift + per-frame claw jitter ("kako šeta")
    float slowDriftY = (sin(t * 0.29) * 0.0115 + sin(t * 0.73 + 1.4) * 0.0065) * wAmt;
    float clawJitterY = (hash12(vec2(t, 7.13)) - 0.5) * 0.0095 * wAmt;
    float slowDriftX = (sin(t * 0.41 + 0.6) * 0.0038 + (hash12(vec2(t, 2.91)) - 0.5) * 0.0036) * wAmt;
    vec2 stripUv = vUv + vec2(slowDriftX, slowDriftY + clawJitterY);

    // Main Super 8 aperture window bounds (leaves room for left sprocket & top/bottom adjacent frames)
    // X: [0.132 .. 0.956] (width 0.824), Y: [0.068 .. 0.932] (height 0.864)
    float apLeft = 0.132;
    float apRight = 0.956;
    float apBottom = 0.068;
    float apTop = 0.932;
    float apW = apRight - apLeft;
    float apH = apTop - apBottom;
    float frameLineGap = 0.022; // dark horizontal separator between consecutive Super 8 frames

    vec2 apCenter = vec2((apLeft + apRight) * 0.5, (apBottom + apTop) * 0.5);
    vec2 apHalf = vec2(apW * 0.5, apH * 0.5);
    float dMain = sdRoundedBox(stripUv - apCenter, apHalf, 0.024);
    float mainMask = 1.0 - smoothstep(-0.005, 0.011, dMain);

    // Top adjacent frame (PREVIOUS frame N-1): sits above apTop + frameLineGap
    float prevBottom = apTop + frameLineGap;
    vec2 prevCenter = vec2(apCenter.x, prevBottom + apH * 0.5);
    float dPrev = sdRoundedBox(stripUv - prevCenter, apHalf, 0.024);
    float prevMask = 1.0 - smoothstep(-0.005, 0.011, dPrev);

    // Bottom adjacent frame (NEXT frame N+1): sits below apBottom - frameLineGap
    float nextTop = apBottom - frameLineGap;
    vec2 nextCenter = vec2(apCenter.x, nextTop - apH * 0.5);
    float dNext = sdRoundedBox(stripUv - nextCenter, apHalf, 0.024);
    float nextMask = 1.0 - smoothstep(-0.005, 0.011, dNext);

    // Matte celluloid film base color (very faint dark emulsion tone, slightly lifted by scanner backlight)
    vec3 composed = vec3(0.016, 0.015, 0.014);

    // Sample & grade current main frame (Frame N)
    if (mainMask > 0.001) {
        vec2 currUv = clamp(vec2((stripUv.x - apLeft) / apW, (stripUv.y - apBottom) / apH), vec2(0.001), vec2(0.999));
        vec3 baseCurr = texture(uCurrTex, currUv).rgb;
        vec4 haloCurr = texture(uHalationTex, currUv);
        vec3 gradedCurr = gradeEmulsion(baseCurr, haloCurr, vUv, currUv);
        composed = mix(composed, gradedCurr, mainMask);
    }

    // Sample & grade TOP strip: REAL BOTTOM edge of PREVIOUS frame (Frame N-1)
    if (prevMask > 0.001) {
        float prevX = clamp((stripUv.x - apLeft) / apW, 0.001, 0.999);
        float prevY = clamp((stripUv.y - prevBottom) / apH, 0.001, 0.999); // 0.0 at bottom of prev frame -> ~0.06 at top edge
        vec2 prevUv = vec2(prevX, prevY);
        vec3 basePrev = texture(uPrevTex, prevUv).rgb;
        vec4 haloPrev = texture(uHalationTex, prevUv) * 0.65;
        vec3 gradedPrev = gradeEmulsion(basePrev, haloPrev, vUv, prevUv);
        composed = mix(composed, gradedPrev, prevMask * 0.92);
    }

    // Sample & grade BOTTOM strip: REAL TOP edge of NEXT frame (Frame N+1)
    if (nextMask > 0.001) {
        float nextX = clamp((stripUv.x - apLeft) / apW, 0.001, 0.999);
        float nextY = clamp(1.0 - (nextTop - stripUv.y) / apH, 0.001, 0.999); // 1.0 at top of next frame -> ~0.94 at bottom edge
        vec2 nextUv = vec2(nextX, nextY);
        vec3 baseNext = texture(uNextTex, nextUv).rgb;
        vec4 haloNext = texture(uHalationTex, nextUv) * 0.65;
        vec3 gradedNext = gradeEmulsion(baseNext, haloNext, vUv, nextUv);
        composed = mix(composed, gradedNext, nextMask * 0.92);
    }

    // =========================================================================
    // LIVING LEFT-SIDE SUPER 8 SPROCKET PERFORATION ("šeta i mijenja boju")
    // Walks vertically with film transport + subtle independent scanner bounce,
    // and dynamically shifts rim color from burnt copper-red -> fiery amber-orange
    // -> warm golden-peach -> cool-amber depending on live left-edge scene light!
    // =========================================================================
    float sprocketBounceY = (sin(t * 1.37 + 0.8) * 0.0045 + (hash12(vec2(t, 19.3)) - 0.5) * 0.0055) * wAmt;
    float sprocketWalkX = (sin(t * 0.63) * 0.0022 + (hash12(vec2(t, 11.7)) - 0.5) * 0.0020) * wAmt;
    vec2 sprocketUv = stripUv + vec2(sprocketWalkX, sprocketBounceY);

    vec2 sprocketCenter = vec2(0.020, 0.500);
    vec2 sprocketHalf = vec2(0.064, 0.132);
    float dSprocket = sdRoundedBox(sprocketUv - sprocketCenter, sprocketHalf, 0.018);

    // Pitch-black cutout inside the punched sprocket hole
    float sprocketInside = 1.0 - smoothstep(-0.0025, 0.0025, dSprocket);
    composed = mix(composed, vec3(0.003, 0.002, 0.002), sprocketInside);

    // Sample live scene color & brightness right beside the sprocket at this pixel's height!
    float sampleY = clamp((sprocketUv.y - apBottom) / apH, 0.05, 0.95);
    vec3 edgeScene = texture(uCurrTex, vec2(0.04, sampleY)).rgb;
    vec3 edgeHalo = texture(uHalationTex, vec2(0.05, sampleY)).rgb;
    float edgeLuma = dot(edgeScene, vec3(0.2126, 0.7152, 0.0722));

    // Dynamic refraction color shifting along sprocket bevel (amber-orange / copper-red / golden-peach / warm-cyan mix)
    float huePhase = fract(t * 0.037 + sprocketUv.y * 0.85 + edgeLuma * 0.45);
    float colorShift = 0.5 + 0.5 * sin(huePhase * 6.28318);
    float pulseFlicker = 0.78 + 0.22 * hash12(vec2(t, floor(sprocketUv.y * 12.0)));

    vec3 deepCopperRed   = vec3(0.86, 0.24, 0.08);
    vec3 vividKodakAmber = vec3(1.00, 0.54, 0.16);
    vec3 goldenPeach     = vec3(1.00, 0.74, 0.42);
    // Mix base film-orange refraction with actual scene light leaking into the sprocket bevel
    vec3 rimPalette = mix(deepCopperRed, vividKodakAmber, colorShift);
    rimPalette = mix(rimPalette, goldenPeach, smoothstep(0.45, 0.90, edgeLuma));
    vec3 dynamicRimColor = mix(rimPalette, rimPalette * (0.65 + 0.95 * edgeScene) + edgeHalo * 0.45, 0.48);

    // Crisp illuminated inner bevel + soft outer orange-amber light bleed along the right/top/bottom sprocket edges
    float visibleRimMask = smoothstep(-0.005, 0.012, sprocketUv.x);
    float sharpBevel = smoothstep(0.0075, 0.0008, abs(dSprocket)) * visibleRimMask;
    float softBleed  = smoothstep(0.026, 0.002, max(dSprocket, 0.0)) * visibleRimMask * smoothstep(0.02, 0.085, sprocketUv.x);

    float rimIntensity = (0.48 + 0.68 * edgeLuma) * pulseFlicker;
    composed += dynamicRimColor * sharpBevel * (0.95 * rimIntensity);
    composed += dynamicRimColor * softBleed * (0.28 * rimIntensity);

    // Subtle organic grain over the film base border too so borders never look flat digital
    if (uGrainAmount > 0.001) {
        float borderMask = 1.0 - max(mainMask, max(prevMask, nextMask));
        float bNoise = (hash12(floor(vUv * uResolution / 2.2) + vec2(t * 0.19, t * 0.31)) - 0.5) * 0.028 * uGrainAmount;
        composed += vec3(bNoise) * borderMask * (1.0 - sprocketInside);
    }

    fragColor = vec4(clamp(composed, 0.0, 1.0), 1.0);
}
"""
}
