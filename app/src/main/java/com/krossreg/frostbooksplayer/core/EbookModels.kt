package com.krossreg.frostbooksplayer.core

data class Chapter(
    val title: String,
    val content: String,
    val index: Int,
    val sourceHref: String? = null,
    val startFragment: String? = null,
    val endFragment: String? = null
)
