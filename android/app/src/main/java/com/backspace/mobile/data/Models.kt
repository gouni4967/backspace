package com.backspace.mobile.data

data class AuthSession(
    val token: String,
    val username: String,
    val displayName: String,
)

data class SpaceItem(
    val id: String,
    val name: String,
)

data class ChannelItem(
    val id: String,
    val name: String,
    val type: String,
    val category: String? = null,
)

data class LiveKitTokenResponse(
    val token: String,
    val url: String,
)
