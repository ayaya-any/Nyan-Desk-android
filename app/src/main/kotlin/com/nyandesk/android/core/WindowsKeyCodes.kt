package com.nyandesk.android.core

import android.view.KeyEvent as AndroidKeyEvent

/**
 * Windows Virtual-Key (VK_*) constants and Android -> Windows key translators
 * for `InputInjector::injectKey` (uses `virtualKey` when `scanCode == 0`).
 */
object WindowsKeyCodes {
    const val VK_BACK = 0x08
    const val VK_TAB = 0x09
    const val VK_RETURN = 0x0D
    const val VK_SHIFT = 0x10
    const val VK_CONTROL = 0x11
    const val VK_MENU = 0x12 // Alt
    const val VK_CAPITAL = 0x14
    const val VK_ESCAPE = 0x1B
    const val VK_SPACE = 0x20
    const val VK_PRIOR = 0x21 // Page Up
    const val VK_NEXT = 0x22  // Page Down
    const val VK_END = 0x23
    const val VK_HOME = 0x24
    const val VK_LEFT = 0x25
    const val VK_UP = 0x26
    const val VK_RIGHT = 0x27
    const val VK_DOWN = 0x28
    const val VK_SNAPSHOT = 0x2C
    const val VK_INSERT = 0x2D
    const val VK_DELETE = 0x2E
    const val VK_LWIN = 0x5B
    const val VK_F1 = 0x70
    const val VK_F2 = 0x71
    const val VK_F3 = 0x72
    const val VK_F4 = 0x73
    const val VK_F5 = 0x74
    const val VK_F6 = 0x75
    const val VK_F7 = 0x76
    const val VK_F8 = 0x77
    const val VK_F9 = 0x78
    const val VK_F10 = 0x79
    const val VK_F11 = 0x7A
    const val VK_F12 = 0x7B

    const val VK_OEM_1 = 0xBA      // ;:
    const val VK_OEM_PLUS = 0xBB   // =+
    const val VK_OEM_COMMA = 0xBC  // ,<
    const val VK_OEM_MINUS = 0xBD  // -_
    const val VK_OEM_PERIOD = 0xBE // .>
    const val VK_OEM_2 = 0xBF      // /?
    const val VK_OEM_3 = 0xC0      // `~
    const val VK_OEM_4 = 0xDB      // [{
    const val VK_OEM_5 = 0xDC      // \|
    const val VK_OEM_6 = 0xDD      // ]}
    const val VK_OEM_7 = 0xDE      // '"

    data class MappedKey(
        val vk: Int,
        val needShift: Boolean = false,
        val isExtended: Boolean = false,
    )

    fun mapAsciiChar(ch: Char): MappedKey? = when (ch) {
        in 'a'..'z' -> MappedKey(ch.uppercaseChar().code, needShift = false)
        in 'A'..'Z' -> MappedKey(ch.code, needShift = true)
        in '0'..'9' -> MappedKey(ch.code, needShift = false)
        ' ' -> MappedKey(VK_SPACE)
        '\n', '\r' -> MappedKey(VK_RETURN)
        '\t' -> MappedKey(VK_TAB)
        '!' -> MappedKey('1'.code, needShift = true)
        '@' -> MappedKey('2'.code, needShift = true)
        '#' -> MappedKey('3'.code, needShift = true)
        '$' -> MappedKey('4'.code, needShift = true)
        '%' -> MappedKey('5'.code, needShift = true)
        '^' -> MappedKey('6'.code, needShift = true)
        '&' -> MappedKey('7'.code, needShift = true)
        '*' -> MappedKey('8'.code, needShift = true)
        '(' -> MappedKey('9'.code, needShift = true)
        ')' -> MappedKey('0'.code, needShift = true)
        '-' -> MappedKey(VK_OEM_MINUS)
        '_' -> MappedKey(VK_OEM_MINUS, needShift = true)
        '=' -> MappedKey(VK_OEM_PLUS)
        '+' -> MappedKey(VK_OEM_PLUS, needShift = true)
        '[' -> MappedKey(VK_OEM_4)
        '{' -> MappedKey(VK_OEM_4, needShift = true)
        ']' -> MappedKey(VK_OEM_6)
        '}' -> MappedKey(VK_OEM_6, needShift = true)
        '\\' -> MappedKey(VK_OEM_5)
        '|' -> MappedKey(VK_OEM_5, needShift = true)
        ';' -> MappedKey(VK_OEM_1)
        ':' -> MappedKey(VK_OEM_1, needShift = true)
        '\'' -> MappedKey(VK_OEM_7)
        '"' -> MappedKey(VK_OEM_7, needShift = true)
        ',' -> MappedKey(VK_OEM_COMMA)
        '<' -> MappedKey(VK_OEM_COMMA, needShift = true)
        '.' -> MappedKey(VK_OEM_PERIOD)
        '>' -> MappedKey(VK_OEM_PERIOD, needShift = true)
        '/' -> MappedKey(VK_OEM_2)
        '?' -> MappedKey(VK_OEM_2, needShift = true)
        '`' -> MappedKey(VK_OEM_3)
        '~' -> MappedKey(VK_OEM_3, needShift = true)
        else -> null
    }

    fun mapAndroidKeyCode(keyCode: Int): MappedKey? = when (keyCode) {
        in AndroidKeyEvent.KEYCODE_A..AndroidKeyEvent.KEYCODE_Z ->
            MappedKey('A'.code + (keyCode - AndroidKeyEvent.KEYCODE_A))
        in AndroidKeyEvent.KEYCODE_0..AndroidKeyEvent.KEYCODE_9 ->
            MappedKey('0'.code + (keyCode - AndroidKeyEvent.KEYCODE_0))
        in AndroidKeyEvent.KEYCODE_F1..AndroidKeyEvent.KEYCODE_F12 ->
            MappedKey(VK_F1 + (keyCode - AndroidKeyEvent.KEYCODE_F1))
        AndroidKeyEvent.KEYCODE_DEL -> MappedKey(VK_BACK)
        AndroidKeyEvent.KEYCODE_FORWARD_DEL -> MappedKey(VK_DELETE, isExtended = true)
        AndroidKeyEvent.KEYCODE_ENTER, AndroidKeyEvent.KEYCODE_NUMPAD_ENTER -> MappedKey(VK_RETURN)
        AndroidKeyEvent.KEYCODE_TAB -> MappedKey(VK_TAB)
        AndroidKeyEvent.KEYCODE_SPACE -> MappedKey(VK_SPACE)
        AndroidKeyEvent.KEYCODE_ESCAPE -> MappedKey(VK_ESCAPE)
        AndroidKeyEvent.KEYCODE_DPAD_LEFT -> MappedKey(VK_LEFT, isExtended = true)
        AndroidKeyEvent.KEYCODE_DPAD_UP -> MappedKey(VK_UP, isExtended = true)
        AndroidKeyEvent.KEYCODE_DPAD_RIGHT -> MappedKey(VK_RIGHT, isExtended = true)
        AndroidKeyEvent.KEYCODE_DPAD_DOWN -> MappedKey(VK_DOWN, isExtended = true)
        AndroidKeyEvent.KEYCODE_MOVE_HOME -> MappedKey(VK_HOME, isExtended = true)
        AndroidKeyEvent.KEYCODE_MOVE_END -> MappedKey(VK_END, isExtended = true)
        AndroidKeyEvent.KEYCODE_PAGE_UP -> MappedKey(VK_PRIOR, isExtended = true)
        AndroidKeyEvent.KEYCODE_PAGE_DOWN -> MappedKey(VK_NEXT, isExtended = true)
        AndroidKeyEvent.KEYCODE_INSERT -> MappedKey(VK_INSERT, isExtended = true)
        AndroidKeyEvent.KEYCODE_SHIFT_LEFT, AndroidKeyEvent.KEYCODE_SHIFT_RIGHT -> MappedKey(VK_SHIFT)
        AndroidKeyEvent.KEYCODE_CTRL_LEFT, AndroidKeyEvent.KEYCODE_CTRL_RIGHT -> MappedKey(VK_CONTROL)
        AndroidKeyEvent.KEYCODE_ALT_LEFT, AndroidKeyEvent.KEYCODE_ALT_RIGHT -> MappedKey(VK_MENU)
        AndroidKeyEvent.KEYCODE_META_LEFT, AndroidKeyEvent.KEYCODE_META_RIGHT -> MappedKey(VK_LWIN, isExtended = true)
        AndroidKeyEvent.KEYCODE_CAPS_LOCK -> MappedKey(VK_CAPITAL)
        AndroidKeyEvent.KEYCODE_MINUS -> MappedKey(VK_OEM_MINUS)
        AndroidKeyEvent.KEYCODE_EQUALS -> MappedKey(VK_OEM_PLUS)
        AndroidKeyEvent.KEYCODE_LEFT_BRACKET -> MappedKey(VK_OEM_4)
        AndroidKeyEvent.KEYCODE_RIGHT_BRACKET -> MappedKey(VK_OEM_6)
        AndroidKeyEvent.KEYCODE_BACKSLASH -> MappedKey(VK_OEM_5)
        AndroidKeyEvent.KEYCODE_SEMICOLON -> MappedKey(VK_OEM_1)
        AndroidKeyEvent.KEYCODE_APOSTROPHE -> MappedKey(VK_OEM_7)
        AndroidKeyEvent.KEYCODE_COMMA -> MappedKey(VK_OEM_COMMA)
        AndroidKeyEvent.KEYCODE_PERIOD -> MappedKey(VK_OEM_PERIOD)
        AndroidKeyEvent.KEYCODE_SLASH -> MappedKey(VK_OEM_2)
        AndroidKeyEvent.KEYCODE_GRAVE -> MappedKey(VK_OEM_3)
        else -> null
    }
}
