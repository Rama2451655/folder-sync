package com.triovision.foldersync.media

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile

data class AlbumMediaItem(
    val uniqueKey: String,
    val uri: Uri,
    val albumFolderName: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long
)

class AlbumScanner(private val context: Context) {

    fun scanAlbumFolders(includeVideos: Boolean): List<AlbumMediaItem> {
        val results = mutableListOf<AlbumMediaItem>()
        runCatching {
            results += queryMediaCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/jpeg")
        }
        if (includeVideos) {
            runCatching {
                results += queryMediaCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/mp4")
            }
        }
        return results
    }

    fun scanPickedFolderTree(treeUri: Uri): List<AlbumMediaItem> {
        val rootDoc = runCatching { DocumentFile.fromTreeUri(context, treeUri) }.getOrNull()
            ?: return emptyList()
        val rootFolderName = rootDoc.name ?: "SelectedFolder"
        val items = mutableListOf<AlbumMediaItem>()

        fun traverse(dir: DocumentFile, relativeFolderPath: String) {
            val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
            for (child in children) {
                val childName = child.name ?: continue
                if (childName.startsWith(".")) continue
                if (child.isDirectory) {
                    traverse(child, "$relativeFolderPath/$childName")
                } else if (child.isFile) {
                    val size = child.length()
                    val modified = child.lastModified()
                    val mime = child.type ?: "application/octet-stream"
                    items.add(
                        AlbumMediaItem(
                            uniqueKey = "manual_${relativeFolderPath}_${childName}_${size}_$modified",
                            uri = child.uri,
                            albumFolderName = relativeFolderPath,
                            fileName = childName,
                            mimeType = mime,
                            sizeBytes = size
                        )
                    )
                }
            }
        }

        traverse(rootDoc, rootFolderName)
        return items
    }

    fun listImmediateSubfolders(parentTreeUri: Uri): List<Triple<Uri, String, Int>> {
        val parentDoc = runCatching { DocumentFile.fromTreeUri(context, parentTreeUri) }.getOrNull()
            ?: return emptyList()
        val subfolders = mutableListOf<Triple<Uri, String, Int>>()
        val children = runCatching { parentDoc.listFiles() }.getOrDefault(emptyArray())
        for (child in children) {
            val name = child.name ?: continue
            if (child.isDirectory && !name.startsWith(".")) {
                val count = scanPickedFolderTree(child.uri).size
                subfolders.add(Triple(child.uri, name, count))
            }
        }
        return subfolders
    }

    fun scanMultiplePickedFolders(treeUris: List<Uri>): List<AlbumMediaItem> {
        val combined = mutableListOf<AlbumMediaItem>()
        for (uri in treeUris) {
            combined += scanPickedFolderTree(uri)
        }
        return combined
    }

    private fun queryMediaCollection(collectionUri: Uri, defaultMime: String): List<AlbumMediaItem> {
        val items = mutableListOf<AlbumMediaItem>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )

        context.contentResolver.query(
            collectionUri,
            projection,
            null,
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} ASC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val pathCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val fileName = cursor.getString(nameCol) ?: continue
                val relPath = cursor.getString(pathCol) ?: continue
                val mimeType = cursor.getString(mimeCol) ?: defaultMime
                val size = cursor.getLong(sizeCol)
                val modified = cursor.getLong(modCol)

                val albumFolder = extractAlbumSubfolder(relPath) ?: continue
                val contentUri = ContentUris.withAppendedId(collectionUri, id)

                items.add(
                    AlbumMediaItem(
                        uniqueKey = "${albumFolder}_${fileName}_${size}_$modified",
                        uri = contentUri,
                        albumFolderName = albumFolder,
                        fileName = fileName,
                        mimeType = mimeType,
                        sizeBytes = size
                    )
                )
            }
        }
        return items
    }

    private fun extractAlbumSubfolder(relativePath: String): String? {
        val normalized = relativePath.trim('/')
        val parts = normalized.split("/")
        if (parts.size < 2) return null

        val root = parts[0]
        if (!root.equals("Pictures", ignoreCase = true) && !root.equals("DCIM", ignoreCase = true)) {
            return null
        }

        val subfolder = parts.drop(1).joinToString("/")
        if (subfolder.startsWith(".")) return null
        return subfolder
    }
}
