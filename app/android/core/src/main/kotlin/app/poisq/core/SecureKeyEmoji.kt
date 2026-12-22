package app.poisq.core

import java.security.MessageDigest

/**
 * Эмодзи-отпечаток корневого ключа установки, как в Telegram: 4 эмодзи из первых 32 бит
 * SHA-256(label ‖ key). Studio показывает те же эмодзи рядом с QR-кодом. Совпадает с Go `KeyEmoji`.
 */
object SecureKeyEmoji {
    // Каждый эмодзи — один code point.
    internal val table: List<String> =
        "🐀🐄🐅🐇🐈🐉🐊🐋🐌🐍🐎🐐🐑🐒🐔🐕🐖🐗🐘🐙🐚🐛🐜🐝🐞🐟🐠🐡🐢🐦🐧🐨🐪🐬🐼🐻🐺🐸🐹🦊🦁🦄🦅🦆🦇🦉🦈🦋🦌🦍🦏🦒🦓🦔🦕🦖🦗🦘🦚🦛🦜🦝🦞🦢🦥🦦🦨🦩🦀🦂🦃🦐🦑🦠🌲🌳🌴🌵🌷🌸🌹🌺🌻🌼🍀🍁🍂🍃🍄🌾🌿🌱🍇🍉🍊🍋🍌🍍🍎🍐🍑🍒🍓🥝🥥🥑🍆🥔🥕🥒🥦🌽🧄🧅🍞🥐🥖🧀🍗🥩🥓🍔🍟🍕🌭🥪🌮🌯🥗🍿🍚🍜🍣🍡🦪🍦🍧🍨🍩🍪🎂🍰🧁🥧🍫🍬🍭🍯🍼🥛☕🍾🍷🍸🍹🍺🥂🥤🧉🧊⚽⚾🏀🏈🏉🎾🏐🎳🏏🏓🏸🥊🥋⛳🎣🎽🎿🛷🥌🎯🎱🔮🎮🎰🎲🧩🧸🎭🎨🧵🧶🎼🎤🎧🎷🎸🎹🎺🎻🥁📱📷🔋💡🔦📚📖💎🔑🔒🔔🎁🎈🎉🎀🏆🥇🎃🎄🧨✨🎏🚀🚁🚂🚌🚑🚒🚓🚕🚗🚚🚜🚲🛴🛵⛵🚢🛸🚠🌍🌙⭐🌈⚡🔥💧🌊⛄☔🌋🌕🌀⌛⏰🧭"
            .codePoints().toArray().map { String(Character.toChars(it)) }
    internal val label = "poisq-secure/v1 emoji".encodeToByteArray()

    fun fingerprint(rootPublicKey: ByteArray): List<String> =
        MessageDigest.getInstance("SHA-256").digest(label + rootPublicKey).take(4).map { table[it.toInt() and 0xff] }
}

/** Четыре эмодзи для сверки с poisq Studio после сканирования. */
val SecureServerPairing.emojiFingerprint: List<String> get() = SecureKeyEmoji.fingerprint(rootPublicKey)
