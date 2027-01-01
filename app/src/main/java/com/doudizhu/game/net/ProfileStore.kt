package com.doudizhu.game.net

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * 玩家本地资料（名字 + 头像）持久化：
 * - 名字存 SharedPreferences；
 * - 头像文件保存在内部存储 filesDir/profile_avatar.jpg（应用重启自动加载）；
 * - 网络传输使用压缩后的 Base64（约 144x144 JPEG），避免 JSON 过大。
 */
class ProfileStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("player_profile", Context.MODE_PRIVATE)
    private val avatarFile = File(context.filesDir, "profile_avatar.jpg")

    var name: String = run {
        val saved = prefs.getString("name", null)
        if (!saved.isNullOrBlank()) saved
        else "玩家${Random.nextInt(1000, 9999)}".also {
            prefs.edit().putString("name", it).apply()
        }
    }
    private var avatarBitmap: Bitmap? = loadAvatarFile()

    private fun loadAvatarFile(): Bitmap? {
        return try {
            if (avatarFile.exists()) BitmapFactory.decodeFile(avatarFile.absolutePath) else null
        } catch (_: Throwable) {
            null
        }
    }

    fun saveName(newName: String) {
        val trimmed = newName.trim().take(16).ifEmpty { name }
        name = trimmed
        prefs.edit().putString("name", trimmed).apply()
    }

    fun getAvatar(): Bitmap? = avatarBitmap

    /** 从文件选择器 Uri 导入头像：自适应中心裁剪为正方形并缩放保存 */
    fun importAvatar(uri: Uri): Bitmap? {
        return try {
            val resolver = context.contentResolver
            // 第一遍只读尺寸，计算采样率，避免大图 OOM
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            var sample = 1
            val maxSide = max(opts.outWidth, opts.outHeight)
            while (maxSide / sample > 1024) sample *= 2
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val source = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null
            val side = min(source.width, source.height)
            if (side <= 0) return null
            val sx = (source.width - side) / 2
            val sy = (source.height - side) / 2
            val cropped = Bitmap.createBitmap(source, sx, sy, side, side)
            val scaled = Bitmap.createScaledBitmap(cropped, 256, 256, true)
            if (cropped !== source && cropped !== scaled) cropped.recycle()
            if (source !== scaled && source !== cropped) source.recycle()
            avatarBitmap = scaled
            FileOutputStream(avatarFile).use { os ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 90, os)
            }
            scaled
        } catch (_: Throwable) {
            null
        }
    }

    /** 生成用于网络传输的小头像 Base64（144x144 JPEG） */
    fun avatarBase64(): String {
        val bmp = avatarBitmap ?: return ""
        return try {
            val small = Bitmap.createScaledBitmap(bmp, 144, 144, true)
            val bos = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 82, bos)
            if (small !== bmp) small.recycle()
            Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            ""
        }
    }

    companion object {
        fun decodeAvatar(b64: String?): Bitmap? {
            if (b64.isNullOrEmpty()) return null
            return try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
