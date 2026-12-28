package com.lightningstudio.watchrss.phone.data.note

import java.security.MessageDigest

internal const val MAX_NOTE_TEXT_BYTES = 16 * 1024 * 1024
private val leadingMark = "\uFEFF".toByteArray()

// Some earlier Android binds consumed exactly one initial U+FEFF. The digest belongs
// to this field of this revision. An empty field can be a not-yet-downloaded body.
internal fun recoverNoteMark(text: String, hash: String): String {
    if (text.isEmpty() || hash.length != 64) return text
    val bytes = text.toByteArray()
    if (bytes.size > MAX_NOTE_TEXT_BYTES - leadingMark.size) return text
    val candidate = MessageDigest.getInstance("SHA-256").apply { update(leadingMark) }.digest(bytes)
    return if (candidate.toHexString() == hash) "\uFEFF$text" else text
}

internal fun NoteEntity.recoverNoteText(): NoteEntity {
    val body = recoverNoteMark(markdown, contentHash)
    val base = if (baseContentHash == contentHash && baseMarkdown == markdown) body
        else recoverNoteMark(baseMarkdown, baseContentHash)
    if (body == markdown && base == baseMarkdown) return this
    return copy(markdown = body, baseMarkdown = base,
        plainText = if (body == markdown) plainText else MarkdownNoteCodec.toPlainText(body))
}
