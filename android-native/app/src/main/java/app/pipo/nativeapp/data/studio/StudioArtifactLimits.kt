package app.pipo.nativeapp.data.studio

/** Keep job output, streamed downloads and saved Mixtapes within the same byte budget. */
internal object StudioArtifactLimits {
    const val MAX_BYTES = 4L * 1024 * 1024 * 1024
}
