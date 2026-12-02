package com.jarvis.mobile

import android.graphics.BitmapFactory
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Bundled Latin-script model: screenshots stay on-device. One image is cached in memory only. */
object LocalScreenOcr {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private var lastKey: String? = null
    private var lastElements = emptyList<VisualElement>()

    suspend fun detect(png: ByteArray): List<VisualElement> {
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(png).contentToString()
        if (key == lastKey) return lastElements
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return emptyList()
        return suspendCancellableCoroutine { continuation ->
            recognizer.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener { text ->
                    val elements = text.textBlocks.flatMap { it.lines }.mapNotNull { line ->
                        line.boundingBox?.let { bounds ->
                            VisualElement(line.text, bounds.exactCenterX(), bounds.exactCenterY())
                        }
                    }
                    if (continuation.isActive) {
                        lastKey = key
                        lastElements = elements
                        continuation.resume(elements)
                    }
                }
                .addOnFailureListener { if (continuation.isActive) continuation.resume(emptyList()) }
                .addOnCompleteListener { bitmap.recycle() }
        }
    }
}
