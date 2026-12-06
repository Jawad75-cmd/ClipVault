package com.clipvault.android.ui

import android.graphics.Color
import java.util.Locale

/** Local extension classification only; no file IO or network lookup. */
internal object FileTypeIcons {
    data class Spec(val icon: String, val color: Int, val ink: Int = Color.WHITE)
    private val fallback = Spec("filetype-file", Color.rgb(112, 85, 175))
    private val folder = Spec("folder", Color.rgb(220, 166, 68), Color.rgb(66, 41, 0))
    private val types = buildMap<String, Spec> {
        "mp4 m4v mkv mov avi wmv webm flv mpg mpeg 3gp ts mts m2ts vob ogv".split(" ").forEach { put(it, Spec("filetype-video", Color.parseColor("#7151C5"))) }
        "mp3 m4a aac wav flac ogg opus wma aiff aif amr mid midi".split(" ").forEach { put(it, Spec("filetype-audio", Color.parseColor("#176E7A"))) }
        "pdf".split(" ").forEach { put(it, Spec("filetype-pdf", Color.parseColor("#B83A4B"))) }
        "zip rar 7z tar gz gzip bz2 xz tgz zst cab iso dmg".split(" ").forEach { put(it, Spec("filetype-archive", Color.parseColor("#93651B"))) }
        "doc docx odt rtf pages wpd".split(" ").forEach { put(it, Spec("filetype-document", Color.parseColor("#315EA8"))) }
        "xls xlsx xlsm xlsb ods csv tsv numbers".split(" ").forEach { put(it, Spec("filetype-sheet", Color.parseColor("#25734F"))) }
        "ppt pptx pps ppsx odp key".split(" ").forEach { put(it, Spec("filetype-slides", Color.parseColor("#AD512D"))) }
        "cs kt kts java js jsx tsx py html htm css scss json xml yaml yml sql sh ps1 bat cmd c cpp h hpp go rs swift rb php vue svelte dart toml ini cfg conf ipynb".split(" ").forEach { put(it, Spec("filetype-code", Color.parseColor("#5B529C"))) }
        "png jpg jpeg jfif gif webp bmp tif tiff svg ico heic heif avif raw psd ai eps".split(" ").forEach { put(it, Spec("filetype-image", Color.parseColor("#397B61"))) }
        "txt md markdown log srt vtt nfo".split(" ").forEach { put(it, Spec("filetype-text", Color.parseColor("#526174"))) }
        "exe msi msix appx apk aab app deb rpm dll so bin".split(" ").forEach { put(it, Spec("filetype-app", Color.parseColor("#5E5876"))) }
        "ttf otf woff woff2 eot".split(" ").forEach { put(it, Spec("filetype-font", Color.parseColor("#7E4F87"))) }
    }
    fun forName(name: String, isFolder: Boolean): Spec = if (isFolder) folder
        else types[name.substringAfterLast('.', "").lowercase(Locale.ROOT)] ?: fallback
}
