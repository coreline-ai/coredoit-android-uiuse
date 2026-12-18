package com.coredoit.coredoit_android_use.vision

import android.graphics.Bitmap
import android.os.Looper
import com.coredoit.coredoit_android_use.advanced.Frame
import com.coredoit.coredoit_android_use.advanced.Line
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import java.text.Normalizer
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

object OcrEngine {
    private val direct = Executor { it.run() }

    /** Worker thread only. The caller owns the frame and must confirm the output before sharing. */
    fun recognize(frame: Frame, valid: () -> Boolean): List<Line> {
        if (Looper.myLooper() == Looper.getMainLooper()) throw Refused("busy")
        if (!valid() || Thread.currentThread().isInterrupted) throw Refused("cancelled")
        if (frame.snapshot.screen.truncated) throw Refused("unsafe_screen")
        val source = frame.bitmap
        val width = source.width
        val height = source.height
        if (width.toLong() * height !in 1L..16_000_000L) throw Refused("unsafe_screen")
        // Tasks.await timeout does not cancel ML Kit. Keep its copy alive until actual completion.
        val client = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        var copy: Bitmap? = null
        var submitted = false
        try {
            val bitmap = source.copy(Bitmap.Config.ARGB_8888, false) ?: throw Refused("ocr_failed")
            copy = bitmap
            val task = client.process(InputImage.fromBitmap(bitmap, 0))
            task.addOnCompleteListener(direct) {
                bitmap.recycle()
                client.close()
            }
            submitted = true
            val text = Tasks.await(task, 10, TimeUnit.SECONDS)
            val lines = text.textBlocks.flatMap { block ->
                block.lines.map { line ->
                    val r = line.boundingBox ?: throw Refused("unsafe_screen")
                    Line(line.text, r.left, r.top, r.right, r.bottom)
                }
            }
            return checked(lines, width, height, valid)
        } catch (e: Refused) {
            throw e
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Refused("cancelled")
        } catch (_: java.util.concurrent.TimeoutException) {
            throw Refused("timeout")
        } catch (_: Exception) {
            throw Refused("ocr_failed")
        } finally {
            if (!submitted) {
                copy?.recycle()
                client.close()
            }
        }
    }

    private val sensitive = Regex(
        """비밀번호|암호|인증번호|인증코드|일회용|보안코드|주민등록|계좌번호|password|passcode|verificationcode|otp|apikey|bearer|@|(?:\p{Nd}[-.()]*){6}""",
        RegexOption.IGNORE_CASE
    )

    // Defense in depth, not a substitute for the capture gate or user review.
    internal fun checked(lines: List<Line>, width: Int, height: Int, valid: () -> Boolean): List<Line> {
        if (!valid()) throw Refused("cancelled")
        if (lines.size > 256 || lines.any {
                it.left !in 0 until it.right || it.right > width ||
                    it.top !in 0 until it.bottom || it.bottom > height || it.text.length > 256
            }) throw Refused("unsafe_screen")
        val normalized = Normalizer.normalize(lines.joinToString("") { it.text }, Normalizer.Form.NFKC)
        if (normalized.any { it.isISOControl() || it.category == CharCategory.FORMAT } ||
            sensitive.containsMatchIn(normalized.filterNot { it.isWhitespace() })) throw Refused("unsafe_screen")
        if (!valid() || Thread.currentThread().isInterrupted) throw Refused("cancelled")
        return lines.filterNot { it.text.isBlank() }
    }
}
