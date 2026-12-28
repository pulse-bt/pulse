package com.pulsebt.android

enum class TTLOption(val seconds: Int, val label: String) {
    OFF(0, "Выкл"),
    TEN_SEC(10, "10 сек"),
    ONE_MIN(60, "1 мин"),
    FIVE_MIN(300, "5 мин"),
    DAY(86_400, "1 день"),
    WEEK(604_800, "7 дней"),
    MONTH(2_592_000, "30 дней")
}
