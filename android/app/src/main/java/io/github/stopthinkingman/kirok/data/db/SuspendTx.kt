package io.github.stopthinkingman.kirok.data.db

import androidx.room.withTransaction

/** One database transaction around suspending code; nested calls join the outer one. JVM tests bring their own. */
interface SuspendTx {
    suspend fun <T> run(block: suspend () -> T): T
}

class RoomTx(private val db: AppDatabase) : SuspendTx {
    override suspend fun <T> run(block: suspend () -> T): T = db.withTransaction { block() }
}
