package com.algermusic.player.ui.components

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.toBitmap
import com.algermusic.player.model.SongItem
import com.algermusic.player.ui.theme.EmeraldAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * 封面长按高清预览与保存原图弹窗：
 * 优先复用内存/Coil 已解码原图作为兜底，支持一键保存至系统相册 Pictures/AlgerMusic。
 */
@Composable
fun CoverPreviewSaveDialog(
    song: SongItem,
    fallbackBitmap: Bitmap? = null,
    onDismiss: () -> Unit,
    onResultToast: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isSaving by remember { mutableStateOf(false) }

    val fullUrl = remember(song.id, song.safePicUrl, song.highResCoverUrl) {
        val base = song.safePicUrl.ifBlank { song.highResCoverUrl }
        if (base.contains("126.net", ignoreCase = true)) {
            base.substringBefore("?")
        } else {
            base
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.88f))
                .clickable(onClick = onDismiss)
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 18.dp)
            ) {
                Icon(Icons.Filled.Close, contentDescription = "关闭", tint = Color.White)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = false) {},
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.92f)
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(22.dp))
                ) {
                    CoverArtImage(
                        model = fullUrl.ifBlank { song.highResCoverUrl },
                        contentDescription = song.name,
                        modifier = Modifier.fillMaxSize(),
                        cornerRadius = 22.dp,
                        decodeSizePx = 1200
                    )
                }

                Text(
                    text = song.name,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = song.artistText,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(Modifier.height(4.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            if (isSaving) return@Button
                            isSaving = true
                            scope.launch {
                                val res = saveCoverToGallery(context, song, fullUrl, fallbackBitmap)
                                isSaving = false
                                res.onSuccess {
                                    onResultToast("已保存高清封面到相册")
                                    onDismiss()
                                }.onFailure { ex ->
                                    onResultToast("保存封面失败：${ex.message ?: "未知错误"}")
                                }
                            }
                        },
                        enabled = !isSaving,
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldAccent),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                        } else {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(if (isSaving) "保存中..." else "保存高清原图", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

private suspend fun saveCoverToGallery(
    context: Context,
    song: SongItem,
    fullUrl: String,
    fallbackBitmap: Bitmap?
): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        var bitmap: Bitmap? = null
        if (fullUrl.isNotBlank()) {
            val loader = ImageLoader(context)
            val req = ImageRequest.Builder(context)
                .data(fullUrl)
                .build()
            val result = loader.execute(req)
            if (result is SuccessResult) {
                bitmap = result.image.toBitmap()
            }
        }
        if (bitmap == null && fullUrl.startsWith("/")) {
            bitmap = BitmapFactory.decodeFile(fullUrl)
        }
        if (bitmap == null) {
            bitmap = fallbackBitmap
        }
        val finalBitmap = bitmap ?: error("暂无可保存的封面图像")

        val safeTitle = song.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(40).ifBlank { "cover" }
        val fileName = "Alger_${safeTitle}_${System.currentTimeMillis()}.jpg"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AlgerMusic")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建相册文件")
            resolver.openOutputStream(uri)?.use { out ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
            } ?: error("无法写入相册文件")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "AlgerMusic")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, fileName)
            FileOutputStream(outFile).use { out ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 96, out)
            }
        }
        Unit
    }
}
