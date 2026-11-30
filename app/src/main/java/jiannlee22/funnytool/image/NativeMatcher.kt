package jiannlee22.funnytool.image

import android.graphics.Bitmap
import androidx.annotation.Keep

/** Match inputs are immutable native pixel buffers, owned by the recognition worker. */
@Keep
internal object NativeMatcher {
    init { System.loadLibrary("funnytool_matcher") }

    external fun create(bitmap: Bitmap, color: Boolean): Long
    external fun destroy(handle: Long)

    // Output is [x, y, score] in full-frame coordinates. 0 = no candidate, 1 = found, -1 = timed out.
    external fun find(source: Long, target: Long, left: Int, top: Int, right: Int, bottom: Int,
        width: Int, height: Int, budgetMs: Long, result: DoubleArray): Int
}
