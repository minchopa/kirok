package io.github.stopthinkingman.kirok.voice

/**
 * An automatic sample may stay only while the speaker it was taken from still carries the automatic name of that
 * profile. Renaming, clearing or merging the speaker, deleting the recording (already when it is put in the undo
 * window) and a new transcript take it back. Triggers, so that every path does it in its own transaction. User
 * samples are never touched. (Re)created on every open with [io.github.stopthinkingman.kirok.data.db.DbGuards.ON_OPEN].
 */
object VoiceRecall {
    private const val FROM_ALIAS = "DELETE FROM `voice_samples` WHERE `origin` = 'auto' AND " +
        "`sourceRecordingId` = OLD.`recordingId` AND `sourceSpeaker` = OLD.`speaker`"
    private const val FROM_RECORDING = "DELETE FROM `voice_samples` WHERE `origin` = 'auto' AND `sourceRecordingId` = OLD.`id`"

    val STATEMENTS = listOf(
        "CREATE TRIGGER IF NOT EXISTS `voice_recall_alias_update` AFTER UPDATE ON `speaker_aliases` BEGIN " +
            "$FROM_ALIAS AND NOT (NEW.`recordingId` = OLD.`recordingId` AND NEW.`speaker` = OLD.`speaker` AND " +
            "NEW.`origin` = 'voice' AND NEW.`profileId` IS `voice_samples`.`profileId`); END",
        "CREATE TRIGGER IF NOT EXISTS `voice_recall_alias_delete` AFTER DELETE ON `speaker_aliases` BEGIN $FROM_ALIAS; END",
        "CREATE TRIGGER IF NOT EXISTS `voice_recall_recording_update` AFTER UPDATE OF `deletedAtMs`, `transcriptJson` ON `recordings` " +
            "WHEN (NEW.`deletedAtMs` IS NOT NULL AND OLD.`deletedAtMs` IS NULL) OR NEW.`transcriptJson` IS NOT OLD.`transcriptJson` " +
            "BEGIN $FROM_RECORDING; END",
        "CREATE TRIGGER IF NOT EXISTS `voice_recall_recording_delete` AFTER DELETE ON `recordings` BEGIN $FROM_RECORDING; END",
    )
}
