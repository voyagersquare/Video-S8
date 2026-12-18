package com.voyagersquare.videos8.model

/**
 * Calibrated Super 8 film stock profiles derived from quantitative analysis
 * of authentic Super 8 reference frames:
 * - KODACHROME_76: 1976 New York reversal look (lifted blue-slate shadows, vivid yellows/reds, vintage zoom softness)
 * - VISION3_50D: Warm golden daylight negative (amber earth shadows, soft ivory highlight roll-off, rich tactile grain)
 * - VISION3_NY: Modern urban Super 8 negative (deep olive-neutral blacks, warm skin/brick-red mids, strong red halation)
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
    val defaultWeave: Float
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
        defaultGrain = 0.56f,
        defaultSoftness = 0.64f,
        defaultHalation = 0.54f,
        halationWarmth = 0.45f,
        chromaticAberration = 0.68f,
        vignetteStrength = 0.34f,
        defaultWeave = 0.55f
    ),
    VISION3_50D(
        id = 1,
        code = "50D",
        displayName = "Vision3 50D",
        subtitle = "Zlatni dnevni negativ • Kremasti highlightsi, bogato zrno",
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
        grainCellScale = 1.65f,
        defaultGrain = 0.72f,
        defaultSoftness = 0.48f,
        defaultHalation = 0.62f,
        halationWarmth = 0.82f,
        chromaticAberration = 0.48f,
        vignetteStrength = 0.28f,
        defaultWeave = 0.48f
    ),
    VISION3_NY(
        id = 2,
        code = "200T NY",
        displayName = "Vision3 NY",
        subtitle = "Moderni urbani Super 8 • Duboke crne, topla halacija",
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
        grainCellScale = 2.05f,
        defaultGrain = 0.64f,
        defaultSoftness = 0.56f,
        defaultHalation = 0.68f,
        halationWarmth = 0.90f,
        chromaticAberration = 0.52f,
        vignetteStrength = 0.30f,
        defaultWeave = 0.52f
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
    val stock: FilmStock = FilmStock.KODACHROME_76,
    val fpsMode: FrameRateMode = FrameRateMode.FPS_18,
    val gateMode: GateFrameMode = GateFrameMode.SUPER8_OVERSCAN,
    val audioMode: AudioMode = AudioMode.VINTAGE_STRIPE,
    val grainAmount: Float = FilmStock.KODACHROME_76.defaultGrain,
    val lensSoftness: Float = FilmStock.KODACHROME_76.defaultSoftness,
    val halationAmount: Float = FilmStock.KODACHROME_76.defaultHalation,
    val gateWeaveAmount: Float = FilmStock.KODACHROME_76.defaultWeave,
    val exposureEv: Float = 0.0f
) {
    companion object {
        fun forStock(
            stock: FilmStock,
            fpsMode: FrameRateMode = FrameRateMode.FPS_18,
            gateMode: GateFrameMode = GateFrameMode.SUPER8_OVERSCAN,
            audioMode: AudioMode = AudioMode.VINTAGE_STRIPE,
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
            exposureEv = exposureEv
        )
    }
}
