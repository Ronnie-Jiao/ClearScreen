package com.clearscreen.prototype.backend

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions

internal object AdScreenshotImporter {
  data class Recognition(val title: String, val subtitle: String, val control: String)
  /** Only the selected URI is read. The bitmap is retained until the local OCR task finishes. */
  fun recognize(resolver: ContentResolver, uri: Uri, complete: (Result<Recognition>) -> Unit) {
    val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, dimensions) }
    require(dimensions.outWidth in 1..16_000 && dimensions.outHeight in 1..16_000) { "无法读取这张图片" }
    val edge = maxOf(dimensions.outWidth, dimensions.outHeight)
    var sample = 1
    while (edge / sample > 2_048) sample *= 2
    val decoded = resolver.openInputStream(uri)?.use {
      BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: error("无法读取这张图片")
    val recognizer = try {
      TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    } catch (error: Exception) {
      decoded.recycle()
      throw error
    }
    try {
      recognizer.process(InputImage.fromBitmap(decoded, 0)).addOnCompleteListener { task ->
        val outcome = try {
          runCatching {
            val result = task.result ?: error("截图识别失败")
            val lines = result.textBlocks.flatMap { block ->
              block.lines.mapNotNull { line ->
                val bounds = line.boundingBox ?: return@mapNotNull null
                AdCreativeRules.Text(line.text, AdGeometryRules.Box(bounds.left, bounds.top, bounds.right, bounds.bottom))
              }
            }
            val (title, subtitle) = AdScreenshotRule.suggest(lines, AdGeometryRules.Box(0, 0, decoded.width, decoded.height))
            val controls = lines.map { it.value.trim() }.filter {
              AdSemanticRules.controlLabel(listOf(it)) != null
            }.distinct()
            Recognition(title, subtitle, controls.singleOrNull().orEmpty())
          }
        } finally {
          decoded.recycle()
          recognizer.close()
        }
        complete(outcome)
      }
    } catch (error: Exception) {
      decoded.recycle()
      recognizer.close()
      throw error
    }
  }
}
