package com.doudizhu.game.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 头像存取：
 * - 从系统文件选择器读取图片，按中心自适应裁剪为正方形并缩放到 256×256 保存；
 * - 启动时加载已保存头像；
 * - 联机时压缩为 96×96 PNG 传输给其他玩家。
 */
object AvatarStore {

    private const val FILE_NAME = "avatar.png"
    private const val SAVE_SIZE = 256
    private const val SHARE_SIZE = 96

    fun load(context: Context): Bitmap? {
        return try {
            val f = File(context.filesDir, FILE_NAME)
            if (!f.exists()) null else BitmapFactory.decodeFile(f.absolutePath)
        } catch (_: Throwable) {
            null
        }
    }

    /** 选择图片 → 中心裁剪正方形 → 保存；失败返回 null */
    fun saveFromUri(context: Context, uri: Uri): Bitmap? {
        return try {
            val resolver = context.contentResolver
            // 1) 读取尺寸，按需降采样（避免超大图 OOM）
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return null
            val rotated = applyExifRotation(context, uri, raw)
            val square = centerCropSquare(rotated, SAVE_SIZE)
            // 写出到应用私有目录（无需存储权限）
            File(context.filesDir, FILE_NAME).outputStream().use { os ->
                square.compress(Bitmap.CompressFormat.PNG, 100, os)
            }
            square
        } catch (_: Throwable) {
            null
        }
    }

    private fun applyExifRotation(context: Context, uri: Uri, bitmap: Bitmap): Bitmap {
        return try {
            val orientation = context.contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
            val degrees = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (degrees == 0f) bitmap else {
                val m = Matrix().apply { postRotate(degrees) }
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
            }
        } catch (_: Throwable) {
            bitmap
        }
    }

    /** 中心裁剪正方形并缩放到 target×target */
    private fun centerCropSquare(src: Bitmap, target: Int): Bitmap {
        val side = minOf(src.width, src.height)
        val left = (src.width - side) / 2
        val top = (src.height - side) / 2
        val out = Bitmap.createBitmap(target, target, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(
            src,
            Rect(left, top, left + side, top + side),
            RectF(0f, 0f, target.toFloat(), target.toFloat()),
            paint
        )
        return out
    }

    /** 编码为联机传输用的小图（PNG） */
    fun encodeForNetwork(bitmap: Bitmap?): ByteArray? {
        if (bitmap == null) return null
        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, SHARE_SIZE, SHARE_SIZE, true)
            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.PNG, 90, bos)
            bos.toByteArray()
        } catch (_: Throwable) {
            null
        }
    }

    fun decode(bytes: ByteArray?): Bitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            null
        }
    }
}
