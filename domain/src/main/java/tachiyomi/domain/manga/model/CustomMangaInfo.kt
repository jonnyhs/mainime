package tachiyomi.domain.manga.model

data class CustomMangaInfo(
    val id: Long,
    val title: String?,
    val author: String? = null,
    val artist: String? = null,
    val thumbnailUrl: String? = null,
    val description: String? = null,
    val genre: List<String>? = null,
    val status: Long? = null,
    // ANK --> Site the entry was added from (AddByUrl/WebView entries only).
    // Used to reopen the site from the manga screen and to tell these entries
    // apart from regular local-source folders during chapter sync.
    val url: String? = null,
    // ANK <--
)
