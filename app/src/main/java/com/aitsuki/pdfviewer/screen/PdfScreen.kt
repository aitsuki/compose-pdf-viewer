package com.aitsuki.pdfviewer.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aitsuki.pdfviewer.compose.PdfViewer
import com.aitsuki.pdfviewer.util.PdfFileUtils
import kotlinx.coroutines.CancellationException
import java.io.File


@Composable
fun PdfScreen(path: String) {
    val context = LocalContext.current

    val isRemote = path.startsWith("http://") || path.startsWith("https://")
    var downloadKey by remember(path) { mutableIntStateOf(0) }
    var downloading by remember(path, downloadKey) { mutableStateOf(isRemote) }
    var downloadError by remember(path, downloadKey) { mutableStateOf(false) }
    var downloadProgress by remember(path, downloadKey) { mutableFloatStateOf(0f) }
    var pdfFile by remember(path, downloadKey) { mutableStateOf(if (isRemote) null else File(path)) }

    LaunchedEffect(path, downloadKey) {
        if (isRemote) {
            try {
                pdfFile = PdfFileUtils.downloadPDF(
                    context, path, { downloadProgress = it }, cacheEnabled = downloadKey == 0,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                downloadError = true
            } finally {
                downloading = false
            }
        }
    }

    Scaffold { innerPadding ->
        if (downloading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(56.dp),
                    progress = { downloadProgress },
                )
                Text(" " + (downloadProgress * 100).toInt().toString() + "%", fontSize = 12.sp)
            }
        } else if (downloadError) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Button(onClick = { downloadKey += 1 }) {
                    Text("Retry")
                }
            }
        }

        pdfFile?.let {
            PdfViewer(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                pdfFile = it,
                errorContent = { _, retryOpen ->
                    Button(onClick = { if (isRemote) downloadKey++ else retryOpen() }) {
                        Text("Couldn't open PDF. Retry")
                    }
                },
            )
        }
    }
}
