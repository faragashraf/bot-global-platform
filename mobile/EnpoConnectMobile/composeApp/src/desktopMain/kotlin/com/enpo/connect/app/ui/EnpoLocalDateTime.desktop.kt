package com.enpo.connect.app.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val EnpoDateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy • HH:mm")

internal actual fun enpoLocalDateTimeLabel(epochMilliseconds: Long): String =
    EnpoDateTimeFormatter.format(
        Instant.ofEpochMilli(epochMilliseconds).atZone(ZoneId.systemDefault()),
    )
