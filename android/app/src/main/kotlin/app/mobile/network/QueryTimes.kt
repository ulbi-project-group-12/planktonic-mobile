package app.mobile.network

import java.lang.reflect.Type
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import retrofit2.Converter
import retrofit2.Retrofit

/**
 * A time in a query or a path. Without this Retrofit sends `OffsetDateTime.toString()`, which leaves out seconds that are zero, and the server takes
 * neither that nor an offset with seconds (a zone before its standard time). The same instant in UTC always has them.
 */
object QueryTimes : Converter.Factory() {
    override fun stringConverter(type: Type, annotations: Array<out Annotation>, retrofit: Retrofit): Converter<OffsetDateTime, String>? =
        if (type == OffsetDateTime::class.java) Converter { DateTimeFormatter.ISO_INSTANT.format(it.toInstant()) } else null
}
