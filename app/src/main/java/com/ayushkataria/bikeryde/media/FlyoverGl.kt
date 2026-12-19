package com.ayushkataria.bikeryde.media

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * An OpenGL ES 3 context, drawing into [surface] or, without one, into memory. Everything that uses
 * it, including [release], must stay on the thread that created it.
 */
internal class EglTarget(surface: Surface?, width: Int, height: Int) {
    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var target: EGLSurface = EGL14.EGL_NO_SURFACE

    init {
        try {
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "No EGL" }
            val attributes = mutableListOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, if (surface != null) EGL14.EGL_WINDOW_BIT else EGL14.EGL_PBUFFER_BIT
            )
            if (surface != null) attributes += listOf(EGL_RECORDABLE_ANDROID, 1)
            attributes += EGL14.EGL_NONE
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(
                EGL14.eglChooseConfig(display, attributes.toIntArray(), 0, configs, 0, 1, count, 0) && count[0] > 0
            ) { "No OpenGL ES 3" }
            context = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
            )
            check(context != EGL14.EGL_NO_CONTEXT) { "No OpenGL ES 3 context" }
            target = if (surface != null) {
                EGL14.eglCreateWindowSurface(display, configs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
            } else {
                EGL14.eglCreatePbufferSurface(
                    display, configs[0],
                    intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0
                )
            }
            check(target != EGL14.EGL_NO_SURFACE) { "No surface to draw on" }
            check(EGL14.eglMakeCurrent(display, target, target, context)) { "Can't draw on the surface" }
        } catch (e: RuntimeException) {
            release()
            throw e
        }
    }

    /** Hands the finished frame to the surface, as the one to show at [timeNs]. */
    fun submit(timeNs: Long) {
        EGLExt.eglPresentationTimeANDROID(display, target, timeNs)
        check(EGL14.eglSwapBuffers(display, target)) { "The encoder didn't take the frame" }
    }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (target != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, target)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        target = EGL14.EGL_NO_SURFACE
        context = EGL14.EGL_NO_CONTEXT
        EGL14.eglReleaseThread()
    }

    private companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}

/**
 * Draws a [FlyoverScene] with OpenGL: the ground with its map, and the route of [path] glowing on it. Needs a
 * current [EglTarget], whose release also frees everything made here.
 */
internal class FlyoverGl(
    private val scene: FlyoverScene,
    private val path: FlyoverPath,
    routeColors: IntArray,
    private val width: Int,
    private val height: Int
) {
    private val area = scene.area
    private val uniforms = HashMap<Pair<Int, String>, Int>()

    private val groundProgram = program(GROUND_VERTEX, GROUND_FRAGMENT)
    private val routeProgram = program(ROUTE_VERTEX, ROUTE_FRAGMENT)
    private val frameProgram = program(SCREEN_VERTEX, FRAME_FRAGMENT)
    private val overlayProgram = program(SCREEN_VERTEX, OVERLAY_FRAGMENT)

    private val normals = normalTexture()
    private val blockTextures = scene.blockMaps.mapValues { mapTexture(it.value) }
    private val tileTextures = scene.tileMaps.mapValues { mapTexture(it.value) }

    private val fine = Grid(128)
    private val coarse = Grid(64)
    private val tiles: List<Tile> = (0 until area.columns).flatMap { column ->
        (0 until area.rows).map { row -> Tile(column, row, if ((column to row) in tileTextures) fine else coarse) }
    }

    private val routeArray = routeBuffer(routeColors)
    private val emptyArray = vertexArray()

    private val sampled = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
    private val groundImage = frameTexture()
    private val routeImage = frameTexture()
    private val groundTarget = framebuffer(groundImage)
    private val routeTarget = framebuffer(routeImage)

    init {
        // Both images share their depth, so that hills hide the route behind them.
        val most = IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_SAMPLES, it, 0) }[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sampled)
        val buffers = IntArray(3).also { GLES30.glGenRenderbuffers(3, it, 0) }
        val formats = intArrayOf(GLES30.GL_RGBA8, GLES30.GL_RGBA8, GLES30.GL_DEPTH_COMPONENT24)
        val places = intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1, GLES30.GL_DEPTH_ATTACHMENT)
        for (i in 0..2) {
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, buffers[i])
            GLES30.glRenderbufferStorageMultisample(GLES30.GL_RENDERBUFFER, min(4, most), formats[i], width, height)
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, places[i], GLES30.GL_RENDERBUFFER, buffers[i])
        }
        checkFramebuffer()
    }

    fun draw(frame: FlyoverFrame, camera: FlyoverCamera) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sampled)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(true)
        GLES30.glDrawBuffers(2, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_COLOR_ATTACHMENT1), 0)
        GLES30.glClearBufferfv(GLES30.GL_COLOR, 0, SKY, 0)
        GLES30.glClearBufferfv(GLES30.GL_COLOR, 1, floatArrayOf(0f, 0f, 0f, 0f), 0)
        GLES30.glClearBufferfv(GLES30.GL_DEPTH, 0, floatArrayOf(1f), 0)

        GLES30.glDrawBuffers(2, intArrayOf(GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_NONE), 0)
        drawGround(frame, camera)
        GLES30.glDrawBuffers(2, intArrayOf(GLES30.GL_NONE, GLES30.GL_COLOR_ATTACHMENT1), 0)
        drawRoute(frame, camera)

        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, sampled)
        copy(GLES30.GL_COLOR_ATTACHMENT0, groundTarget)
        copy(GLES30.GL_COLOR_ATTACHMENT1, routeTarget)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(frameProgram)
        bind(0, groundImage, frameProgram, "ground")
        bind(1, routeImage, frameProgram, "route")
        fillScreen()
        checkGl("frame")
    }

    /** Makes a texture of [bitmap], which must have the size of the frame, for [drawOverlay]. */
    fun overlayTexture(bitmap: Bitmap): Int {
        val texture = texture(GLES30.GL_LINEAR)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        checkGl("overlay texture")
        return texture
    }

    fun updateOverlay(texture: Int, bitmap: Bitmap) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bitmap)
    }

    fun drawOverlay(texture: Int) {
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendEquation(GLES30.GL_FUNC_ADD)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(overlayProgram)
        bind(0, texture, overlayProgram, "overlay")
        fillScreen()
        checkGl("overlay")
    }

    fun read(): Bitmap {
        val buffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buffer)
        checkGl("read")
        val upsideDown = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        upsideDown.copyPixelsFromBuffer(buffer)
        val flip = Matrix().apply { setScale(1f, -1f) }
        return Bitmap.createBitmap(upsideDown, 0, 0, width, height, flip, false)
    }

    private fun drawGround(frame: FlyoverFrame, camera: FlyoverCamera) {
        GLES30.glUseProgram(groundProgram)
        GLES30.glUniformMatrix4fv(uniform(groundProgram, "camera"), 1, false, camera.matrix, 0)
        GLES30.glUniform3f(
            uniform(groundProgram, "eye"), frame.eye[0].toFloat(), frame.eye[1].toFloat(), frame.eye[2].toFloat()
        )
        GLES30.glUniform2f(uniform(groundProgram, "tiles"), area.columns.toFloat(), area.rows.toFloat())
        GLES30.glUniform1f(uniform(groundProgram, "tileSize"), area.tileSize.toFloat())
        GLES30.glUniform1f(uniform(groundProgram, "meters"), area.elevation(1.0).toFloat())
        GLES30.glUniform1f(uniform(groundProgram, "brightness"), FlyoverScene.MAP_BRIGHTNESS)
        // The air has to clear as the camera pulls back, or the route would fade away.
        val haze = 5.8 + frame.pullBack * max(area.span * 3.4, 10.0)
        GLES30.glUniform1f(uniform(groundProgram, "haze"), haze.toFloat())
        bind(0, normals, groundProgram, "normals")
        val n = FlyoverScene.BLOCK
        for (tile in tiles) {
            if (!isVisible(tile, camera.matrix)) continue
            val block = blockTextures.getValue(tile.column / n to tile.row / n)
            bind(1, block, groundProgram, "ground")
            bind(2, tileTextures[tile.column to tile.row] ?: block, groundProgram, "closeGround")
            GLES30.glUniform2f(uniform(groundProgram, "tile"), tile.column.toFloat(), tile.row.toFloat())
            GLES30.glUniform3f(
                uniform(groundProgram, "blockPart"), tile.column % n / n.toFloat(), tile.row % n / n.toFloat(), 1f / n
            )
            fun sharp(column: Int, row: Int) = if ((column to row) in tileTextures) 1f else 0f
            GLES30.glUniform1f(uniform(groundProgram, "sharp"), sharp(tile.column, tile.row))
            GLES30.glUniform4f(
                uniform(groundProgram, "sharpAround"),
                sharp(tile.column - 1, tile.row), sharp(tile.column, tile.row - 1),
                sharp(tile.column + 1, tile.row), sharp(tile.column, tile.row + 1)
            )
            GLES30.glBindVertexArray(tile.vertexArray)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, tile.grid.indexCount, GLES30.GL_UNSIGNED_SHORT, 0)
        }
        checkGl("ground")
    }

    /** The brightest of overlapping strokes counts, so segments join without visible seams. */
    private fun drawRoute(frame: FlyoverFrame, camera: FlyoverCamera) {
        val segments = frame.position.toInt()
        if (segments <= 0) return
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendEquation(GLES30.GL_MAX)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(routeProgram)
        GLES30.glUniformMatrix4fv(uniform(routeProgram, "camera"), 1, false, camera.matrix, 0)
        GLES30.glUniform2f(uniform(routeProgram, "screen"), width.toFloat(), height.toFloat())
        GLES30.glUniform1f(uniform(routeProgram, "reach"), width * 0.0315f)
        GLES30.glUniform1f(uniform(routeProgram, "core"), width * 0.0048f)
        GLES30.glBindVertexArray(routeArray)
        val strength = uniform(routeProgram, "strength")
        GLES30.glUniform1f(strength, 1f)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, segments)
        // Once more without the hills in the way: the route shimmers through them.
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUniform1f(strength, 0.22f)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, segments)
        checkGl("route")
    }

    /** Whether any of a tile's box may be in view. */
    private fun isVisible(tile: Tile, m: FloatArray): Boolean {
        val size = area.tileSize.toFloat()
        val outside = IntArray(5)
        for (corner in 0..7) {
            val x = (tile.column + (corner and 1)) * size
            val y = -(tile.row + (corner shr 1 and 1)) * size
            val z = if (corner and 4 == 0) tile.lowest else tile.highest
            val cx = m[0] * x + m[4] * y + m[8] * z + m[12]
            val cy = m[1] * x + m[5] * y + m[9] * z + m[13]
            val w = m[3] * x + m[7] * y + m[11] * z + m[15]
            if (cx < -w) outside[0]++
            if (cx > w) outside[1]++
            if (cy < -w) outside[2]++
            if (cy > w) outside[3]++
            if (w <= 0) outside[4]++
        }
        return outside.none { it == 8 }
    }

    /**
     * [cells] x [cells] squares over a tile, plus a skirt that hangs down its edges and hides any gap
     * to the next tile.
     */
    private class Grid(cells: Int) {
        private val side = cells + 1
        val vertexCount = side * side + side * 4
        val indexCount: Int

        /** Where each vertex is in the tile, x and y from 0 to 1. */
        val places = FloatArray(vertexCount * 2)
        val placeBuffer: Int
        val indexBuffer: Int

        init {
            for (row in 0 until side) for (column in 0 until side) {
                val i = row * side + column
                places[i * 2] = column / cells.toFloat()
                places[i * 2 + 1] = row / cells.toFloat()
            }
            indexCount = (cells * cells + cells * 4) * 6
            val indices = ByteBuffer.allocateDirect(indexCount * 2).order(ByteOrder.nativeOrder())
            fun square(a: Int, b: Int, c: Int, d: Int) {
                for (i in intArrayOf(a, b, c, b, d, c)) indices.putShort(i.toShort())
            }
            for (row in 0 until cells) for (column in 0 until cells) {
                val i = row * side + column
                square(i, i + 1, i + side, i + side + 1)
            }
            for (edge in 0..3) {
                val skirt = side * side + edge * side
                fun onEdge(n: Int) = when (edge) {
                    0 -> n
                    1 -> cells * side + n
                    2 -> n * side
                    else -> n * side + cells
                }
                for (n in 0 until side) {
                    places[(skirt + n) * 2] = places[onEdge(n) * 2]
                    places[(skirt + n) * 2 + 1] = places[onEdge(n) * 2 + 1]
                    if (n < cells) square(onEdge(n), onEdge(n + 1), skirt + n, skirt + n + 1)
                }
            }
            indices.position(0)
            placeBuffer = buffer(GLES30.GL_ARRAY_BUFFER, floats(places), places.size * 4)
            GLES30.glBindVertexArray(0)
            indexBuffer = buffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices, indexCount * 2)
        }

        fun isSkirt(vertex: Int) = vertex >= side * side
    }

    private inner class Tile(val column: Int, val row: Int, val grid: Grid) {
        val lowest: Float
        val highest: Float
        val vertexArray: Int

        init {
            val z = FloatArray(grid.vertexCount) { i ->
                val x = (column + grid.places[i * 2]) * area.tileSize
                val y = -(row + grid.places[i * 2 + 1]) * area.tileSize
                val ground = area.z(scene.heights.at(x, y))
                (if (grid.isSkirt(i)) ground - SKIRT else ground).toFloat()
            }
            lowest = z.min()
            highest = z.max()
            vertexArray = vertexArray()
            GLES30.glBindVertexArray(vertexArray)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, grid.placeBuffer)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
            buffer(GLES30.GL_ARRAY_BUFFER, floats(z), z.size * 4)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 1, GLES30.GL_FLOAT, false, 0, 0)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, grid.indexBuffer)
            GLES30.glBindVertexArray(0)
        }
    }

    /** Every segment of the route is drawn as one rectangle, from its own two ends. */
    private fun routeBuffer(colors: IntArray): Int {
        val count = FlyoverPath.SAMPLES
        val places = FloatArray(count * 3)
        val rgba = ByteBuffer.allocateDirect(count * 4)
        for (i in 0 until count) {
            places[i * 3] = path.xs[i].toFloat()
            places[i * 3 + 1] = path.ys[i].toFloat()
            places[i * 3 + 2] = path.zs[i].toFloat()
            val color = colors[path.pointIndexAt(i.toDouble())]
            rgba.put(Color.red(color).toByte()).put(Color.green(color).toByte()).put(Color.blue(color).toByte()).put(-1)
        }
        rgba.position(0)
        val array = vertexArray()
        GLES30.glBindVertexArray(array)
        buffer(GLES30.GL_ARRAY_BUFFER, floats(places), places.size * 4)
        for (end in 0..1) {
            GLES30.glEnableVertexAttribArray(end)
            GLES30.glVertexAttribPointer(end, 3, GLES30.GL_FLOAT, false, 12, end * 12)
            GLES30.glVertexAttribDivisor(end, 1)
        }
        buffer(GLES30.GL_ARRAY_BUFFER, rgba, count * 4)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 4, GLES30.GL_UNSIGNED_BYTE, true, 4, 0)
        GLES30.glVertexAttribDivisor(2, 1)
        GLES30.glBindVertexArray(0)
        return array
    }

    /** Which way the ground faces, at the full detail of the height map, for the light to fall on. */
    private fun normalTexture(): Int {
        val heights = scene.heights
        val most = IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
        check(most >= max(heights.width, heights.height)) { "The graphics chip is too limited" }
        val texture = texture(GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 8, GLES30.GL_RG8, heights.width, heights.height)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        val spacing = 2 * area.tileSize / HeightMap.PER_TILE
        // In strips, as the whole would take 32 MB at once.
        val strip = 64
        val bytes = ByteArray(heights.width * strip * 2)
        val buffer = ByteBuffer.allocateDirect(bytes.size)
        for (top in 0 until heights.height step strip) {
            var i = 0
            for (row in top until top + strip) {
                val above = max(row - 1, 0)
                val below = min(row + 1, heights.height - 1)
                for (column in 0 until heights.width) {
                    val left = heights[max(column - 1, 0), row]
                    val right = heights[min(column + 1, heights.width - 1), row]
                    val x = area.z(left - right)
                    val y = area.z(heights[column, below] - heights[column, above])
                    val length = sqrt(x * x + y * y + spacing * spacing)
                    bytes[i++] = ((x / length * 0.5 + 0.5) * 255 + 0.5).toInt().toByte()
                    bytes[i++] = ((y / length * 0.5 + 0.5) * 255 + 0.5).toInt().toByte()
                }
            }
            buffer.clear()
            buffer.put(bytes)
            buffer.position(0)
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, top, heights.width, strip, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, buffer
            )
        }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        checkGl("normals")
        return texture
    }

    private fun mapTexture(bitmap: Bitmap): Int {
        val texture = texture(GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        // Keeps roads sharp where they are seen at a flat angle, on chips that can.
        if (GLES30.glGetString(GLES30.GL_EXTENSIONS)?.contains("GL_EXT_texture_filter_anisotropic") == true) {
            GLES30.glTexParameterf(GLES30.GL_TEXTURE_2D, GL_TEXTURE_MAX_ANISOTROPY_EXT, 8f)
        }
        checkGl("map")
        return texture
    }

    private fun frameTexture(): Int {
        val texture = texture(GLES30.GL_LINEAR)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
        return texture
    }

    private fun framebuffer(texture: Int): Int {
        val framebuffer = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0
        )
        checkFramebuffer()
        return framebuffer
    }

    private fun copy(attachment: Int, target: Int) {
        GLES30.glReadBuffer(attachment)
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, target)
        GLES30.glBlitFramebuffer(
            0, 0, width, height, 0, 0, width, height, GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST
        )
    }

    private fun fillScreen() {
        GLES30.glBindVertexArray(emptyArray)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    private fun bind(unit: Int, texture: Int, program: Int, name: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(uniform(program, name), unit)
    }

    private fun uniform(program: Int, name: String): Int =
        uniforms.getOrPut(program to name) { GLES30.glGetUniformLocation(program, name) }

    private companion object {
        const val GL_TEXTURE_MAX_ANISOTROPY_EXT = 0x84FE
        const val SKIRT = 0.12

        /** Also in the ground's shader. */
        val SKY = floatArrayOf(0.030f, 0.034f, 0.045f, 1f)

        fun vertexArray(): Int = IntArray(1).also { GLES30.glGenVertexArrays(1, it, 0) }[0]

        fun texture(minFilter: Int): Int {
            val texture = IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, minFilter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            return texture
        }

        fun floats(values: FloatArray): ByteBuffer {
            val buffer = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
            buffer.asFloatBuffer().put(values)
            return buffer
        }

        fun buffer(target: Int, data: ByteBuffer, size: Int): Int {
            val buffer = IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
            GLES30.glBindBuffer(target, buffer)
            GLES30.glBufferData(target, size, data, GLES30.GL_STATIC_DRAW)
            return buffer
        }

        fun program(vertex: String, fragment: String): Int {
            val program = GLES30.glCreateProgram()
            for ((type, source) in listOf(GLES30.GL_VERTEX_SHADER to vertex, GLES30.GL_FRAGMENT_SHADER to fragment)) {
                val shader = GLES30.glCreateShader(type)
                GLES30.glShaderSource(
                    shader, "#version 300 es\nprecision highp float;\nprecision highp sampler2D;\n$source"
                )
                GLES30.glCompileShader(shader)
                val ok = IntArray(1).also { GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, it, 0) }[0]
                check(ok != 0) { "Shader: ${GLES30.glGetShaderInfoLog(shader)}" }
                GLES30.glAttachShader(program, shader)
            }
            GLES30.glLinkProgram(program)
            val ok = IntArray(1).also { GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, it, 0) }[0]
            check(ok != 0) { "Program: ${GLES30.glGetProgramInfoLog(program)}" }
            return program
        }

        fun checkGl(step: String) {
            val error = GLES30.glGetError()
            check(error == GLES30.GL_NO_ERROR) { "OpenGL error 0x${error.toString(16)} at $step" }
        }

        fun checkFramebuffer() {
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "Framebuffer 0x${status.toString(16)}" }
        }

        const val GROUND_VERTEX = """
            layout(location = 0) in vec2 place;
            layout(location = 1) in float z;
            uniform mat4 camera;
            uniform vec2 tile, tiles;
            uniform vec3 blockPart;
            uniform float tileSize;
            out vec2 areaPlace, blockPlace, tilePlace;
            out vec3 position;
            void main() {
                areaPlace = (tile + place) / tiles;
                blockPlace = blockPart.xy + place * blockPart.z;
                tilePlace = place;
                position = vec3((tile.x + place.x) * tileSize, -(tile.y + place.y) * tileSize, z);
                gl_Position = camera * vec4(position, 1.0);
            }
        """

        const val GROUND_FRAGMENT = """
            uniform sampler2D normals, ground, closeGround;
            uniform float sharp;
            uniform vec4 sharpAround;
            uniform vec3 eye;
            uniform float meters, brightness, haze;
            in vec2 areaPlace, blockPlace, tilePlace;
            in vec3 position;
            layout(location = 0) out vec4 color;
            const vec3 sky = vec3(0.030, 0.034, 0.045);
            void main() {
                vec2 n = texture(normals, areaPlace).rg * 2.0 - 1.0;
                vec3 normal = vec3(n, sqrt(max(1.0 - dot(n, n), 0.0)));
                float sun = max(dot(normal, normalize(vec3(-0.65, 0.45, 0.55))), 0.0);
                float above = 0.5 + 0.5 * normal.z;
                // The sharper map fades out towards the tiles that don't have one.
                vec4 inside = smoothstep(0.0, 0.3, vec4(tilePlace, 1.0 - tilePlace)) * (1.0 - sharpAround) + sharpAround;
                float closeUp = sharp * inside.x * inside.y * inside.z * inside.w;
                vec3 base = mix(texture(ground, blockPlace), texture(closeGround, tilePlace), closeUp).rgb / brightness;
                base *= 1.0 - 0.45 * smoothstep(0.12, 0.40, base.r);
                float snow = smoothstep(3700.0, 5300.0, position.z * meters) * smoothstep(0.45, 0.8, normal.z);
                vec3 c = base * (0.45 + 1.9 * sun + 0.25 * above)
                    + vec3(0.16, 0.175, 0.21) * snow * (0.15 + sun)
                    + vec3(0.035, 0.037, 0.045) * sun;
                float away = length(position - eye) / haze;
                c = mix(c, sky, 1.0 - exp(-away * away));
                vec2 edge = min(areaPlace, 1.0 - areaPlace);
                color = vec4(mix(sky, c, smoothstep(0.0, 0.05, min(edge.x, edge.y))), 1.0);
            }
        """

        const val ROUTE_VERTEX = """
            layout(location = 0) in vec3 from;
            layout(location = 1) in vec3 to;
            layout(location = 2) in vec4 rgba;
            uniform mat4 camera;
            uniform vec2 screen;
            uniform float reach;
            out vec2 place;
            flat out vec2 start, end;
            flat out vec3 tint;
            void main() {
                vec4 a = camera * vec4(from, 1.0);
                vec4 b = camera * vec4(to, 1.0);
                tint = rgba.rgb;
                if (a.w < 0.03 || b.w < 0.03) {
                    start = vec2(0.0);
                    end = vec2(0.0);
                    place = vec2(0.0);
                    gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
                    return;
                }
                start = (a.xy / a.w * 0.5 + 0.5) * screen;
                end = (b.xy / b.w * 0.5 + 0.5) * screen;
                vec2 along = end - start;
                float span = length(along);
                along = span > 0.0001 ? along / span : vec2(1.0, 0.0);
                vec2 across = vec2(-along.y, along.x) * ((gl_VertexID & 1) == 0 ? -reach : reach);
                bool atEnd = gl_VertexID > 1;
                place = (atEnd ? end + along * reach : start - along * reach) + across;
                vec4 c = atEnd ? b : a;
                // Without perspective, so that the distances in the fragment shader stay in pixels.
                gl_Position = vec4(place / screen * 2.0 - 1.0, c.z / c.w - 0.0006, 1.0);
            }
        """

        const val ROUTE_FRAGMENT = """
            uniform float core, reach, strength;
            in vec2 place;
            flat in vec2 start, end;
            flat in vec3 tint;
            layout(location = 1) out vec4 color;
            void main() {
                vec2 along = end - start;
                float t = clamp(dot(place - start, along) / max(dot(along, along), 0.000001), 0.0, 1.0);
                float away = length(place - start - along * t);
                float line = 1.0 - smoothstep(core - 1.0, core + 1.0, away);
                float glow = pow(max(1.0 - away / reach, 0.0), 2.6) * 0.55;
                color = vec4(tint * max(line, glow), line) * strength;
            }
        """

        /** One triangle that covers the whole screen. */
        const val SCREEN_VERTEX = """
            out vec2 place;
            void main() {
                place = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                gl_Position = vec4(place * 2.0 - 1.0, 0.0, 1.0);
            }
        """

        const val FRAME_FRAGMENT = """
            uniform sampler2D ground, route;
            in vec2 place;
            out vec4 color;
            void main() {
                vec4 line = texture(route, place);
                color = vec4(texture(ground, place).rgb * (1.0 - line.a) + line.rgb, 1.0);
            }
        """

        const val OVERLAY_FRAGMENT = """
            uniform sampler2D overlay;
            in vec2 place;
            out vec4 color;
            void main() { color = texture(overlay, vec2(place.x, 1.0 - place.y)); }
        """
    }
}
