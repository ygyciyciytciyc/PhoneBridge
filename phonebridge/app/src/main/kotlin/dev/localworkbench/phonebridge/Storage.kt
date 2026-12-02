package dev.localworkbench.phonebridge

import androidx.room.*

@Entity(primaryKeys = ["peer","id"])
data class Receipt(val peer: String, val id: String, val at: Long, val ok: Boolean = false, val reason: String = "already_processing")
@Entity data class Observation(@PrimaryKey val id: String, val at: Long, val body: String)
@Dao interface Journal {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun reserve(receipt: Receipt): Long
    @Query("SELECT * FROM Receipt WHERE peer=:peer AND id=:id") suspend fun receipt(peer: String, id: String): Receipt?
    @Update suspend fun finish(receipt: Receipt)
    @Query("DELETE FROM Receipt WHERE at < :cutoff") suspend fun expire(cutoff: Long)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun record(row: Observation)
    @Query("SELECT * FROM Observation WHERE at >= :since ORDER BY at,id LIMIT :n OFFSET :skip")
    suspend fun observed(since: Long, n: Int, skip: Int): List<Observation>
    @Query("DELETE FROM Observation WHERE at < :cutoff") suspend fun prune(cutoff: Long)
}
@Database(entities = [Receipt::class, Observation::class], version = 1, exportSchema = false)
abstract class BridgeDb : RoomDatabase() { abstract fun journal(): Journal }
