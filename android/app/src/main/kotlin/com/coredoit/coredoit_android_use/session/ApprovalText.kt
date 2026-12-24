package com.coredoit.coredoit_android_use.session

import com.coredoit.coredoit_android_use.advanced.Feature

/** What an approved computer may do in this session, one sentence per line. It must match what the session really asks about. */
internal fun approvalScope(control: Boolean, features: Set<Feature>): String {
    val image = Feature.IMAGE in features
    val browse = Feature.BROWSE in features
    return listOfNotNull(
        when {
            control -> "화면 읽기와 누르기·입력·스크롤을 확인 없이 실행합니다."
            browse -> "화면을 읽고 스크롤합니다. 누르기·입력·앱 열기는 할 때마다 이 기기에서 확인합니다."
            else -> "화면의 글자를 읽기만 합니다."
        },
        when {
            !image -> null
            control -> "화면 이미지를 확인 없이 받습니다."
            else -> "화면 이미지는 보낼 때마다 이 기기에서 확인합니다."
        },
        if (image && browse && !control) "이미지에서 고른 위치를 누를 때도 매번 확인합니다." else null,
        if (Feature.TEXT in features) "긴 글과 목록을 이어서 읽습니다." else null,
        if (control) "전송·구매·삭제가 실제로 일어날 수 있습니다." else null,
    ).joinToString("\n")
}

/** Digits one by one, so a screen reader does not read the number as an amount. */
internal fun spokenNumber(number: String) = number.filterNot(Char::isWhitespace).toList().joinToString(" ")

/** Time left in whole minutes, never more than is really left to the reader's eye: 9 min 1 s is "약 10분". */
internal fun minutesLeft(ms: Long) = ((ms.coerceAtLeast(0) + 59_999) / 60_000).toInt()
