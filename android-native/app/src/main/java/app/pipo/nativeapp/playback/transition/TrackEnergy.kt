package app.pipo.nativeapp.playback.transition

import app.pipo.nativeapp.data.AudioFeatures

/**
 * 一首歌整体有多“燃”（0..1）：母带响度（摇滚、电子做得响，抒情歌轻）、亮度（频谱重心）、速度。
 * 播放时各首已经按响度对齐，听感上的强弱主要来自编曲密度和亮度，这里用母带响度近似密度。
 * DJ 接缝的能量衔接与 Mixtape 排歌的相邻能量都用这一把尺。
 */
object TrackEnergy {
    fun song(features: AudioFeatures?): Double? {
        features ?: return null
        val loud = ((features.rmsDb + 22.0) / 14.0).coerceIn(0.0, 1.0)
        val bright = ((features.spectralCentroidHz - 1_200.0) / 2_400.0).coerceIn(0.0, 1.0)
        val tempo = features.bpm?.takeIf { features.bpmConfidence >= 0.28 }?.let { ((it - 70.0) / 70.0).coerceIn(0.0, 1.0) }
        return if (tempo != null) 0.5 * loud + 0.25 * bright + 0.25 * tempo else 0.65 * loud + 0.35 * bright
    }
}
