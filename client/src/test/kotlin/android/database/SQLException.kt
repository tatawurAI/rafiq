package android.database

/**
 * A stand-in, by name, for Android's `android.database.SQLException`, which the :client module cannot depend on. The
 * cache guard knows the platform's SQL errors only by this class name, so the tests throw the same hierarchy.
 */
open class SQLException(
    message: String,
) : RuntimeException(message)
