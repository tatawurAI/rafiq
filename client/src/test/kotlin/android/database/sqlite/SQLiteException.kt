package android.database.sqlite

import android.database.SQLException

/** A stand-in, by name, for Android's `SQLiteException`, the parent of its full-disk and locked-database errors. */
open class SQLiteException(
    message: String,
) : SQLException(message)
