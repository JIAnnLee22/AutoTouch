package jiannlee22.funnytool.image

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import jiannlee22.funnytool.FunnyToolApp
import jiannlee22.funnytool.TapAccessibilityService

/** Translucent bridge for explicit MediaProjection consent requested from the floating controls. */
internal class ImageOverlayConsentActivity : ComponentActivity() {
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val purpose = purpose()
        val data = result.data
        val service = TapAccessibilityService.instance
        if (purpose != null && result.resultCode == Activity.RESULT_OK && data != null && service?.hasImageToolbar == true) {
            val config = (application as FunnyToolApp).images.state.value.config
            ImageCaptureService.start(this, result.resultCode, data, purpose, options = config.options,
                groupId = config.selectedGroupId)
        } else if (result.resultCode != Activity.RESULT_OK) {
            ImageCaptureService.report("未获得屏幕共享授权，已取消")
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (purpose() == null || TapAccessibilityService.instance?.hasImageToolbar != true) {
            finish()
        } else if (savedInstanceState == null) {
            runCatching { consent.launch(ImageCaptureService.request(this)) }.onFailure {
                ImageCaptureService.report("无法打开屏幕共享授权：${it.message}")
                finish()
            }
        }
    }

    private fun purpose() = when (intent.action) {
        "opencv_run" -> ImagePurpose.RUN
        "opencv_crop" -> ImagePurpose.CROP
        else -> null
    }
}
