package jiannlee22.funnytool.image

import android.graphics.Bitmap
import androidx.annotation.Keep
import java.nio.ByteBuffer

/** Match inputs are immutable native pixel buffers, owned by the recognition worker or frame holder. */
@Keep
internal object NativeMatcher {
    const val BACKEND_AUTO = 0
    const val BACKEND_GPU = 1
    const val BACKEND_CPU = 2

    init { System.loadLibrary("funnytool_matcher") }

    external fun create(bitmap: Bitmap, color: Boolean): Long
    external fun createRoi(bitmap: Bitmap, roiLeft: Int, roiTop: Int, roiRight: Int, roiBottom: Int, color: Boolean): Long
    external fun createFromRgba(
        buffer: ByteBuffer,
        fullWidth: Int,
        fullHeight: Int,
        pixelStride: Int,
        rowStride: Int,
        roiLeft: Int,
        roiTop: Int,
        roiRight: Int,
        roiBottom: Int,
        color: Boolean,
    ): Long

    external fun destroy(handle: Long)
    external fun sameRegion(aHandle: Long, bHandle: Long, left: Int, top: Int, right: Int, bottom: Int): Boolean

    external fun gpuCreate(): Long
    external fun gpuDestroy(gpuHandle: Long)

    // Output is [x, y, score, usedGpu] in full-frame coordinates. 0 = no candidate, 1 = found, -1 = timed out.
    external fun find(
        source: Long,
        target: Long,
        gpuHandle: Long,
        backendMode: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        width: Int,
        height: Int,
        budgetMs: Long,
        result: DoubleArray,
    ): Int
}
