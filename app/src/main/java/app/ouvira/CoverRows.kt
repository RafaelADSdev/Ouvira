package app.ouvira

/**
 * The rows that hold the picture, without the black bars that YouTube adds above and below a
 * wide video in its 4:3 thumbnails. A row is a bar when nearly every sampled pixel is dark.
 * Each bar is limited to a third of the height, so a dark picture is never cut away.
 */
internal fun pictureRows(pixels: IntArray, width: Int, height: Int): IntRange {
    if (width <= 0 || height <= 0 || pixels.size < width * height) return 0 until height.coerceAtLeast(0)
    val step = maxOf(1, width / 32)
    fun bar(y: Int): Boolean {
        var samples = 0
        var dark = 0
        var x = 0
        while (x < width) {
            val color = pixels[y * width + x]
            samples++
            if ((color shr 16 and 0xFF) < 24 && (color shr 8 and 0xFF) < 24 && (color and 0xFF) < 24) dark++
            x += step
        }
        return dark * 20 >= samples * 19
    }
    val limit = height / 3
    var top = 0
    while (top < limit && bar(top)) top++
    var bottom = height - 1
    while (height - 1 - bottom < limit && bar(bottom)) bottom--
    return if (top >= limit && height - 1 - bottom >= limit) 0 until height else top..bottom
}
