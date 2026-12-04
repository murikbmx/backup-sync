package io.github.murikbmx.backupsync

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import java.io.File

/** A kind of file by its extension: its icon and its color in the light and the dark theme (null = the theme's grey) */
private enum class Kind(val icon: ImageVector, val light: Long?, val dark: Long?, val exts: Set<String>) {
    TEXT(Icons.Outlined.Description, 0xFF546E7A, 0xFFB0BEC5, setOf("txt", "md", "log", "rtf", "nfo", "ini", "cfg", "conf")),
    ARCHIVE(Icons.Outlined.FolderZip, 0xFF8D6E63, 0xFFBCAAA4, setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "lz4", "cab", "iso")),
    PDF(Icons.Outlined.PictureAsPdf, 0xFFD93025, 0xFFF28B82, setOf("pdf")),
    WORD(Icons.Outlined.Article, 0xFF1A73E8, 0xFF8AB4F8, setOf("doc", "docx", "odt", "pages")),
    SHEET(Icons.Outlined.TableChart, 0xFF188038, 0xFF81C995, setOf("xls", "xlsx", "ods", "csv", "tsv", "numbers")),
    SLIDES(Icons.Outlined.Slideshow, 0xFFE37400, 0xFFFDB863, setOf("ppt", "pptx", "odp", "key")),
    IMAGE(Icons.Outlined.Image, 0xFF9334E6, 0xFFD7AEFB, io.github.murikbmx.backupsync.IMAGE + setOf("svg", "tif", "tiff", "raw", "ico")),
    VIDEO(Icons.Outlined.Movie, 0xFFD01884, 0xFFFF8BCB, io.github.murikbmx.backupsync.VIDEO + setOf("wmv", "flv", "mpg", "mpeg", "ts")),
    AUDIO(Icons.Outlined.MusicNote, 0xFF12A4B8, 0xFF78D9EC, setOf("mp3", "m4a", "aac", "flac", "ogg", "opus", "wav", "wma", "amr", "mid")),
    APK(Icons.Outlined.Android, 0xFF1E8E3E, 0xFF3DDC84, setOf("apk", "apks", "xapk", "aab")),
    CODE(Icons.Outlined.Code, 0xFF5F6368, 0xFFBDC1C6, setOf(
        "kt", "kts", "java", "py", "js", "ts", "jsx", "tsx", "c", "h", "cpp", "hpp", "cs", "go", "rs", "rb", "php", "sh", "bat",
        "ps1", "json", "xml", "yml", "yaml", "toml", "html", "htm", "css", "sql", "gradle", "reg", "vcf",
    )),
    OTHER(Icons.Outlined.InsertDriveFile, null, null, emptySet());

    companion object {
        fun of(name: String): Kind {
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext.isEmpty()) return OTHER
            // "ts" is a video stream and a script: video first, as the more common on a phone
            return entries.firstOrNull { ext in it.exts } ?: OTHER
        }
    }
}

private val FOLDER_LIGHT = Color(0xFFE8A600)
private val FOLDER_DARK = Color(0xFFFFD54F)

/** The icon of a file's type in its color */
@Composable
internal fun TypeIcon(name: String, size: Int = 28) {
    val kind = Kind.of(name)
    val dark = isSystemInDarkTheme()
    val color = (if (dark) kind.dark else kind.light)?.let { Color(it) } ?: MaterialTheme.colorScheme.onSurfaceVariant
    Icon(kind.icon, null, tint = color, modifier = Modifier.size(size.dp))
}

/** A folder, yellow */
@Composable
internal fun FolderIcon(size: Int = 28) {
    Icon(Icons.Outlined.Folder, null, tint = if (isSystemInDarkTheme()) FOLDER_DARK else FOLDER_LIGHT, modifier = Modifier.size(size.dp))
}

/**
 * The icon of a row: a small picture for a photo or video that is on the phone, else the icon of its type;
 * a little cloud in the corner when the file is only in the storage.
 */
@Composable
internal fun FileIcon(name: String, local: File?, cloudOnly: Boolean) {
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        if (local != null && local.isFile && (local.isImage() || local.isVideo())) FileThumb(local, 40) else TypeIcon(name)
        if (cloudOnly) {
            Icon(
                Icons.Outlined.Cloud, null, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.BottomEnd).offset(x = 2.dp, y = 2.dp).size(16.dp)
                    .background(MaterialTheme.colorScheme.surface, CircleShape).padding(2.dp),
            )
        }
    }
}
