package com.enpo.connect.app.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal actual fun enpoLocalDateTimeLabel(epochMilliseconds: Long): String =
    SimpleDateFormat("dd/MM/yyyy • HH:mm", Locale.ROOT).run {
        timeZone = TimeZone.getDefault()
        format(Date(epochMilliseconds))
    }
