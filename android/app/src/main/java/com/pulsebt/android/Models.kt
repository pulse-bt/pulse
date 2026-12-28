package com.pulsebt.android

enum class TTLOption(val seconds: Int, val label: String) {
    OFF(0, "Выкл"),
    TEN_SEC(10, "10 сек"),
    ONE_MIN(60, "1 мин"),
    FIVE_MIN(300, "5 мин")
}
