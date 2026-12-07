// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces.store

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * A person the camera has learned (M90): "Unknown #[id]" until the owner names them on the panel ([name]); [greet] is the
 * panel's Greet tick. Ids are never reused (`AUTOINCREMENT`).
 */
@Entity(tableName = "persons")
data class PersonRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String? = null,
    val greet: Boolean = false,
    val createdAt: Long,
    val lastSeenAt: Long,
)

/** One kept picture of a person: SFace's feature (128 floats, [dev.stevenjin.stevenpiano.faces.FaceMath]); its crop is `crops/<id>.jpg`. */
@Entity(
    tableName = "faces",
    foreignKeys = [ForeignKey(entity = PersonRow::class, parentColumns = ["id"], childColumns = ["personId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("personId")],
)
class FaceRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val personId: Long,
    val feature: ByteArray,
    val at: Long,
)

/** One continuous sighting of a person; [bench] when they were at the bench in it; its best snapshot is `snaps/<id>.jpg`. */
@Entity(
    tableName = "detections",
    foreignKeys = [ForeignKey(entity = PersonRow::class, parentColumns = ["id"], childColumns = ["personId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("personId"), Index("start")],
)
data class DetectionRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val personId: Long,
    val start: Long,
    val end: Long,
    val bench: Boolean,
    val bestScore: Float,
)

/** A piece played while the camera was on: where it was started ([origin], `tablet`, `remote` or `other`) and who played it. */
@Entity(
    tableName = "plays",
    foreignKeys = [ForeignKey(entity = PersonRow::class, parentColumns = ["id"], childColumns = ["personId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("personId"), Index("start")],
)
data class PlayRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pieceId: Long,
    val title: String,
    val start: Long,
    val end: Long? = null,
    val origin: String,
    val personId: Long? = null,
)

/** Two people who are not the same ([a] < [b]): the owner said no to "Is this X?" (`no`), or they were seen in one frame (`frame`). */
@Entity(
    tableName = "not_same",
    primaryKeys = ["a", "b"],
    foreignKeys = [
        ForeignKey(entity = PersonRow::class, parentColumns = ["id"], childColumns = ["a"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = PersonRow::class, parentColumns = ["id"], childColumns = ["b"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("b")],
)
data class NotSameRow(val a: Long, val b: Long, val reason: String, val at: Long)

/** A merge, kept as history: [fromId] joined [intoId] (by the owner, or automatically when [automatic]). */
@Entity(tableName = "merges")
data class MergeRow(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fromId: Long,
    val intoId: Long,
    val automatic: Boolean,
    val at: Long,
)

/** The people database's reads and writes. The faces process alone opens it; every call runs off the main thread. */
@Dao
interface PeopleDao {
    @Insert
    fun insertPerson(person: PersonRow): Long

    @Query("SELECT * FROM persons ORDER BY lastSeenAt DESC")
    fun persons(): List<PersonRow>

    @Query("SELECT * FROM persons WHERE id = :id")
    fun person(id: Long): PersonRow?

    @Query("UPDATE persons SET name = :name WHERE id = :id")
    fun rename(id: Long, name: String?): Int

    @Query("UPDATE persons SET greet = :greet WHERE id = :id")
    fun setGreet(id: Long, greet: Boolean): Int

    @Query("UPDATE persons SET lastSeenAt = :at WHERE id = :id AND lastSeenAt < :at")
    fun seen(id: Long, at: Long)

    @Query("DELETE FROM persons WHERE id = :id")
    fun deletePerson(id: Long): Int

    @Insert
    fun insertFace(face: FaceRow): Long

    @Query("SELECT * FROM faces ORDER BY personId, at")
    fun faces(): List<FaceRow>

    @Query("SELECT id FROM faces WHERE personId = :personId ORDER BY at DESC")
    fun faceIds(personId: Long): List<Long>

    @Insert
    fun insertDetection(detection: DetectionRow): Long

    @Query("UPDATE detections SET `end` = :end, bench = :bench, bestScore = :bestScore WHERE id = :id")
    fun extendDetection(id: Long, end: Long, bench: Boolean, bestScore: Float)

    @Query("SELECT * FROM detections WHERE `end` >= :since ORDER BY start")
    fun detectionsSince(since: Long): List<DetectionRow>

    @Query("SELECT * FROM detections ORDER BY start DESC LIMIT :limit")
    fun recentDetections(limit: Int): List<DetectionRow>

    @Query("SELECT id FROM detections WHERE personId = :personId")
    fun detectionIds(personId: Long): List<Long>

    @Insert
    fun insertPlay(play: PlayRow): Long

    @Query("UPDATE plays SET `end` = :end, personId = :personId WHERE id = :id")
    fun endPlay(id: Long, end: Long, personId: Long?)

    @Query("SELECT * FROM plays ORDER BY start DESC LIMIT :limit")
    fun plays(limit: Int): List<PlayRow>

    @Query("SELECT * FROM plays WHERE `end` IS NULL OR `end` >= :since ORDER BY start")
    fun playsSince(since: Long): List<PlayRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertNotSame(row: NotSameRow)

    @Query("SELECT * FROM not_same")
    fun notSame(): List<NotSameRow>

    @Insert
    fun insertMerge(row: MergeRow): Long

    @Query("UPDATE faces SET personId = :into WHERE personId = :from")
    fun moveFaces(from: Long, into: Long)

    @Query("UPDATE detections SET personId = :into WHERE personId = :from")
    fun moveDetections(from: Long, into: Long)

    @Query("UPDATE plays SET personId = :into WHERE personId = :from")
    fun movePlays(from: Long, into: Long)

    @Query("SELECT * FROM not_same WHERE a = :id OR b = :id")
    fun notSameOf(id: Long): List<NotSameRow>
}

/**
 * The people database (M90): its own file, [NAME], so Delete everyone removes it whole. Only the faces process opens it
 * (`:faces`, [dev.stevenjin.stevenpiano.faces.FacesService]); app-private, never backed up (the app allows no backup).
 */
@Database(
    entities = [PersonRow::class, FaceRow::class, DetectionRow::class, PlayRow::class, NotSameRow::class, MergeRow::class],
    version = 1,
    exportSchema = true,
)
abstract class PeopleDatabase : RoomDatabase() {
    abstract fun people(): PeopleDao

    companion object {
        const val NAME = "people.db"

        fun open(context: Context): PeopleDatabase = Room.databaseBuilder(context, PeopleDatabase::class.java, NAME).build()
    }
}
