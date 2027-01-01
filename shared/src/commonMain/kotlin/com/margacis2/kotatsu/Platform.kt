package com.margacis2.kotatsu

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform