package dev.wm6rport.server

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import com.google.protobuf.TextFormat

/**
 * Sets every required field this builder (and the messages in it) leaves unset to its default: the game's messages
 * are proto2 with many required fields, and its C++ parser rejects a message missing any of them. Handlers set what
 * matters; the rest reads as zero, false, empty or the enum's first value.
 */
fun <B : Message.Builder> B.fillRequired(): B {
    for (field in descriptorForType.fields) {
        when {
            field.isRepeated -> {
                if (field.javaType == FieldDescriptor.JavaType.MESSAGE) {
                    for (i in 0 until getRepeatedFieldCount(field)) {
                        val item = (getRepeatedField(field, i) as Message).toBuilder().fillRequired().build()
                        setRepeatedField(field, i, item)
                    }
                }
            }
            field.javaType == FieldDescriptor.JavaType.MESSAGE -> {
                if (field.isRequired || hasField(field)) {
                    setField(field, (getField(field) as Message).toBuilder().fillRequired().build())
                }
            }
            field.isRequired && !hasField(field) -> setField(field, field.defaultValue)
        }
    }
    return this
}

/**
 * One line for the log: the message's fields in text form, cut at [max] characters, without the card's data (a
 * Banapass card's chip id and access code, the player's Bandai Namco ids: [SECRET]), which no output may hold.
 */
fun Message.summary(max: Int = 300): String {
    val text = TextFormat.printer().escapingNonAscii(false).shortDebugString(withoutSecrets())
    return if (text.length <= max) text else text.take(max) + "..."
}

/** This message with every [SECRET] field (at any depth) cleared. */
internal fun Message.withoutSecrets(): Message {
    val builder = toBuilder()
    for (field in descriptorForType.fields) {
        when {
            SECRET.containsMatchIn(field.name) -> builder.clearField(field)
            field.javaType != FieldDescriptor.JavaType.MESSAGE -> {}
            field.isRepeated -> for (i in 0 until builder.getRepeatedFieldCount(field)) {
                builder.setRepeatedField(field, i, (builder.getRepeatedField(field, i) as Message).withoutSecrets())
            }
            builder.hasField(field) -> builder.setField(field, (builder.getField(field) as Message).withoutSecrets())
        }
    }
    return builder.buildPartial()
}

/** The fields that hold card data (by name: card_chip_id, access_code, banapassport_am_id, mbid, ...). */
private val SECRET = Regex("chip_id|access_code|banapassport|mbid")
