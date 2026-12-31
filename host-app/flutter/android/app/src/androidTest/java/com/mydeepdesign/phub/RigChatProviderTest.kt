package com.mydeepdesign.phub

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The role chat adapter can only return verified file paths to Rust. */
class RigChatProviderTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun verifiesWeightsAndProjectorBeforeGivingRustAccess() {
        val weights = "fixture weights".toByteArray()
        val image = "fixture projector".toByteArray()
        val projector = LocalFiles("test-vision", image.size.toLong(), HostServicePolicy.sha256Hex(image))
        val spec = LocalFiles("test", weights.size.toLong(), HostServicePolicy.sha256Hex(weights), projector = projector)
        val model = File.createTempFile("rig-chat", ".gguf", app.cacheDir)
        val vision = File.createTempFile("rig-vision", ".gguf", app.cacheDir)
        try {
            model.writeBytes(ByteArray(weights.size))
            assertEquals("model_missing", assertThrows(BusinessFailure::class.java) {
                spec.verifiedAccess(model, null)
            }.code)
            model.writeBytes(weights)
            assertEquals(mapOf("path" to model.absolutePath, "profile" to "qwen"), spec.verifiedAccess(model, null))
            assertEquals("vision_missing", assertThrows(BusinessFailure::class.java) {
                spec.verifiedAccess(model, vision)
            }.code)
            vision.writeBytes(image)
            assertEquals(vision.absolutePath, spec.verifiedAccess(model, vision)["projector"])
            val companion = LocalFiles("fixture", spec.size, spec.sha, companionVersion = 2)
            assertEquals("companion", companion.verifiedAccess(model, null)["profile"])
            assertThrows(BusinessFailure::class.java) { companion.verifiedAccess(model, vision) }
        } finally {
            model.delete()
            vision.delete()
        }
    }
}
