package se.constructions.castmote.protocol

object Namespaces {
    const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
    const val MEDIA = "urn:x-cast:com.google.cast.media"
    const val MDX = "urn:x-cast:com.google.youtube.mdx"
    const val DASHCAST = "urn:x-cast:com.madmod.dashcast"
}

object CastIds {
    const val SENDER = "sender-0"
    const val RECEIVER = "receiver-0"
    const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"
    const val YOUTUBE_RECEIVER = "233637DE"
    const val SVT_RECEIVER = "95370A1C"
    const val DASHCAST_RECEIVER = "84912283"
}
