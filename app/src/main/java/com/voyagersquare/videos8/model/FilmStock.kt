package com.voyagersquare.videos8.model

/**
 * Calibrated Super 8 film stock profiles derived from quantitative analysis
 * of authentic Super 8 reference frames & videos:
 * - KODACHROME_76: 1976 New York reversal (lifted blue-slate shadows, vivid yellows/reds, vintage plastic-zoom softness)
 * - VISION3_50D: Warm golden daylight negative (amber earth shadows, soft ivory highlight roll-off, rich tactile grain)
 * - VISION3_NY: Modern urban Super 8 200T/50D negative (deep olive-neutral blacks, warm skin/brick-red mids, warm halation)
 * - VISION3_500T: Kodak Vision3 500T/7219 (dreamy misty veiling glare, cool cyan-teal shadows, warm ochre highlights, chunky ISO 500 grain)
 */
enum class FilmStock(
    val id: Int,
    val code: String,
    val displayName: String,
    val subtitle: String,
    val blackFloor: Float,
    val whiteCeiling: Float,
    val contrast: Float,
    val saturation: Float,
    val shadowTintR: Float,
    val shadowTintG: Float,
    val shadowTintB: Float,
    val midtoneTintR: Float,
    val midtoneTintG: Float,
    val midtoneTintB: Float,
    val highlightTintR: Float,
    val highlightTintG: Float,
    val highlightTintB: Float,
    val warmPop: Float,
    val grainCellScale: Float,
    val defaultGrain: Float,
    val defaultSoftness: Float,
    val defaultHalation: Float,
    val halationWarmth: Float,
    val chromaticAberration: Float,
    val vignetteStrength: Float,
    val defaultWeave: Float,
    val defaultDustScratches: Float
) {
    KODACHROME_76(
        id = 0,
        code = "K40 '76",
        displayName = "Kodachrome '76",
        subtitle = "1976 Reversal • Hladne sjene, jarke žute i crvene",
        blackFloor = 0.052f,
        whiteCeiling = 0.99f,
        contrast = 1.24f,
        saturation = 1.12f,
        shadowTintR = 0.97f,
        shadowTintG = 0.99f,
        shadowTintB = 1.22f,
        midtoneTintR = 1.03f,
        midtoneTintG = 1.00f,
        midtoneTintB = 1.06f,
        highlightTintR = 1.04f,
        highlightTintG = 1.00f,
        highlightTintB = 0.90f,
        warmPop = 0.34f,
        grainCellScale = 1.85f,
        defaultGrain = 0.60f,
        defaultSoftness = 0.72f,
        defaultHalation = 0.58f,
        halationWarmth = 0.45f,
        chromaticAberration = 0.78f,
        vignetteStrength = 0.36f,
        defaultWeave = 0.62f,
        defaultDustScratches = 0.24f
    ),
    VISION3_50D(
        id = 1,
        code = "50D",
        displayName = "Vision3 50D",
        subtitle = "Zlatni dnevni negativ • Kremasti highlightsi, zrno",
        blackFloor = 0.042f,
        whiteCeiling = 0.89f,
        contrast = 1.10f,
        saturation = 1.16f,
        shadowTintR = 1.05f,
        shadowTintG = 1.00f,
        shadowTintB = 0.78f,
        midtoneTintR = 1.09f,
        midtoneTintG = 1.01f,
        midtoneTintB = 0.85f,
        highlightTintR = 1.06f,
        highlightTintG = 1.01f,
        highlightTintB = 0.94f,
        warmPop = 0.18f,
        grainCellScale = 1.68f,
        defaultGrain = 0.72f,
        defaultSoftness = 0.62f,
        defaultHalation = 0.64f,
        halationWarmth = 0.82f,
        chromaticAberration = 0.62f,
        vignetteStrength = 0.30f,
        defaultWeave = 0.58f,
        defaultDustScratches = 0.08f
    ),
    VISION3_NY(
        id = 2,
        code = "200T NY",
        displayName = "Vision3 NY",
        subtitle = "Moderni Super 8 • Duboke crne, topla halacija",
        blackFloor = 0.014f,
        whiteCeiling = 0.86f,
        contrast = 1.16f,
        saturation = 1.06f,
        shadowTintR = 0.91f,
        shadowTintG = 1.01f,
        shadowTintB = 0.98f,
        midtoneTintR = 1.08f,
        midtoneTintG = 1.00f,
        midtoneTintB = 0.87f,
        highlightTintR = 1.05f,
        highlightTintG = 1.01f,
        highlightTintB = 0.95f,
        warmPop = 0.22f,
        grainCellScale = 2.02f,
        defaultGrain = 0.66f,
        defaultSoftness = 0.68f,
        defaultHalation = 0.70f,
        halationWarmth = 0.90f,
        chromaticAberration = 0.66f,
        vignetteStrength = 0.32f,
        defaultWeave = 0.60f,
        defaultDustScratches = 0.10f
    ),
    VISION3_500T(
        id = 3,
        code = "500T",
        displayName = "Vision3 500T",
        subtitle = "500T/7219 • Meka plastična optika, cijan sjene, veo",
        blackFloor = 0.048f,
        whiteCeiling = 0.84f,
        contrast = 1.04f,
        saturation = 0.96f,
        shadowTintR = 0.85f,
        shadowTintG = 1.01f,
        shadowTintB = 1.07f,
        midtoneTintR = 0.96f,
        midtoneTintG = 1.01f,
        midtoneTintB = 1.02f,
        highlightTintR = 1.05f,
        highlightTintG = 1.00f,
        highlightTintB = 0.92f,
        warmPop = 0.20f,
        grainCellScale = 2.22f,
        defaultGrain = 0.78f,
        defaultSoftness = 0.80f,
        defaultHalation = 0.76f,
        halationWarmth = 0.62f,
        chromaticAberration = 0.82f,
        vignetteStrength = 0.38f,
        defaultWeave = 0.72f,
        defaultDustScratches = 0.16f
    )
}

enum class FrameRateMode(val fps: Int, val label: String) {
    FPS_18(18, "18 FPS"),
    FPS_24(24, "24 FPS");

    val frameIntervalNs: Long
        get() = 1_000_000_000L / fps
}

enum class GateFrameMode(val shaderValue: Int, val label: String) {
    CLEAN_4_3(0, "4:3 ČISTI"),
    SUPER8_OVERSCAN(1, "S8 OKVIR")
}

enum class AudioMode(val label: String) {
    SILENT("NIJEMO"),
    MICROPHONE("MIC"),
    VINTAGE_STRIPE("TRAKA")
}

/**
 * Immutable snapshot of active Super 8 look & mechanical parameters passed to GPU shaders.
 */
data class Super8Params(
    val stock: FilmStock = FilmStock.VISION3_500T,
    val fpsMode: FrameRateMode = FrameRateMode.FPS_18,
    val gateMode: GateFrameMode = GateFrameMode.SUPER8_OVERSCAN,
    val audioMode: AudioMode = AudioMode.VINTAGE_STRIPE,
    val grainAmount: Float = FilmStock.VISION3_500T.defaultGrain,
    val lensSoftness: Float = FilmStock.VISION3_500T.defaultSoftness,
    val halationAmount: Float = FilmStock.VISION3_500T.defaultHalation,
    val gateWeaveAmount: Float = FilmStock.VISION3_500T.defaultWeave,
    val dustScratchesAmount: Float = FilmStock.VISION3_500T.defaultDustScratches,
    val motorSoundEnabled: Boolean = true,
    val exposureEv: Float = 0.0f
) {
    companion object {
        fun forStock(
            stock: FilmStock,
            fpsMode: FrameRateMode = FrameRateMode.FPS_18,
            gateMode: GateFrameMode = GateFrameMode.SUPER8_OVERSCAN,
            audioMode: AudioMode = AudioMode.VINTAGE_STRIPE,
            motorSoundEnabled: Boolean = true,
            exposureEv: Float = 0.0f
        ): Super8Params = Super8Params(
            stock = stock,
            fpsMode = fpsMode,
            gateMode = gateMode,
            audioMode = audioMode,
            grainAmount = stock.defaultGrain,
            lensSoftness = stock.defaultSoftness,
            halationAmount = stock.defaultHalation,
            gateWeaveAmount = stock.defaultWeave,
            dustScratchesAmount = stock.defaultDustScratches,
            motorSoundEnabled = motorSoundEnabled,
            exposureEv = exposureEv
        )
    }
}

/**
 * Lightweight in-memory state holder surviving portrait <-> landscape configuration changes
 * without resetting user-selected film stock, sliders, cartridge feet, or last saved reel.
 */
object Super8SessionState {
    var params: Super8Params = Super8Params()
    var cartridgeRemainingFrames: Long = 3600L
    var lastSavedVideoUri: android.net.Uri? = null
    var tuneDrawerExpanded: Boolean = false
    var aeAfLocked: Boolean = false
}
