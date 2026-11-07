package com.enpo.connect.app.ui

import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter

internal actual fun enpoLocalDateTimeLabel(epochMilliseconds: Long): String {
    val formatter = NSDateFormatter().apply {
        dateFormat = "dd/MM/yyyy • HH:mm"
    }
    return formatter.stringFromDate(
        NSDate(timeIntervalSinceReferenceDate = epochMilliseconds / 1_000.0 - UnixToAppleReferenceSeconds),
    )
}

private const val UnixToAppleReferenceSeconds = 978_307_200.0
