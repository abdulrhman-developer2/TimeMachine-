package com.abdulrhman.timemachine.storage

import android.content.Context
import android.graphics.Bitmap
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import java.io.FileOutputStream

/**
 * Arabic on-screen OCR (0.1.6) — Tesseract via tess-two 9.1.0, on-device.
 *
 * Why Tesseract: ML Kit on-device text recognition has NO Arabic-script
 * model (see OcrIndex — the bundled model is Latin only). Tesseract
 * ships its Arabic language data (`ara.traineddata`, tessdata_fast,
 * ~1.4 MB) inside the APK, so Arabic words on screen become searchable
 * with no internet and no download.
 *
 * How it works: on first use, `ara.traineddata` is copied from APK
 * assets (`assets/tessdata/ara.traineddata`) to the app's private files
 * dir (`filesDir/tessdata/`), because Tesseract can only read language
 * data from a real file path. One TessBaseAPI instance is then kept
 * for the life of the process and reused for every frame.
 *
 * HONEST LIMITS — read this before expecting perfect Arabic results:
 * the fast model is quick but less accurate than ML Kit's Latin model,
 * especially on small text, low contrast, or decorative fonts. It can
 * also take a few seconds per frame, so the first full indexing pass
 * is slower than 0.1.4/0.1.5. Latin text is still read by ML Kit and
 * the two engines' results are merged (see OcrIndex.indexSegments).
 *
 * Background-only and never throws: if the native library or the
 * language data cannot load, the engine is marked unavailable and
 * search simply skips Arabic OCR — Latin OCR, markers, pins, app and
 * time search keep working.
 */
object ArabicOcr {
    private const val LANGUAGE = "ara"
    private const val TRAINEDDATA_NAME = "ara.traineddata"
    private const val ASSET_PATH = "tessdata/$TRAINEDDATA_NAME"

    @Volatile
    var engineAvailable: Boolean? = null
        private set

    private var api: TessBaseAPI? = null
    private var initFailed = false

    /**
     * Recognise Arabic text in one frame. Null when the engine is
     * unavailable or the frame has no readable Arabic text. Never
     * throws. Call off the main thread (indexing thread only).
     */
    @Synchronized
    fun recognize(context: Context, bitmap: Bitmap): String? {
        val tess = getApi(context) ?: return null
        return try {
            tess.setImage(bitmap)
            tess.utF8Text?.trim()?.ifBlank { null }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { tess.clear() }
        }
    }

    @Synchronized
    private fun getApi(context: Context): TessBaseAPI? {
        api?.let { return it }
        if (initFailed) return null
        return try {
            val dataPath = prepareDataDir(context) ?: run {
                initFailed = true
                engineAvailable = false
                return null
            }
            val tess = TessBaseAPI()
            if (!tess.init(dataPath, LANGUAGE)) {
                initFailed = true
                engineAvailable = false
                runCatching { tess.end() }
                return null
            }
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            api = tess
            engineAvailable = true
            tess
        } catch (_: Exception) {
            initFailed = true
            engineAvailable = false
            null
        }
    }

    /**
     * Ensure filesDir/tessdata/ara.traineddata exists, copying it from
     * APK assets on first use. Returns the data dir (the parent of
     * tessdata/) for TessBaseAPI.init, or null on failure.
     */
    private fun prepareDataDir(context: Context): String? {
        val tessdataDir = File(context.filesDir, "tessdata")
        val traineddata = File(tessdataDir, TRAINEDDATA_NAME)
        if (traineddata.exists() && traineddata.length() > 0) {
            return context.filesDir.absolutePath
        }
        return try {
            tessdataDir.mkdirs()
            context.assets.open(ASSET_PATH).use { input ->
                FileOutputStream(traineddata).use { output ->
                    input.copyTo(output)
                }
            }
            if (traineddata.exists() && traineddata.length() > 0) {
                context.filesDir.absolutePath
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}
