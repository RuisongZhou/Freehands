package dev.freehands.media

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileNotFoundException

/** Pictures Freehands makes: in the gallery, or for one paste. */
object Photos {
    private val COLLECTION = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun save(context: Context, picture: Bitmap): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Freehands_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Freehands")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(COLLECTION, values) ?: return null
        val written = runCatching {
            resolver.openOutputStream(uri)!!.use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.getOrDefault(false)
        if (!written) {
            resolver.delete(uri, null, null)
            return null
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        return uri
    }

    /** The newest picture Freehands saved; it can see no others. */
    fun latest(context: Context): Uri? = context.contentResolver.query(
        COLLECTION, arrayOf(MediaStore.Images.Media._ID), null, null, "${MediaStore.Images.Media._ID} DESC",
    )?.use { if (it.moveToFirst()) ContentUris.withAppendedId(COLLECTION, it.getLong(0)) else null }

    fun toClipboard(context: Context, picture: Bitmap) {
        val dir = File(context.cacheDir, "clip").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }  // only the last one can still be pasted
        val file = File(dir, "${System.currentTimeMillis()}.png")
        file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri = Uri.parse("content://${context.packageName}.clip/${file.name}")
        val clip = ClipData(ClipDescription("Freehands", arrayOf("image/png")), ClipData.Item(uri))
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }
}

/** Hands the copied picture to the app that pastes it; the system grants the read. */
class ClipProvider : ContentProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment?.takeIf { NAME.matches(it) } ?: throw FileNotFoundException()
        return ParcelFileDescriptor.open(File(File(context!!.cacheDir, "clip"), name), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/png"
    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

    private companion object { val NAME = Regex("\\d{1,20}\\.png") }
}
