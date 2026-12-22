package com.checkpointvpn.oneclick.core

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object QrImporter {
    suspend fun scanWithCamera(context: Context): String {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        val scanner = GmsBarcodeScanning.getClient(context, options)
        val raw = suspendCancellableCoroutine<String> { cont ->
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    val value = barcode.rawValue
                    if (value.isNullOrBlank()) {
                        cont.resumeWithException(IllegalStateException("QR code contained no text."))
                    } else {
                        cont.resume(value)
                    }
                }
                .addOnCanceledListener {
                    cont.cancel()
                }
                .addOnFailureListener { err ->
                    cont.resumeWithException(err)
                }
        }
        return Totp.normalizedSecret(raw)
    }

    suspend fun decodeFromImageUri(context: Context, uri: Uri): String {
        val image = InputImage.fromFilePath(context, uri)
        val options = BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .build()
        val scanner = BarcodeScanning.getClient(options)
        val raw = suspendCancellableCoroutine<String> { cont ->
            scanner.process(image)
                .addOnSuccessListener { barcodes ->
                    val value = barcodes.firstNotNullOfOrNull { it.rawValue?.takeIf(String::isNotBlank) }
                    if (value == null) {
                        cont.resumeWithException(IllegalStateException("No QR code found in the image."))
                    } else {
                        cont.resume(value)
                    }
                }
                .addOnFailureListener { err ->
                    cont.resumeWithException(err)
                }
        }
        return Totp.normalizedSecret(raw)
    }
}
