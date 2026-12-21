package jp.nuits.muse.protocol

import java.io.File

internal suspend fun LinkSession.exerciseAvatar(base: File) {
    var updates = 0
    suspend fun sync() = AvatarSync.sync(this, base, "device") { updates++ }
    val first = sync()
    check(first.revision == "1" && first.idleClip!!.readText() == "original")
    val manifest = File(base, "avatar/manifest.json")
    val saved = manifest.readText()
    for (revision in 2..7) {
        val invalid = sync()
        check(invalid.revision == "1" && invalid.idleClip!!.readText() == "original" && updates == 1 &&
            manifest.readText() == saved) { "Incomplete avatar replaced cache at revision $revision" }
    }
    val last = sync()
    val bytes = last.idleClip!!.readBytes()
    check(last.revision == "8" && bytes.size == 8 * 1024 * 1024 && updates == 2)
    check(bytes.indices.all { bytes[it].toInt() == it / 262144 + 1 })
}
