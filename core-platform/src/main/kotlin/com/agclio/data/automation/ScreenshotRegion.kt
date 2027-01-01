package com.agclio.data.automation

import org.json.JSONObject

/** Source rectangle in pixels of the selected display, before JPEG scaling. */
data class ScreenshotRegion(val x: Int, val y: Int, val width: Int, val height: Int) {
    fun requireInside(screenWidth: Int, screenHeight: Int) {
        require(width > 0 && height > 0 && x >= 0 && y >= 0 &&
            width <= screenWidth && height <= screenHeight &&
            x <= screenWidth - width && y <= screenHeight - height) {
            "Screenshot region is outside the selected display."
        }
    }

    fun note(frame: FrameObservation) =
        "Frame ${frame.frameId} (${frame.imageWidth}x${frame.imageHeight}, region [$x,$y,$width,$height] " +
            "of ${frame.screenWidth}x${frame.screenHeight}). Use frame_id=\"${frame.frameId}\" with image_coordinates=true."

    companion object {
        internal fun parse(args: JSONObject, w: Int, h: Int): ScreenshotRegion? {
            if (!args.has("region")) return null
            val values = args.getJSONArray("region")
            require(values.length() == 4) { "Expected region [x,y,width,height]." }
            fun pixel(index: Int): Int {
                val n = values.get(index)
                require(n is Number && n.toDouble() == n.toInt().toDouble()) { "Expected integer pixels." }
                return n.toInt()
            }
            return ScreenshotRegion(pixel(0), pixel(1), pixel(2), pixel(3)).also { it.requireInside(w, h) }
        }
    }
}
