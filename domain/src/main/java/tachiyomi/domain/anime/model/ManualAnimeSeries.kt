package tachiyomi.domain.anime.model

import tachiyomi.domain.manga.model.Manga

const val MANUAL_ANIME_SERIES_URL_PREFIX = "series://manual/"

fun Manga.isManualAnimeSeries(): Boolean = url.startsWith(MANUAL_ANIME_SERIES_URL_PREFIX)
